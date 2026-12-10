package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.DoctorDirectoryResponse;
import com.harsh.hospitalmanagement.dto.DoctorManagementProfileResponse;
import com.harsh.hospitalmanagement.dto.DoctorRegisterRequest;
import com.harsh.hospitalmanagement.dto.DoctorRequest;
import com.harsh.hospitalmanagement.dto.DoctorUpdateRequest;
import com.harsh.hospitalmanagement.dto.SpecializationResponse;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.AuditEventType;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Service
public class DoctorService {

    private final DoctorRepository doctorRepository;
    private final UserRepository userRepository;
    private final SpecializationRepository specializationRepository;
    private final AuditLogService auditLogService;
    private final PasswordEncoder passwordEncoder;
    private final DoctorApplicationRepository doctorApplicationRepository;
    private final LgdDistrictDirectory districts;
    @Autowired(required = false)
    private DatabaseIdentityWrites identityWrites;

    public DoctorService(
            DoctorRepository doctorRepository,
            UserRepository userRepository,
            SpecializationRepository specializationRepository,
            AuditLogService auditLogService,
            Optional<PasswordEncoder> passwordEncoder,
            DoctorApplicationRepository doctorApplicationRepository,
            LgdDistrictDirectory districts) {

        this.doctorRepository = doctorRepository;
        this.userRepository = userRepository;
        this.specializationRepository = specializationRepository;
        this.auditLogService = auditLogService;
        this.passwordEncoder = passwordEncoder.orElseGet(BCryptPasswordEncoder::new);
        this.doctorApplicationRepository = doctorApplicationRepository;
        this.districts = districts;
    }

    @Transactional(readOnly = true)
    public List<DoctorDirectoryResponse> getDirectoryDoctors(int page) {
        if (page < 0 || page > 1000) {
            throw new BadRequestException("Query parameter 'page' must be between 0 and 1000.");
        }
        return doctorRepository.findDirectoryDoctors(PageRequest.of(page, DoctorDiscoveryService.MAX_DISCOVERY_RESULTS));
    }

