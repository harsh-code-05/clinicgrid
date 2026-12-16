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
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;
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

/**
 * Public verified-doctor discovery service.
 *
 * <p>Location filtering semantics:
 * <ul>
 *   <li>{@code DISTRICT} ({@code districtCode != null}) with {@code mode=VIDEO}: matches doctors
 *       offering video consultations ({@code videoConsultationFee IS NOT NULL}) who either
 *       registered that approved {@code practiceLgdDistrictCode} or operate an active non-archived
 *       clinic in that LGD district ({@code DoctorLocation.lgdDistrictCode}).</li>
 *   <li>{@code DISTRICT} with {@code mode=IN_CLINIC}: matches doctors with an active non-archived
 *       clinic in that LGD district ({@code DoctorLocation.lgdDistrictCode}).</li>
 *   <li>{@code DISTRICT} with unspecified mode: matches doctors qualifying via either
 *       {@code IN_CLINIC} or {@code VIDEO} in that LGD district.</li>
 *   <li>{@code CITY} and {@code AREA} ({@code districtCode == null}), as well as free-text
 *       {@code city} queries: match doctors with an active non-archived {@code DoctorLocation} in
 *       that city/locality/state (using configured city/locality aliases, plus
 *       {@code videoConsultationFee} check when {@code mode=VIDEO}).</li>
 * </ul>
 */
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
        return discoverDoctors(specializationId, city, mode, location, null, null);
    }

    public List<DoctorDiscoveryResponse> discoverDoctors(Long specializationId, String city, String mode,
                                                          LocationSearchService.Filter location,
                                                          String searchQuery, Integer page) {
        if (specializationId != null && specializationId <= 0) {
            throw new BadRequestException("Query parameter 'specializationId' must be a positive integer.");
        }
        if (page != null && (page < 0 || page > 1000)) {
            throw new BadRequestException("Query parameter 'page' must be between 0 and 1000.");
        }
        if (searchQuery != null && searchQuery.indexOf('\0') >= 0) {
            throw new BadRequestException("Query parameter 'q' cannot contain NUL characters.");
        }
        String normalizedQuery = searchQuery != null && !searchQuery.isBlank()
                ? searchQuery.strip().toLowerCase(Locale.ROOT)
                : null;
        if (normalizedQuery != null && normalizedQuery.length() > 100) {
            throw new BadRequestException("Query parameter 'q' must be at most 100 characters.");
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
        boolean districtUsesPracticeDistrict = districtCode != null && consultationMode != ConsultationMode.IN_CLINIC;
        Set<String> freeTextCityAliases = (location == null && normalizedCity != null)
                ? LgdDistrictDirectory.locationAliases(normalizedCity)
                : Set.of();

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
        if (districtUsesPracticeDistrict) {
            params.put("approved", ApplicationStatus.APPROVED);
        }

        if (specializationId != null) {
            jpql.append("AND s.id = :specializationId ");
            params.put("specializationId", specializationId);
        }

        if (districtCode != null) {
            if (consultationMode == ConsultationMode.IN_CLINIC) {
                jpql.append("AND ").append(HAS_ACTIVE_CLINIC).append("AND l.lgdDistrictCode = :districtCode) ");
            } else if (consultationMode == ConsultationMode.VIDEO) {
                jpql.append("AND (").append(HAS_ACTIVE_CLINIC).append("AND l.lgdDistrictCode = :districtCode) OR ")
                        .append(HAS_REGISTERED_PRACTICE_DISTRICT).append(") ");
            } else {
                jpql.append("AND (").append(HAS_ACTIVE_CLINIC).append("AND l.lgdDistrictCode = :districtCode) OR ")
                        .append("(d.videoConsultationFee IS NOT NULL AND ")
                        .append(HAS_REGISTERED_PRACTICE_DISTRICT).append(")) ");
            }
            params.put("districtCode", districtCode);
        } else if (location != null || normalizedCity != null) {
            Set<String> cityAliases = location == null
                    ? freeTextCityAliases
                    : nonEmptyAliases(location.cityAliases(), location.city());
            if (cityAliases.isEmpty()) {
                return List.of();
            }
            jpql.append("AND ").append(HAS_ACTIVE_CLINIC).append("AND LOWER(TRIM(l.city)) IN :cityAliases ");
            params.put("cityAliases", cityAliases);
            if (location != null) {
                if (location.states() == null || location.states().isEmpty()) {
                    return List.of();
                }
                jpql.append("AND LOWER(TRIM(l.state)) IN :states ");
                params.put("states", location.states());
                if (location.locality() != null) {
                    Set<String> localityAliases = nonEmptyAliases(location.localityAliases(), location.locality());
                    if (localityAliases.isEmpty()) {
                        return List.of();
                    }
                    jpql.append("AND LOWER(TRIM(l.locality)) IN :localityAliases ");
                    params.put("localityAliases", localityAliases);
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

        if (normalizedQuery != null) {
            String escaped = normalizedQuery
                    .replace("!", "!!")
                    .replace("%", "!%")
                    .replace("_", "!_");
            jpql.append("AND (LOWER(TRIM(CONCAT(COALESCE(d.firstName, ''), ' ', COALESCE(d.lastName, '')))) LIKE :searchPattern ESCAPE '!' ")
                    .append("OR LOWER(TRIM(CONCAT('dr. ', COALESCE(d.firstName, ''), ' ', COALESCE(d.lastName, '')))) LIKE :searchPattern ESCAPE '!' ")
                    .append("OR LOWER(TRIM(COALESCE(s.name, ''))) LIKE :searchPattern ESCAPE '!' ")
                    .append("OR LOWER(TRIM(COALESCE(d.qualification, ''))) LIKE :searchPattern ESCAPE '!' ")
                    .append("OR EXISTS (SELECT 1 FROM DoctorLocation lq WHERE lq.doctor = d AND lq.active = true AND lq.archived = false ")
                    .append("AND (LOWER(TRIM(COALESCE(lq.clinicName, ''))) LIKE :searchPattern ESCAPE '!' ")
                    .append("OR LOWER(TRIM(COALESCE(lq.city, ''))) LIKE :searchPattern ESCAPE '!' ")
                    .append("OR LOWER(TRIM(COALESCE(lq.locality, ''))) LIKE :searchPattern ESCAPE '!'))) ");
            params.put("searchPattern", "%" + escaped + "%");
        }

        jpql.append("ORDER BY d.id ASC");

        int pageIndex = page != null ? page : 0;
        TypedQuery<Doctor> query = em.createQuery(jpql.toString(), Doctor.class);
        params.forEach(query::setParameter);
        query.setFirstResult(pageIndex * MAX_DISCOVERY_RESULTS);
        query.setMaxResults(MAX_DISCOVERY_RESULTS);
        List<Doctor> doctors = query.getResultList();

        if (doctors.isEmpty()) {
            return List.of();
        }

        List<Long> doctorIds = doctors.stream().map(Doctor::getId).toList();
        Map<Long, List<DoctorLocation>> locationsByDoctor = locationRepository.findAllActiveByDoctorIds(doctorIds).stream()
                .filter(clinic -> matchesClinicFilter(clinic, location, freeTextCityAliases))
                .collect(Collectors.groupingBy(l -> l.getDoctor().getId()));

        return doctors.stream().filter(doc -> (location == null && freeTextCityAliases.isEmpty())
                || locationsByDoctor.containsKey(doc.getId())
                || (districtUsesPracticeDistrict && doc.getVideoConsultationFee() != null))
                .map(doc -> toDiscoveryResponse(doc, locationsByDoctor.getOrDefault(doc.getId(), List.of())))
                .toList();
    }

    public DoctorDiscoveryResponse discoverDoctorById(Long doctorId) {
        if (doctorId == null || doctorId <= 0) {
            throw new BadRequestException("Doctor ID must be a positive integer.");
        }
        String jpql = "SELECT DISTINCT d FROM Doctor d " +
                "JOIN FETCH d.specialization s " +
                "JOIN d.user u " +
                "WHERE d.id = :doctorId " +
                "AND d.verificationStatus = :verifiedStatus " +
                "AND u.role = :doctorRole " +
                "AND " + DoctorApplicationRepository.PUBLIC_DISCOVERY_APPROVAL +
                " AND (d.videoConsultationFee IS NOT NULL OR " + HAS_ACTIVE_CLINIC + "))";
        List<Doctor> matches = em.createQuery(jpql, Doctor.class)
                .setParameter("doctorId", doctorId)
                .setParameter("verifiedStatus", VerificationStatus.VERIFIED)
                .setParameter("doctorRole", Role.DOCTOR)
                .setMaxResults(1)
                .getResultList();
        if (matches.isEmpty()) {
            throw new ResourceNotFoundException("Verified doctor not found for discovery");
        }
        Doctor doc = matches.getFirst();
        List<DoctorLocation> clinics = locationRepository.findAllActiveByDoctorIds(List.of(doc.getId()));
        if (clinics.isEmpty() && doc.getVideoConsultationFee() == null) {
            throw new ResourceNotFoundException("Verified doctor not found for discovery");
        }
        return toDiscoveryResponse(doc, clinics);
    }

    private DoctorDiscoveryResponse toDiscoveryResponse(Doctor doc, List<DoctorLocation> clinics) {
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

        String displayName = ("Dr. " + (doc.getFirstName() != null ? doc.getFirstName() : "")
                + " " + (doc.getLastName() != null ? doc.getLastName() : "")).trim();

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
    }

    private boolean matchesClinicFilter(DoctorLocation clinic, LocationSearchService.Filter location,
                                        Set<String> freeTextCityAliases) {
        if (location != null) {
            return matchesLocation(clinic, location);
        }
        if (!freeTextCityAliases.isEmpty()) {
            return clinic.getCity() != null
                    && freeTextCityAliases.contains(LgdDistrictDirectory.normalize(clinic.getCity()));
        }
        return true;
    }

    private boolean matchesLocation(DoctorLocation clinic, LocationSearchService.Filter location) {
        if (location.districtCode() != null) {
            return location.districtCode().equals(clinic.getLgdDistrictCode());
        }
        if (location.states() == null || location.states().isEmpty()) {
            return false;
        }
        Set<String> cityAliases = nonEmptyAliases(location.cityAliases(), location.city());
        Set<String> localityAliases = location.locality() == null
                ? Set.of()
                : nonEmptyAliases(location.localityAliases(), location.locality());
        return !cityAliases.isEmpty()
                && clinic.getCity() != null
                && cityAliases.contains(LgdDistrictDirectory.normalize(clinic.getCity()))
                && clinic.getState() != null
                && location.states().contains(LgdDistrictDirectory.normalize(clinic.getState()))
                && (location.locality() == null
                || (!localityAliases.isEmpty()
                && clinic.getLocality() != null
                && localityAliases.contains(LgdDistrictDirectory.normalize(clinic.getLocality()))));
    }

    private static Set<String> nonEmptyAliases(Set<String> aliases, String fallback) {
        if (aliases != null && !aliases.isEmpty()) {
            return aliases;
        }
        return fallback == null || fallback.isBlank() ? Set.of() : Set.of(LgdDistrictDirectory.normalize(fallback));
    }
}
