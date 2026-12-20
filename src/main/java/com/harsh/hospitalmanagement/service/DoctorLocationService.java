package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.DoctorLocation;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;
import com.harsh.hospitalmanagement.repository.AppointmentSlotRepository;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorLocationRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Manages clinic locations and video consultation fees for a doctor profile.
 *
 * <p>Policy on pre-approval clinic setup: active {@code Role.DOCTOR} profiles whose
 * {@code DoctorApplication} has not been {@code REJECTED} may prepare draft clinic details and
 * video fee metadata before final verification completes, because public discovery, availability,
 * slot generation, and booking independently enforce {@code VerificationStatus.VERIFIED},
 * {@code Role.DOCTOR}, and approved application status.
 */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class DoctorLocationService {

    private static final Pattern INDIAN_PIN_PATTERN = Pattern.compile("^[1-9][0-9]{5}$");
    private static final Pattern FORMATTED_PHONE_SEPARATORS = Pattern.compile("[\\s\\-()]+");
    private static final Pattern NORMALIZED_PHONE_PATTERN = Pattern.compile(
            "^(?:\\+91[1-9][0-9]{9}|\\+(?!91)[1-9][0-9]{7,14}|[0-9]{7,15})$");

    private final DoctorManagementAccess access;
    private final DoctorLocationRepository locations;
    private final AppointmentSlotRepository slots;
    private final LgdDistrictDirectory districts;
    private final DoctorApplicationRepository applications;

    @Autowired
    public DoctorLocationService(DoctorManagementAccess access, DoctorLocationRepository locations,
                                 AppointmentSlotRepository slots, LgdDistrictDirectory districts,
                                 DoctorApplicationRepository applications) {
        this.access = Objects.requireNonNull(access, "DoctorManagementAccess is required");
        this.locations = Objects.requireNonNull(locations, "DoctorLocationRepository is required");
        this.slots = Objects.requireNonNull(slots, "AppointmentSlotRepository is required");
        this.districts = Objects.requireNonNull(districts, "LgdDistrictDirectory is required");
        this.applications = Objects.requireNonNull(applications, "DoctorApplicationRepository is required");
    }

    public DoctorLocation create(Long doctorId, ClinicDetails details, Authentication authentication) {
        DoctorLocation clinic = new DoctorLocation();
        var managerAccess = access.requireManager(doctorId, authentication);
        requireProfileSetupAllowed(managerAccess);
        clinic.setDoctor(managerAccess.doctor());
        applyDetails(clinic, details);
        return locations.save(clinic);
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public List<DoctorLocation> listActive(Long doctorId, Authentication authentication) {
        return list(doctorId, false, authentication);
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public List<DoctorLocation> list(Long doctorId, boolean includeInactive, Authentication authentication) {
        access.requireManagerForRead(doctorId, authentication);
        return includeInactive
                ? locations.findAllByDoctor_IdAndArchivedFalseOrderByIdAsc(doctorId)
                : locations.findAllByDoctor_IdAndActiveTrueAndArchivedFalseOrderByIdAsc(doctorId);
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public DoctorLocation get(Long doctorId, Long locationId, Authentication authentication) {
        access.requireManagerForRead(doctorId, authentication);
        DoctorLocation clinic = requireClinic(doctorId, locationId);
        if (clinic.isArchived()) {
            throw new ResourceNotFoundException("Clinic not found for this doctor");
        }
        return clinic;
    }

    public DoctorLocation update(Long doctorId, Long locationId, ClinicDetails details, Authentication authentication) {
        requireProfileSetupAllowed(access.requireManager(doctorId, authentication));
        DoctorLocation clinic = requireNonArchivedClinic(doctorId, locationId);
        ClinicSnapshot before = ClinicSnapshot.of(clinic);
        applyDetails(clinic, details);
        if (!before.sameAs(ClinicSnapshot.of(clinic))) {
            slots.retireForLocation(doctorId, locationId);
        }
        return clinic;
    }

    public DoctorLocation patch(Long doctorId, Long locationId, PartialClinicDetails details, Authentication authentication) {
        requireProfileSetupAllowed(access.requireManager(doctorId, authentication));
        DoctorLocation clinic = requireNonArchivedClinic(doctorId, locationId);
        if (details == null) {
            throw new BadRequestException("Clinic update payload is required");
        }
        if (details.isEmpty()) {
            return clinic;
        }
        ClinicSnapshot before = ClinicSnapshot.of(clinic);
        applyPartialDetails(clinic, details);
        if (!before.sameAs(ClinicSnapshot.of(clinic))) {
            slots.retireForLocation(doctorId, locationId);
        }
        return clinic;
    }

    public void archive(Long doctorId, Long locationId, Authentication authentication) {
        requireProfileSetupAllowed(access.requireManager(doctorId, authentication));
        DoctorLocation clinic = requireClinic(doctorId, locationId);
        clinic.setActive(false);
        clinic.setArchived(true);
        slots.retireForLocation(doctorId, locationId);
    }

    public void setVideoFee(Long doctorId, BigDecimal fee, Authentication authentication) {
        var managerAccess = access.requireManager(doctorId, authentication);
        requireProfileSetupAllowed(managerAccess);
        var doctor = managerAccess.doctor();
        BigDecimal validated = ConsultationTerms.requireFee(fee);
        if (doctor.getVideoConsultationFee() == null || doctor.getVideoConsultationFee().compareTo(validated) != 0) {
            doctor.setVideoConsultationFee(validated);
            slots.retireVideoOffers(doctorId);
        }
    }

    public LgdDistrictDirectory.DistrictDetails updatePracticeDistrict(
            Long doctorId, Integer practiceStateCode, Integer practiceDistrictCode, Authentication authentication) {
        long doctorUserId = access.requireAuthorizedDoctorUserId(doctorId, authentication);
        // Match DoctorApplicationService lock ordering (doctor_applications -> doctors) to prevent AB-BA deadlocks.
        Long applicationId = applications.findIdByUserId(doctorUserId).orElse(null);
        DoctorApplication application = null;
        if (applicationId != null) {
            application = applications.findByIdForUpdate(applicationId).orElse(null);
            if (application != null && application.getStatus() == ApplicationStatus.REJECTED) {
                throw new ForbiddenException("Rejected doctor profiles cannot manage clinic or consultation offerings");
            }
        }
        int validatedDistrictCode = districts.requirePracticeDistrict(practiceStateCode, practiceDistrictCode);
        var managerAccess = access.requireManager(doctorId, authentication);
        requireProfileSetupAllowed(managerAccess);
        if (application == null) {
            throw new ConflictException(
                    "PRACTICE_DISTRICT_UNSUPPORTED",
                    "Registered practice district can only be updated for doctors with an application profile");
        }
        application.setPracticeLgdDistrictCode(validatedDistrictCode);
        applications.save(application);
        return districts.findDistrict(validatedDistrictCode)
                .orElseThrow(() -> new BadRequestException("Select a valid practice district"));
    }

    private void requireProfileSetupAllowed(DoctorManagementAccess.Access managerAccess) {
        var doctorUser = managerAccess.doctor().getUser();
        if (doctorUser == null || doctorUser.getId() == null
                || !applications.isNotRejectedApplication(doctorUser.getId())) {
            throw new ForbiddenException("Rejected doctor profiles cannot manage clinic or consultation offerings");
        }
    }

    private DoctorLocation requireClinic(Long doctorId, Long locationId) {
        return locations.findByIdAndDoctor_Id(locationId, doctorId)
                .orElseThrow(() -> new ResourceNotFoundException("Clinic not found for this doctor"));
    }

    private DoctorLocation requireNonArchivedClinic(Long doctorId, Long locationId) {
        DoctorLocation clinic = requireClinic(doctorId, locationId);
        if (clinic.isArchived()) {
            throw new ConflictException("An archived clinic cannot be updated");
        }
        return clinic;
    }

    private void applyDetails(DoctorLocation clinic, ClinicDetails details) {
        if (details == null) {
            throw new BadRequestException("Clinic details are required");
        }
        String clinicName = required(details.clinicName(), 255, "Clinic name");
        String addressLine1 = required(details.addressLine1(), 255, "Address line 1");
        String addressLine2 = optionalText(details.addressLine2(), 255, "Address line 2");
        String locality = required(details.locality(), 120, "Locality");
        String city = required(details.city(), 120, "City");
        String canonicalState = requireCanonicalState(details.state());
        String postalCode = requireIndianPin(details.postalCode());
        String contactPhone = requireNormalizedPhone(details.contactPhone());
        BigDecimal inClinicFee = ConsultationTerms.requireFee(details.inClinicFee());

        Integer districtCode = resolveDistrictCode(
                clinic, details.lgdDistrictCode(), false,
                locality, city, canonicalState, postalCode, false);

        assignClinicFields(clinic, clinicName, addressLine1, addressLine2, locality, city, canonicalState,
                postalCode, districtCode, contactPhone, inClinicFee, details.active());
    }

    private void applyPartialDetails(DoctorLocation clinic, PartialClinicDetails details) {
        if (details == null) {
            throw new BadRequestException("Clinic update payload is required");
        }
        if (Boolean.TRUE.equals(details.clearLgdDistrict()) && details.lgdDistrictCode() != null) {
            throw new BadRequestException("Cannot both specify and clear LGD district code");
        }
        String clinicName = details.clinicName() != null
                ? required(details.clinicName(), 255, "Clinic name")
                : clinic.getClinicName();
        String addressLine1 = details.addressLine1() != null
                ? required(details.addressLine1(), 255, "Address line 1")
                : clinic.getAddressLine1();
        String addressLine2 = details.addressLine2() != null
                ? optionalText(details.addressLine2(), 255, "Address line 2")
                : clinic.getAddressLine2();
        String locality = details.locality() != null
                ? required(details.locality(), 120, "Locality")
                : clinic.getLocality();
        String city = details.city() != null
                ? required(details.city(), 120, "City")
                : clinic.getCity();
        boolean clearDistrict = Boolean.TRUE.equals(details.clearLgdDistrict());
        boolean deactivatingWithoutStateChange = details.state() == null
                && Boolean.FALSE.equals(details.active())
                && details.lgdDistrictCode() == null
                && !clearDistrict;
        boolean preservingLegacyStateOnNonLocationPatch = details.state() == null
                && !Boolean.TRUE.equals(details.active())
                && details.lgdDistrictCode() == null
                && details.locality() == null
                && details.city() == null
                && details.postalCode() == null
                && !clearDistrict
                && clinic.getLgdDistrictCode() == null;
        String canonicalState = details.state() != null
                ? requireCanonicalState(details.state())
                : (deactivatingWithoutStateChange || preservingLegacyStateOnNonLocationPatch)
                        ? districts.canonicalState(clinic.getState()).orElseGet(() -> required(clinic.getState(), 120, "State"))
                        : requireCanonicalState(clinic.getState());
        String postalCode = details.postalCode() != null
                ? requireIndianPin(details.postalCode())
                : clinic.getPostalCode();
        String contactPhone = details.contactPhone() != null
                ? requireNormalizedPhone(details.contactPhone())
                : clinic.getContactPhone();
        BigDecimal inClinicFee = details.inClinicFee() != null
                ? ConsultationTerms.requireFee(details.inClinicFee())
                : clinic.getInClinicFee();
        boolean active = details.active() != null ? details.active() : clinic.isActive();

        Integer districtCode = resolveDistrictCode(
                clinic, details.lgdDistrictCode(), clearDistrict,
                locality, city, canonicalState, postalCode, deactivatingWithoutStateChange);

        assignClinicFields(clinic, clinicName, addressLine1, addressLine2, locality, city, canonicalState,
                postalCode, districtCode, contactPhone, inClinicFee, active);
    }

    private Integer resolveDistrictCode(
            DoctorLocation clinic,
            Integer requestedDistrictCode,
            boolean clearDistrict,
            String locality,
            String city,
            String canonicalState,
            String postalCode,
            boolean allowLegacyDeactivation) {
        if (clearDistrict) {
            return null;
        }
        if (requestedDistrictCode != null) {
            var district = districts.findDistrict(requestedDistrictCode)
                    .orElseThrow(() -> new BadRequestException("Unknown LGD district code"));
            if (!district.stateName().equals(canonicalState)) {
                throw new BadRequestException("LGD district does not belong to the clinic state");
            }
            return requestedDistrictCode;
        }
        if (clinic.getId() == null || clinic.getLgdDistrictCode() == null) {
            return null;
        }

        boolean sameLocality = sameLocationText(clinic.getLocality(), locality);
        boolean sameCity = sameLocationText(clinic.getCity(), city);
        boolean samePostalCode = Objects.equals(
                clinic.getPostalCode() != null ? clinic.getPostalCode().strip() : null,
                postalCode);
        String existingCanonicalState = districts.canonicalState(clinic.getState()).orElse(null);
        boolean sameState = Objects.equals(existingCanonicalState, canonicalState);

        if (sameLocality && sameCity && samePostalCode) {
            if (!sameState) {
                if (allowLegacyDeactivation && existingCanonicalState == null) {
                    return null;
                }
                throw new BadRequestException("LGD district does not belong to the clinic state");
            }
            return clinic.getLgdDistrictCode();
        }
        return null;
    }

    private static boolean sameLocationText(String existing, String updated) {
        if (existing == null || updated == null) {
            return false;
        }
        return LgdDistrictDirectory.canonicalLocationName(existing)
                .equals(LgdDistrictDirectory.canonicalLocationName(updated));
    }

    private static void assignClinicFields(
            DoctorLocation clinic,
            String clinicName,
            String addressLine1,
            String addressLine2,
            String locality,
            String city,
            String canonicalState,
            String postalCode,
            Integer districtCode,
            String contactPhone,
            BigDecimal inClinicFee,
            boolean active) {
        clinic.setClinicName(clinicName);
        clinic.setAddressLine1(addressLine1);
        clinic.setAddressLine2(addressLine2);
        clinic.setLocality(locality);
        clinic.setCity(city);
        clinic.setState(canonicalState);
        clinic.setPostalCode(postalCode);
        clinic.setLgdDistrictCode(districtCode);
        clinic.setContactPhone(contactPhone);
        clinic.setInClinicFee(inClinicFee);
        clinic.setActive(active);
    }

    private String requireCanonicalState(String rawState) {
        String trimmedState = required(rawState, 120, "State");
        return districts.canonicalState(trimmedState)
                .orElseThrow(() -> new BadRequestException("Select a valid Indian state or union territory"));
    }

    private String requireIndianPin(String rawPin) {
        String trimmedPin = required(rawPin, 20, "Postal code");
        if (!INDIAN_PIN_PATTERN.matcher(trimmedPin).matches()) {
            throw new BadRequestException("Postal code must be a valid 6-digit Indian PIN code");
        }
        return trimmedPin;
    }

    private String requireNormalizedPhone(String rawPhone) {
        String trimmed = required(rawPhone, 32, "Contact phone");
        String normalized = FORMATTED_PHONE_SEPARATORS.matcher(trimmed).replaceAll("");
        if (!NORMALIZED_PHONE_PATTERN.matcher(normalized).matches()) {
            throw new BadRequestException("Contact phone must be a valid normalized phone number");
        }
        String digits = normalized.startsWith("+") ? normalized.substring(1) : normalized;
        if (digits.chars().noneMatch(ch -> ch != '0')) {
            throw new BadRequestException("Contact phone must be a valid normalized phone number");
        }
        return normalized;
    }

    private String optionalText(String value, int maxLength, String label) {
        TextInputSanitizer.rejectNulCharacters(value, label);
        return value == null || value.isBlank() ? null : required(value, maxLength, label);
    }

    private String required(String value, int maxLength, String label) {
        return TextInputSanitizer.requireBoundedText(value, maxLength, label);
    }

    public record ClinicDetails(String clinicName, String addressLine1, String addressLine2, String locality,
                                String city, String state, String postalCode, String contactPhone,
                                BigDecimal inClinicFee, boolean active, Integer lgdDistrictCode) {
        public ClinicDetails(String clinicName, String addressLine1, String addressLine2, String locality,
                             String city, String state, String postalCode, String contactPhone,
                             BigDecimal inClinicFee, boolean active) {
            this(clinicName, addressLine1, addressLine2, locality, city, state, postalCode, contactPhone,
                    inClinicFee, active, null);
        }
    }

    public record PartialClinicDetails(String clinicName, String addressLine1, String addressLine2, String locality,
                                       String city, String state, String postalCode, String contactPhone,
                                       BigDecimal inClinicFee, Boolean active, Integer lgdDistrictCode,
                                       Boolean clearLgdDistrict) {
        public PartialClinicDetails(String clinicName, String addressLine1, String addressLine2, String locality,
                                    String city, String state, String postalCode, String contactPhone,
                                    BigDecimal inClinicFee, Boolean active, Integer lgdDistrictCode) {
            this(clinicName, addressLine1, addressLine2, locality, city, state, postalCode, contactPhone,
                    inClinicFee, active, lgdDistrictCode, null);
        }

        boolean isEmpty() {
            return clinicName == null && addressLine1 == null && addressLine2 == null
                    && locality == null && city == null && state == null && postalCode == null
                    && contactPhone == null && inClinicFee == null && active == null
                    && lgdDistrictCode == null && !Boolean.TRUE.equals(clearLgdDistrict);
        }
    }

    private record ClinicSnapshot(
            String clinicName,
            String addressLine1,
            String addressLine2,
            String locality,
            String city,
            String state,
            String postalCode,
            Integer lgdDistrictCode,
            String contactPhone,
            BigDecimal inClinicFee,
            boolean active) {

        static ClinicSnapshot of(DoctorLocation clinic) {
            return new ClinicSnapshot(
                    clinic.getClinicName(),
                    clinic.getAddressLine1(),
                    clinic.getAddressLine2(),
                    clinic.getLocality(),
                    clinic.getCity(),
                    clinic.getState(),
                    clinic.getPostalCode(),
                    clinic.getLgdDistrictCode(),
                    clinic.getContactPhone(),
                    clinic.getInClinicFee(),
                    clinic.isActive());
        }

        boolean sameAs(ClinicSnapshot other) {
            return Objects.equals(clinicName, other.clinicName)
                    && Objects.equals(addressLine1, other.addressLine1)
                    && Objects.equals(addressLine2, other.addressLine2)
                    && Objects.equals(locality, other.locality)
                    && Objects.equals(city, other.city)
                    && Objects.equals(state, other.state)
                    && Objects.equals(postalCode, other.postalCode)
                    && Objects.equals(lgdDistrictCode, other.lgdDistrictCode)
                    && Objects.equals(contactPhone, other.contactPhone)
                    && sameFee(inClinicFee, other.inClinicFee)
                    && active == other.active;
        }

        private static boolean sameFee(BigDecimal left, BigDecimal right) {
            if (left == null || right == null) {
                return left == right;
            }
            return left.compareTo(right) == 0;
        }
    }
}
