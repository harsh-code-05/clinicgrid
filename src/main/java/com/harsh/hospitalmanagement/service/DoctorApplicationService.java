package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.DoctorApplyRequest;
import com.harsh.hospitalmanagement.dto.DoctorRegisterRequest;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;
import com.harsh.hospitalmanagement.repository.AppointmentSlotRepository;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.BooleanSupplier;

@Service
public class DoctorApplicationService {

    private final DoctorApplicationRepository doctorApplicationRepository;
    private final UserRepository userRepository;
    private final DoctorRepository doctorRepository;
    private final SpecializationRepository specializationRepository;
    private final PasswordEncoder passwordEncoder;
    private final LgdDistrictDirectory districts;
    private final AppointmentSlotRepository appointmentSlotRepository;
    @PersistenceContext
    private EntityManager entityManager;
    @Autowired(required = false)
    private HttpSessionRevocationRegistry sessionRevocationRegistry;
    @Autowired(required = false)
    private DatabaseIdentityWrites identityWrites;

    @Autowired
    public DoctorApplicationService(
            DoctorApplicationRepository doctorApplicationRepository,
            UserRepository userRepository,
            DoctorRepository doctorRepository,
            SpecializationRepository specializationRepository,
            PasswordEncoder passwordEncoder,
            LgdDistrictDirectory districts,
            AppointmentSlotRepository appointmentSlotRepository) {

        this.doctorApplicationRepository = java.util.Objects.requireNonNull(
                doctorApplicationRepository, "DoctorApplicationRepository is required");
        this.userRepository = java.util.Objects.requireNonNull(userRepository, "UserRepository is required");
        this.doctorRepository = java.util.Objects.requireNonNull(doctorRepository, "DoctorRepository is required");
        this.specializationRepository = java.util.Objects.requireNonNull(
                specializationRepository, "SpecializationRepository is required");
        this.passwordEncoder = java.util.Objects.requireNonNull(passwordEncoder, "PasswordEncoder is required");
        this.districts = java.util.Objects.requireNonNull(districts, "LgdDistrictDirectory is required");
        this.appointmentSlotRepository = java.util.Objects.requireNonNull(
                appointmentSlotRepository, "AppointmentSlotRepository is required");
    }

    /**
     * Public registration: creates a new User (Role.PATIENT) then submits a pending application.
     * The user does NOT receive Role.DOCTOR until an Admin approves.
     */
    @Transactional
    public DoctorApplication registerDoctor(DoctorRegisterRequest request) {

        String trimmedEmail = TextInputSanitizer.requireBoundedText(request.getEmail(), 255, "Email");
        String normalizedEmail = trimmedEmail.toLowerCase(java.util.Locale.ROOT);
        TextInputSanitizer.requireValidBcryptPassword(request.getPassword());
        if (userRepository.existsByEmail(trimmedEmail) || userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new BadRequestException("Email already exists");
        }

        int practiceDistrictCode = districts.requirePracticeDistrict(
                request.getPracticeStateCode(), request.getPracticeDistrictCode());
        Specialization specialization = specializationRepository
                .findById(request.getSpecializationId())
                .orElseThrow(() -> new ResourceNotFoundException("Specialization not found"));
        String firstName = TextInputSanitizer.requireBoundedText(request.getFirstName(), 255, "First name");
        String lastName = TextInputSanitizer.requireBoundedText(request.getLastName(), 255, "Last name");
        String qualification = TextInputSanitizer.requireBoundedText(request.getQualification(), 255, "Qualification");

        // Create user with PATIENT role — never DOCTOR until approved
        User user = new User();
        user.setEmail(normalizedEmail);
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setRole(Role.PATIENT);
        user = identityWrites != null ? identityWrites.registerPatient(user) : userRepository.save(user);

        DoctorApplication application = new DoctorApplication();
        application.setUser(user);
        application.setSpecialization(specialization);
        application.setFirstName(firstName);
        application.setLastName(lastName);
        application.setQualification(qualification);
        application.setExperience(request.getExperience());
        application.setPracticeLgdDistrictCode(practiceDistrictCode);
        application.setStatus(ApplicationStatus.PENDING);
        application.setCreatedAt(LocalDateTime.now());

        return doctorApplicationRepository.save(application);
    }

