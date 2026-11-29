package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.DoctorDiscoveryResponse;
import com.harsh.hospitalmanagement.dto.DoctorDiscoveryResponse.ClinicLocationInfo;
import com.harsh.hospitalmanagement.dto.DoctorDiscoveryResponse.SpecializationInfo;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorLocation;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorLocationRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Transactional(readOnly = true)
public class DoctorDiscoveryService {

    public static final int MAX_DISCOVERY_RESULTS = 50;
    private static final String HAS_ACTIVE_CLINIC = "EXISTS (SELECT 1 FROM DoctorLocation l WHERE l.doctor = d "
            + "AND l.active = true AND l.archived = false ";
    private static final String HAS_REGISTERED_PRACTICE_DISTRICT =
            "EXISTS (SELECT a.id FROM DoctorApplication a WHERE a.user = u AND a.status = :approved "
                    + "AND a.practiceLgdDistrictCode = :districtCode) ";

    @PersistenceContext
    private EntityManager em;

    private final DoctorLocationRepository locationRepository;

    public DoctorDiscoveryService(DoctorLocationRepository locationRepository) {
        this.locationRepository = locationRepository;
    }

    public List<DoctorDiscoveryResponse> discoverDoctors(Long specializationId, String city, String mode) {
        return discoverDoctors(specializationId, city, mode, null);
    }

