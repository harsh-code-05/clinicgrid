package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.DoctorAvailabilityRequest;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.DoctorAvailability;
import com.harsh.hospitalmanagement.entity.DoctorVerificationDocument;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.VerificationDocumentKind;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorVerificationHistoryRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.storage.DocumentStorage;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.EmbeddedDatabaseConnection;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop", showSql = false)
@AutoConfigureTestDatabase(connection = EmbeddedDatabaseConnection.H2,
        replace = AutoConfigureTestDatabase.Replace.ANY)
@Import({
        DoctorApplicationService.class,
        DoctorLocationService.class,
        DoctorAvailabilityService.class,
        AppointmentSlotService.class,
        DoctorVerificationService.class,
        DoctorManagementAccess.class,
        AuditLogService.class,
        LgdDistrictDirectory.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DoctorApprovalEnforcementIntegrationTest {

    @Autowired private DoctorApplicationService doctorApplicationService;
    @Autowired private DoctorLocationService doctorLocationService;
    @Autowired private DoctorAvailabilityService doctorAvailabilityService;
    @Autowired private AppointmentSlotService appointmentSlotService;
    @Autowired private DoctorVerificationService doctorVerificationService;
    @Autowired private DoctorApplicationRepository applicationRepository;
    @Autowired private DoctorVerificationHistoryRepository historyRepository;
    @Autowired private EntityManager entityManager;
    @Autowired private PlatformTransactionManager transactionManager;

    @MockitoBean
    private PasswordEncoder passwordEncoder;

    @MockitoBean
    private DocumentStorage documentStorage;

    @Test
    void pendingApplicationPermitsDraftLocationButBlocksSchedulingAndVerificationEvenForVerifiedDoctors() {
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        WorkflowFixture fixture = transactions.execute(ignored -> createFixture(ApplicationStatus.PENDING));

        LocalAccount doctorAccount = new LocalAccount(fixture.doctorUserId(), fixture.doctorEmail());
        LocalAccount adminAccount = new LocalAccount(fixture.adminUserId(), fixture.adminEmail());
        Authentication doctorAuth = auth(doctorAccount, Role.DOCTOR);
        Authentication adminAuth = auth(adminAccount, Role.ADMIN);

        // Pre-approval draft clinic setup is intentionally allowed while PENDING
        var clinic = doctorLocationService.create(
                fixture.doctorId(),
                new DoctorLocationService.ClinicDetails(
                        "Draft Clinic", "10 Main Rd", null, "Central", "Pune", "Maharashtra", "411001",
                        "+91 9000000001", new BigDecimal("500.00"), true),
                doctorAuth);
        assertThat(clinic.getId()).isNotNull();

        // Fail-closed repository check: PENDING returns false for doctor operations
        assertThat(transactions.<Boolean>execute(ignored -> applicationRepository.isEligibleForDoctorOperations(fixture.doctorUserId())))
                .isFalse();
        assertThat(transactions.<Boolean>execute(ignored -> applicationRepository.isNotRejectedApplication(fixture.doctorUserId())))
                .isTrue();

        DoctorAvailabilityRequest availReq = new DoctorAvailabilityRequest();
        availReq.setDoctorId(fixture.doctorId());
        availReq.setDate(LocalDate.now().plusDays(7));
        availReq.setStartTime(LocalTime.of(10, 0));
        availReq.setEndTime(LocalTime.of(11, 0));
        availReq.setConsultationMode(ConsultationMode.IN_CLINIC);
        availReq.setLocationId(clinic.getId());

        // Even if Doctor.verificationStatus was set to VERIFIED manually, unapproved application blocks scheduling for both doctor & admin
        assertThatThrownBy(() -> doctorAvailabilityService.createAvailability(availReq, doctorAccount, false))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor application must be approved before availability can be managed");
        assertThatThrownBy(() -> doctorAvailabilityService.createAvailability(availReq, adminAccount, true))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor application must be approved before availability can be managed");
        assertThatThrownBy(() -> doctorAvailabilityService.updateAvailability(fixture.existingAvailabilityId(), availReq, doctorAccount, false))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor application must be approved before availability can be managed");
        assertThatThrownBy(() -> doctorAvailabilityService.updateAvailability(fixture.existingAvailabilityId(), availReq, adminAccount, true))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor application must be approved before availability can be managed");

        assertThatThrownBy(() -> appointmentSlotService.generateSlots(fixture.existingAvailabilityId(), doctorAccount, false))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor application must be approved before appointment slots can be generated");
        assertThatThrownBy(() -> appointmentSlotService.generateSlots(fixture.existingAvailabilityId(), adminAccount, true))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor application must be approved before appointment slots can be generated");

        // Verification transition to VERIFIED is blocked while application is PENDING
        String version = transactions.execute(ignored -> {
            Doctor doc = entityManager.find(Doctor.class, fixture.doctorId());
            doc.setVerificationStatus(VerificationStatus.UNDER_REVIEW);
            return DoctorVerificationService.computeReviewVersion(
                    doc, historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId()));
        });
        assertThatThrownBy(() -> doctorVerificationService.transition(
                fixture.doctorId(), VerificationStatus.VERIFIED, null, version, adminAuth))
                .isInstanceOf(ConflictException.class)
                .hasMessage("Doctor application must be approved before verification approval");

        // Rejecting the application blocks even draft clinic setup and any further verification submissions
        doctorApplicationService.rejectApplication(fixture.applicationId(), "Incomplete registration", fixture.adminUserId());
        assertThat(transactions.<Boolean>execute(ignored -> applicationRepository.isEligibleForDoctorOperations(fixture.doctorUserId())))
                .isFalse();
        assertThat(transactions.<Boolean>execute(ignored -> applicationRepository.isNotRejectedApplication(fixture.doctorUserId())))
                .isFalse();

        assertThatThrownBy(() -> doctorLocationService.create(
                fixture.doctorId(),
                new DoctorLocationService.ClinicDetails(
                        "Post Reject Clinic", "20 Main Rd", null, "Central", "Pune", "Maharashtra", "411001",
                        "+91 9000000002", new BigDecimal("500.00"), true),
                adminAuth))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Rejected doctor profiles cannot manage clinic or consultation offerings");

        String postRejectVersion = transactions.execute(ignored -> {
            Doctor doc = entityManager.find(Doctor.class, fixture.doctorId());
            doc.setVerificationStatus(VerificationStatus.UNVERIFIED);
            return DoctorVerificationService.computeReviewVersion(
                    doc, historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId()));
        });
        assertThat(postRejectVersion).isNotNull();
        assertThatThrownBy(() -> doctorLocationService.create(
                fixture.doctorId(),
                new DoctorLocationService.ClinicDetails(
                        "Post Reject Clinic 2", "20 Main Rd", null, "Central", "Pune", "Maharashtra", "411001",
                        "+91 9000000002", new BigDecimal("500.00"), true),
                adminAuth))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Rejected doctor profiles cannot manage clinic or consultation offerings");
        assertThatThrownBy(() -> doctorVerificationService.transition(
                fixture.doctorId(), VerificationStatus.SUBMITTED, null, doctorAuth))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor or admin access is required");

        String submittedVersion = transactions.execute(ignored -> {
            Doctor doc = entityManager.find(Doctor.class, fixture.doctorId());
            doc.setVerificationStatus(VerificationStatus.SUBMITTED);
            return DoctorVerificationService.computeReviewVersion(
                    doc, historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId()));
        });
        assertThatThrownBy(() -> doctorVerificationService.transition(
                fixture.doctorId(), VerificationStatus.UNDER_REVIEW, null, submittedVersion, adminAuth))
                .isInstanceOf(ConflictException.class)
                .hasMessage("Rejected doctor application cannot undergo verification");
    }

    @Test
    void legacyAdminCreatedDoctorWithoutApplicationAndApprovedDoctorArePermittedToSchedule() {
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        WorkflowFixture legacy = transactions.execute(ignored -> createFixture(null));

        assertThat(transactions.<Boolean>execute(ignored -> applicationRepository.isEligibleForDoctorOperations(legacy.doctorUserId())))
                .isTrue();
        assertThat(transactions.<Boolean>execute(ignored -> applicationRepository.isNotRejectedApplication(legacy.doctorUserId())))
                .isTrue();

        LocalAccount legacyDoctorAccount = new LocalAccount(legacy.doctorUserId(), legacy.doctorEmail());
        var created = doctorAvailabilityService.createAvailability(
                videoAvailabilityRequest(legacy.doctorId(), LocalDate.now().plusDays(9)), legacyDoctorAccount, false);
        assertThat(created.getId()).isNotNull();
        assertThat(appointmentSlotService.generateSlots(created.getId(), legacyDoctorAccount, false)).hasSize(2);
    }

    private DoctorAvailabilityRequest videoAvailabilityRequest(Long doctorId, LocalDate date) {
        DoctorAvailabilityRequest req = new DoctorAvailabilityRequest();
        req.setDoctorId(doctorId);
        req.setDate(date);
        req.setStartTime(LocalTime.of(10, 0));
        req.setEndTime(LocalTime.of(11, 0));
        req.setConsultationMode(ConsultationMode.VIDEO);
        return req;
    }

    private Authentication auth(LocalAccount account, Role role) {
        var principal = new LocalAccount.PasswordPrincipal(account, "", role);
        return UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
    }

    private WorkflowFixture createFixture(ApplicationStatus applicationStatus) {
        String suffix = UUID.randomUUID().toString();
        User doctorUser = new User();
        doctorUser.setEmail("doc-" + suffix + "@test.invalid");
        doctorUser.setRole(Role.DOCTOR);
        entityManager.persist(doctorUser);

        User adminUser = new User();
        adminUser.setEmail("admin-" + suffix + "@test.invalid");
        adminUser.setRole(Role.ADMIN);
        entityManager.persist(adminUser);

        Specialization specialization = new Specialization();
        specialization.setName("Approval enforcement " + suffix);
        entityManager.persist(specialization);

        Doctor doctor = new Doctor();
        doctor.setUser(doctorUser);
        doctor.setSpecialization(specialization);
        doctor.setFirstName("Priya");
        doctor.setLastName("Sharma");
        doctor.setQualification("MD");
        doctor.setExperience(6);
        doctor.setVerificationStatus(VerificationStatus.VERIFIED);
        doctor.setVideoConsultationFee(new BigDecimal("500.00"));
        doctor.setRegistrationNumber("REG-" + suffix.substring(0, 8));
        doctor.setMedicalCouncil("State Medical Council");
        doctor.setRegistrationYear(2018);
        entityManager.persist(doctor);

        UUID idProofId = UUID.randomUUID();
        UUID qualificationId = UUID.randomUUID();
        String idKey = "verification/" + doctor.getId() + "/id-proof/" + idProofId;
        String qualKey = "verification/" + doctor.getId() + "/qualification/" + qualificationId;
        doctor.setIdProofDocumentPath(idKey);
        doctor.setQualificationDocumentPath(qualKey);

        entityManager.persist(new DoctorVerificationDocument(
                idProofId, doctor, VerificationDocumentKind.ID_PROOF, idKey,
                "image/png", 64L, "0".repeat(64), Instant.now()));
        entityManager.persist(new DoctorVerificationDocument(
                qualificationId, doctor, VerificationDocumentKind.QUALIFICATION, qualKey,
                "image/png", 64L, "1".repeat(64), Instant.now()));

        DoctorAvailability existingAvail = new DoctorAvailability();
        existingAvail.setDoctor(doctor);
        existingAvail.setDate(LocalDate.now().plusDays(6));
        existingAvail.setStartTime(LocalTime.of(9, 0));
        existingAvail.setEndTime(LocalTime.of(10, 0));
        existingAvail.setRevision(1L);
        existingAvail.setConsultationMode(ConsultationMode.VIDEO);
        entityManager.persist(existingAvail);

        Long appId = null;
        if (applicationStatus != null) {
            DoctorApplication app = new DoctorApplication();
            app.setUser(doctorUser);
            app.setSpecialization(specialization);
            app.setFirstName("Priya");
            app.setLastName("Sharma");
            app.setQualification("MD");
            app.setExperience(6);
            app.setStatus(applicationStatus);
            app.setCreatedAt(LocalDateTime.now());
            entityManager.persist(app);
            appId = app.getId();
        }
        return new WorkflowFixture(
                doctor.getId(), doctorUser.getId(), doctorUser.getEmail(),
                adminUser.getId(), adminUser.getEmail(), appId, existingAvail.getId());
    }

    private record WorkflowFixture(
            Long doctorId,
            Long doctorUserId,
            String doctorEmail,
            Long adminUserId,
            String adminEmail,
            Long applicationId,
            Long existingAvailabilityId) {}
}