    /**
     * Authenticated applicant flow: an existing user (e.g., a Google OAuth PATIENT)
     * submits a doctor application without re-creating their account.
     */
    @Transactional
    public DoctorApplication applyForDoctor(DoctorApplyRequest request, Long userId) {

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        if (user.getRole() == Role.DOCTOR) {
            throw new BadRequestException("User is already a doctor");
        }
        if (user.getRole() != Role.PATIENT) {
            throw new ForbiddenException("Only patient accounts can submit a doctor application");
        }

        if (doctorApplicationRepository.existsByUser_IdAndStatus(user.getId(), ApplicationStatus.PENDING)) {
            throw new BadRequestException("You already have a pending doctor application");
        }

        // Check if user already has an approved application (DOCTOR profile exists)
        if (doctorRepository.existsByUser_Id(user.getId())) {
            throw new BadRequestException("A doctor profile already exists for this user");
        }

        String firstName = TextInputSanitizer.requireBoundedText(request.getFirstName(), 255, "First name");
        String lastName = TextInputSanitizer.requireBoundedText(request.getLastName(), 255, "Last name");
        String qualification = TextInputSanitizer.requireBoundedText(request.getQualification(), 255, "Qualification");
        int practiceDistrictCode = districts.requirePracticeDistrict(
                request.getPracticeStateCode(), request.getPracticeDistrictCode());
        Specialization specialization = specializationRepository
                .findById(request.getSpecializationId())
                .orElseThrow(() -> new ResourceNotFoundException("Specialization not found"));

        DoctorApplication application = new DoctorApplication();
        application.setUser(user);
        application.setSpecialization(specialization);
        application.setFirstName(firstName);
        application.setLastName(lastName);
        application.setQualification(qualification);
        application.setExperience(request.getExperience());
        application.setPracticeLgdDistrictCode(practiceDistrictCode);
        application.setStatus(ApplicationStatus.PENDING);
        application.setCreatedAt(LocalDateTime.now());

        return doctorApplicationRepository.save(application);
    }

    /**
     * Returns all PENDING doctor applications (ADMIN only).
     */
    public List<DoctorApplication> getPendingApplications() {
        return doctorApplicationRepository.findByStatus(ApplicationStatus.PENDING);
    }

    /**
     * Returns a specific doctor application by ID (ADMIN only).
     */
    public DoctorApplication getApplicationById(Long id) {
        return doctorApplicationRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor application not found"));
    }