    public List<DoctorDiscoveryResponse> discoverDoctors(Long specializationId, String city, String mode,
                                                          LocationSearchService.Filter location) {
        if (specializationId != null && specializationId <= 0) {
            throw new BadRequestException("Query parameter 'specializationId' must be a positive integer.");
        }

        ConsultationMode consultationMode = null;
        if (mode != null && !mode.isBlank()) {
            try {
                consultationMode = ConsultationMode.valueOf(mode.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
            } catch (IllegalArgumentException e) {
                throw new BadRequestException("Query parameter 'mode' must be one of: IN_CLINIC, VIDEO.");
            }
        }

        String normalizedCity = (city != null && !city.isBlank()) ? city.trim().toLowerCase(Locale.ROOT) : null;
        Integer districtCode = location == null ? null : location.districtCode();
        boolean useRegisteredPracticeDistrict = districtCode != null && consultationMode == ConsultationMode.VIDEO;

        StringBuilder jpql = new StringBuilder(
                "SELECT DISTINCT d FROM Doctor d " +
                "JOIN FETCH d.specialization s " +
                "JOIN d.user u " +
                "WHERE d.verificationStatus = :verifiedStatus " +
                "AND u.role = :doctorRole " +
                "AND " + DoctorApplicationRepository.PUBLIC_DISCOVERY_APPROVAL
        );

        Map<String, Object> params = new HashMap<>();
        params.put("verifiedStatus", VerificationStatus.VERIFIED);
        params.put("doctorRole", Role.DOCTOR);
        if (useRegisteredPracticeDistrict) {
            params.put("approved", ApplicationStatus.APPROVED);
        }

        if (specializationId != null) {
            jpql.append("AND s.id = :specializationId ");
            params.put("specializationId", specializationId);
        }

        if (districtCode != null) {
            if (useRegisteredPracticeDistrict) {
                jpql.append("AND ").append(HAS_REGISTERED_PRACTICE_DISTRICT);
            } else {
                jpql.append("AND ").append(HAS_ACTIVE_CLINIC).append("AND l.lgdDistrictCode = :districtCode) ");
            }
            params.put("districtCode", districtCode);
        } else if (location != null || normalizedCity != null) {
            jpql.append("AND ").append(HAS_ACTIVE_CLINIC).append("AND LOWER(TRIM(l.city)) = :city ");
            params.put("city", location == null ? normalizedCity : location.city());
            if (location != null) {
                jpql.append("AND LOWER(TRIM(l.state)) IN :states ");
                params.put("states", location.states());
                if (location.locality() != null) {
                    jpql.append("AND LOWER(TRIM(l.locality)) = :locality ");
                    params.put("locality", location.locality());
                }
            }
            jpql.append(") ");
        }

        if (consultationMode == ConsultationMode.IN_CLINIC) {
            if (normalizedCity == null && location == null) {
                jpql.append("AND ").append(HAS_ACTIVE_CLINIC).append(") ");
            }
        } else if (consultationMode == ConsultationMode.VIDEO) {
            jpql.append("AND d.videoConsultationFee IS NOT NULL ");
        } else {
            jpql.append("AND (d.videoConsultationFee IS NOT NULL OR ").append(HAS_ACTIVE_CLINIC).append(")) ");
        }

        jpql.append("ORDER BY d.id ASC");

        TypedQuery<Doctor> query = em.createQuery(jpql.toString(), Doctor.class);
        params.forEach(query::setParameter);
        query.setMaxResults(MAX_DISCOVERY_RESULTS);
        List<Doctor> doctors = query.getResultList();

        if (doctors.isEmpty()) {
            return List.of();
        }

        List<Long> doctorIds = doctors.stream().map(Doctor::getId).toList();
        Map<Long, List<DoctorLocation>> locationsByDoctor = locationRepository.findAllActiveByDoctorIds(doctorIds).stream()
                .filter(clinic -> location == null || matchesLocation(clinic, location))
                .collect(Collectors.groupingBy(l -> l.getDoctor().getId()));

        return doctors.stream().filter(doc -> location == null || useRegisteredPracticeDistrict
                || locationsByDoctor.containsKey(doc.getId())).map(doc -> {
            List<DoctorLocation> clinics = locationsByDoctor.getOrDefault(doc.getId(), List.of());

            List<ConsultationMode> modes = new ArrayList<>();
            if (!clinics.isEmpty()) {
                modes.add(ConsultationMode.IN_CLINIC);
            }
            if (doc.getVideoConsultationFee() != null) {
                modes.add(ConsultationMode.VIDEO);
            }

            BigDecimal startingInClinicFee = clinics.stream()
                    .map(DoctorLocation::getInClinicFee)
                    .filter(Objects::nonNull)
                    .min(BigDecimal::compareTo)
                    .orElse(null);

            String displayName = "Dr. " + (doc.getFirstName() != null ? doc.getFirstName() : "")
                    + " " + (doc.getLastName() != null ? doc.getLastName() : "");
            displayName = displayName.trim();

            List<ClinicLocationInfo> clinicDtos = clinics.stream().map(l -> new ClinicLocationInfo(
                    l.getId(),
                    l.getClinicName(),
                    l.formattedAddress(),
                    l.getAddressLine1(),
                    l.getAddressLine2(),
                    l.getLocality(),
                    l.getCity(),
                    l.getState(),
                    l.getPostalCode(),
                    l.getInClinicFee()
            )).toList();

            return new DoctorDiscoveryResponse(
                    doc.getId(),
                    doc.getFirstName(),
                    doc.getLastName(),
                    displayName,
                    new SpecializationInfo(doc.getSpecialization().getId(), doc.getSpecialization().getName()),
                    doc.getExperience(),
                    doc.getQualification(),
                    doc.getBio(),
                    doc.getGender(),
                    doc.getProfilePhotoUrl(),
                    modes,
                    doc.getVideoConsultationFee(),
                    startingInClinicFee,
                    "INR",
                    clinicDtos
            );
        }).toList();
    }

    private boolean matchesLocation(DoctorLocation clinic, LocationSearchService.Filter location) {
        if (location.districtCode() != null) {
            return location.districtCode().equals(clinic.getLgdDistrictCode());
        }
        return location.city().equals(LgdDistrictDirectory.normalize(clinic.getCity()))
                && location.states().contains(LgdDistrictDirectory.normalize(clinic.getState()))
                && (location.locality() == null || location.locality().equals(LgdDistrictDirectory.normalize(clinic.getLocality())));
    }
}