    @Transactional(readOnly = true)
    public DoctorDirectoryResponse getDirectoryDoctor(Long id) {
        return doctorRepository.findDirectoryDoctorById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));
    }

    @Transactional(readOnly = true)
    public List<Doctor> getAdminDoctors(LocalAccount actor) {
        ActorRoleGuard.requireRole(userRepository, actor, Role.ADMIN, "Administrator access is required");
        return doctorRepository.findAdminDoctors(actor.id());
    }

    @Transactional(readOnly = true)
    public Doctor getAdminDoctor(Long id, LocalAccount actor) {
        ActorRoleGuard.requireRole(userRepository, actor, Role.ADMIN, "Administrator access is required");
        return doctorRepository.findAdminDoctorById(id, actor.id())
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public DoctorManagementProfileResponse getMyManagementProfile(LocalAccount actor) {
        ActorRoleGuard.requireRole(userRepository, actor, Role.DOCTOR, "Doctor access is required");
        Doctor doctor = doctorRepository.findByUser_Id(actor.id())
                .orElseThrow(() -> new ResourceNotFoundException("Doctor profile not found"));

        DoctorApplication application = doctorApplicationRepository.findByUser_Id(actor.id()).orElse(null);
        Integer practiceDistrictCode = application != null ? application.getPracticeLgdDistrictCode() : null;
        LgdDistrictDirectory.DistrictDetails districtDetails = practiceDistrictCode != null
                ? districts.findDistrict(practiceDistrictCode).orElse(null)
                : null;

        Specialization specialization = doctor.getSpecialization();
        SpecializationResponse specializationResponse = null;
        if (specialization != null) {
            specializationResponse = new SpecializationResponse();
            specializationResponse.setId(specialization.getId());
            specializationResponse.setName(specialization.getName());
            specializationResponse.setDescription(specialization.getDescription());
        }

        return new DoctorManagementProfileResponse(
                doctor.getId(),
                doctor.getFirstName(),
                doctor.getLastName(),
                doctor.getQualification(),
                doctor.getExperience(),
                specializationResponse,
                doctor.getVerificationStatus(),
                application != null ? application.getStatus() : null,
                districtDetails != null ? districtDetails.stateCode() : null,
                districtDetails != null ? districtDetails.stateName() : null,
                practiceDistrictCode,
                districtDetails != null ? districtDetails.districtName() : null,
                doctor.getVideoConsultationFee()
        );
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Doctor registerDoctor(DoctorRegisterRequest request) {
        if (request == null) {
            throw new BadRequestException("Registration details are required");
        }

        String trimmedEmail = TextInputSanitizer.requireBoundedText(request.getEmail(), 255, "Email");
        String normalizedEmail = trimmedEmail.toLowerCase(Locale.ROOT);
        TextInputSanitizer.requireValidBcryptPassword(request.getPassword());
        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new BadRequestException("Email already exists");
        }

        int practiceDistrictCode = districts.requirePracticeDistrict(
                request.getPracticeStateCode(), request.getPracticeDistrictCode());
        Specialization specialization = specializationRepository.findById(request.getSpecializationId())
                .orElseThrow(() -> new ResourceNotFoundException("Specialization not found"));
        String firstName = TextInputSanitizer.requireBoundedText(request.getFirstName(), 255, "First name");
        String lastName = TextInputSanitizer.requireBoundedText(request.getLastName(), 255, "Last name");
        String qualification = TextInputSanitizer.requireBoundedText(request.getQualification(), 255, "Qualification");

        User user = new User();
        user.setEmail(normalizedEmail);
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setRole(Role.DOCTOR);
        // This public signup creates a new unverified doctor and its pending application together.
        User savedUser = identityWrites != null
                ? identityWrites.registerDoctor(user, null, null)
                : userRepository.save(user);

        Doctor doctor = new Doctor();
        doctor.setUser(savedUser);
        doctor.setSpecialization(specialization);
        doctor.setFirstName(firstName);
        doctor.setLastName(lastName);
        doctor.setQualification(qualification);
        doctor.setExperience(request.getExperience());
        doctor.setVerificationStatus(VerificationStatus.UNVERIFIED);
        Doctor savedDoctor = doctorRepository.save(doctor);

        DoctorApplication app = new DoctorApplication();
        app.setUser(savedUser);
        app.setSpecialization(specialization);
        app.setFirstName(doctor.getFirstName());
        app.setLastName(doctor.getLastName());
        app.setQualification(doctor.getQualification());
        app.setExperience(doctor.getExperience());
        app.setPracticeLgdDistrictCode(practiceDistrictCode);
        app.setStatus(ApplicationStatus.PENDING);
        app.setCreatedAt(LocalDateTime.now());
        doctorApplicationRepository.save(app);

        auditLogService.logEvent(
                AuditEventType.ADMIN_CREATED_DOCTOR,
                savedUser.getEmail(),
                "ROLE_DOCTOR",
                "Doctor",
                savedDoctor.getId(),
                "Doctor self-registered profile pending verification",
                null
        );

        return savedDoctor;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Doctor saveDoctor(Doctor doctor) {
        if (doctor == null) {
            throw new IllegalArgumentException("Doctor must not be null");
        }
        if (doctor.getId() == null) {
            return doctorRepository.save(doctor);
        }

        Doctor existing = doctorRepository.findByIdForUpdate(doctor.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));
        existing.setFirstName(doctor.getFirstName());
        existing.setLastName(doctor.getLastName());
        existing.setQualification(doctor.getQualification());
        existing.setExperience(doctor.getExperience());
        existing.setBio(doctor.getBio());
        existing.setGender(doctor.getGender());
        existing.setProfilePhotoUrl(doctor.getProfilePhotoUrl());
        if (doctor.getSpecialization() != null) {
            existing.setSpecialization(doctor.getSpecialization());
        }
        if (doctor.getVideoConsultationFee() != null) {
            existing.setVideoConsultationFee(doctor.getVideoConsultationFee());
        }
        return doctorRepository.save(existing);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Doctor createDoctor(DoctorRequest request, String adminEmail) {

        User user = userRepository.findById(request.getUserId())
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        Specialization specialization =
                specializationRepository.findById(request.getSpecializationId())
                        .orElseThrow(() -> new ResourceNotFoundException("Specialization not found"));

        String firstName = TextInputSanitizer.requireBoundedText(request.getFirstName(), 255, "First name");
        String lastName = TextInputSanitizer.requireBoundedText(request.getLastName(), 255, "Last name");
        String qualification = TextInputSanitizer.requireBoundedText(request.getQualification(), 255, "Qualification");

        Doctor doctor = new Doctor();

        doctor.setUser(user);
        doctor.setSpecialization(specialization);
        doctor.setFirstName(firstName);
        doctor.setLastName(lastName);
        doctor.setQualification(qualification);
        doctor.setExperience(request.getExperience());

        Doctor savedDoctor = doctorRepository.save(doctor);

        auditLogService.logEvent(
                AuditEventType.ADMIN_CREATED_DOCTOR,
                adminEmail != null ? adminEmail : "admin",
                "ROLE_ADMIN",
                "Doctor",
                savedDoctor.getId(),
                "Admin created doctor profile for User ID " + user.getId(),
                null
        );

        return savedDoctor;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Doctor createDoctor(DoctorRequest request) {
        return createDoctor(request, "admin");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Doctor updateDoctor(Long id, DoctorUpdateRequest request, String adminEmail) {

        Doctor doctor = doctorRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));

        Specialization specialization =
                specializationRepository.findById(request.getSpecializationId())
                        .orElseThrow(() -> new ResourceNotFoundException("Specialization not found"));

        String firstName = TextInputSanitizer.requireBoundedText(request.getFirstName(), 255, "First name");
        String lastName = TextInputSanitizer.requireBoundedText(request.getLastName(), 255, "Last name");
        String qualification = TextInputSanitizer.requireBoundedText(request.getQualification(), 255, "Qualification");

        doctor.setSpecialization(specialization);
        doctor.setFirstName(firstName);
        doctor.setLastName(lastName);
        doctor.setQualification(qualification);
        doctor.setExperience(request.getExperience());

        Doctor savedDoctor = doctorRepository.save(doctor);

        auditLogService.logEvent(
                AuditEventType.ADMIN_UPDATED_DOCTOR,
                adminEmail != null ? adminEmail : "admin",
                "ROLE_ADMIN",
                "Doctor",
                savedDoctor.getId(),
                "Admin updated doctor profile for Doctor ID " + savedDoctor.getId(),
                null
        );

        return savedDoctor;
    }
}