    /**
     * Approves a pending application: promotes User to DOCTOR and creates Doctor profile.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DoctorApplication approveApplication(Long id, Long adminId) {

        BooleanSupplier activeSessionCheck = ActorRoleGuard.resolveRequestSessionGuard(adminId, sessionRevocationRegistry);
        requireActiveAdminSession(activeSessionCheck);

        DoctorApplication application = doctorApplicationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor application not found"));

        if (application.getStatus() != ApplicationStatus.PENDING) {
            throw new BadRequestException("Only pending applications can be approved");
        }

        requireAdminUser(adminId, "Only admins can approve doctor applications");

        // Maintain strict lock order: DoctorApplication -> Doctor -> User.
        User applicant = application.getUser();
        Long applicantId = applicant != null ? applicant.getId() : null;
        Long existingDoctorId = applicantId != null
                ? doctorRepository.findIdByUserId(applicantId).orElse(null)
                : null;
        Doctor existingDoctor = existingDoctorId != null
                ? doctorRepository.findByIdForUpdate(existingDoctorId).orElse(null)
                : null;
        User lockedApplicant = applicantId != null ? lockAndRefreshUser(applicantId) : applicant;
        User adminUser = requireAdminUser(adminId, "Only admins can approve doctor applications");
        verifyLiveAdminRole(adminId, activeSessionCheck, "Only admins can approve doctor applications");

        requireDoctorApplicant(lockedApplicant);
        Doctor doctor = existingDoctor != null ? existingDoctor : newDoctorProfile(lockedApplicant);
        changeApplicantRole(id, adminId, lockedApplicant, Role.DOCTOR, activeSessionCheck);

        // Create or update the Doctor profile using data from the application
        doctor.setSpecialization(application.getSpecialization());
        doctor.setFirstName(application.getFirstName());
        doctor.setLastName(application.getLastName());
        doctor.setQualification(application.getQualification());
        doctor.setExperience(application.getExperience());
        if (doctor.getVerificationStatus() == null) {
            doctor.setVerificationStatus(VerificationStatus.UNVERIFIED);
        }
        doctorRepository.save(doctor);

        // Update application state
        application.setStatus(ApplicationStatus.APPROVED);
        application.setReviewedAt(LocalDateTime.now());
        application.setReviewedBy(adminUser);

        return doctorApplicationRepository.save(application);
    }

    private User requireAdminUser(Long adminId, String forbiddenMessage) {
        User adminUser = userRepository.findById(adminId)
                .orElseThrow(() -> new ResourceNotFoundException("Admin user not found"));
        if (adminUser.getRole() != Role.ADMIN) {
            throw new ForbiddenException(forbiddenMessage);
        }
        return adminUser;
    }

    private void verifyLiveAdminRole(Long adminId, BooleanSupplier activeSessionCheck, String forbiddenMessage) {
        requireActiveAdminSession(activeSessionCheck);
        Role liveRole = userRepository.findRoleById(adminId).orElse(null);
        if (liveRole != Role.ADMIN) {
            throw new ForbiddenException(forbiddenMessage);
        }
    }

    private static void requireActiveAdminSession(BooleanSupplier activeSessionCheck) {
        if (activeSessionCheck != null && !activeSessionCheck.getAsBoolean()) {
            throw new ConflictException("ACCOUNT_SWITCHED",
                    "Your signed-in session expired or changed. Please sign in and try again.");
        }
    }

    private User lockAndRefreshUser(Long userId) {
        if (identityWrites != null) {
            return identityWrites.lockUser(userId, true)
                    .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        }
        User locked = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        if (entityManager != null && entityManager.contains(locked)) {
            entityManager.refresh(locked);
        }
        return locked;
    }

    private static void requireDoctorApplicant(User applicant) {
        if (applicant == null || applicant.getRole() == Role.ADMIN) {
            throw new ForbiddenException("An administrator account cannot be reviewed as a doctor applicant");
        }
    }

    private void changeApplicantRole(long applicationId, long adminId, User applicant, Role role,
                                     BooleanSupplier activeSessionCheck) {
        if (identityWrites != null) {
            identityWrites.changeApplicantRole(applicationId, adminId, applicant, role,
                    () -> requireActiveAdminSession(activeSessionCheck));
        } else {
            applicant.setRole(role);
            userRepository.save(applicant);
        }
    }

    private static Doctor newDoctorProfile(User applicant) {
        Doctor newDoc = new Doctor();
        newDoc.setUser(applicant);
        newDoc.setVerificationStatus(VerificationStatus.UNVERIFIED);
        return newDoc;
    }

    /**
     * Rejects a pending application. Applicants who already held Role.DOCTOR or a Doctor profile
     * (from DoctorService self-registration) are demoted to Role.PATIENT with rejected verification
     * and retired appointment slots so they cannot retain doctor privileges.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DoctorApplication rejectApplication(Long id, String reason, Long adminId) {

        BooleanSupplier activeSessionCheck = ActorRoleGuard.resolveRequestSessionGuard(adminId, sessionRevocationRegistry);
        requireActiveAdminSession(activeSessionCheck);

        DoctorApplication application = doctorApplicationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor application not found"));

        if (application.getStatus() != ApplicationStatus.PENDING) {
            throw new BadRequestException("Only pending applications can be rejected");
        }

        String normalizedReason = TextInputSanitizer.requireBoundedText(reason, 255, "Rejection reason");

        requireAdminUser(adminId, "Only admins can reject doctor applications");

        User applicant = application.getUser();
        Long applicantId = applicant != null ? applicant.getId() : null;
        Long lockedDoctorId = null;
        if (applicant != null) {
            Long existingDoctorId = applicantId != null
                    ? doctorRepository.findIdByUserId(applicantId).orElse(null)
                    : null;
            if (existingDoctorId != null) {
                Doctor lockedDoctor = doctorRepository.findByIdForUpdate(existingDoctorId).orElse(null);
                if (lockedDoctor != null) {
                    lockedDoctor.setVerificationStatus(VerificationStatus.REJECTED);
                    doctorRepository.save(lockedDoctor);
                    lockedDoctorId = lockedDoctor.getId();
                }
            }
            User lockedApplicant = applicantId != null ? lockAndRefreshUser(applicantId) : applicant;
            requireDoctorApplicant(lockedApplicant);
            if (lockedApplicant.getRole() == Role.DOCTOR) {
                verifyLiveAdminRole(adminId, activeSessionCheck, "Only admins can reject doctor applications");
                changeApplicantRole(id, adminId, lockedApplicant, Role.PATIENT, activeSessionCheck);
            }
        }
        User adminUser = requireAdminUser(adminId, "Only admins can reject doctor applications");
        verifyLiveAdminRole(adminId, activeSessionCheck, "Only admins can reject doctor applications");

        application.setStatus(ApplicationStatus.REJECTED);
        application.setRejectionReason(normalizedReason);
        application.setReviewedAt(LocalDateTime.now());
        application.setReviewedBy(adminUser);

        DoctorApplication saved = doctorApplicationRepository.save(application);
        if (lockedDoctorId != null) {
            appointmentSlotRepository.retireAllForDoctor(lockedDoctorId);
        }
        return saved;
    }

    /**
     * Allows an applicant to check the status of their own application.
     */
    public DoctorApplication getMyApplication(Long userId) {

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        return doctorApplicationRepository.findByUser_Id(user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("No doctor application found for this user"));
    }
}
