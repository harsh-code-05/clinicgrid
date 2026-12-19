package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.config.safety.PostgresTestTarget;
import com.harsh.hospitalmanagement.config.safety.RequiresDisposablePostgres;
import com.harsh.hospitalmanagement.entity.AppointmentSlot;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.DoctorAvailability;
import com.harsh.hospitalmanagement.entity.DoctorVerificationDocument;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.SlotStatus;
import com.harsh.hospitalmanagement.enums.VerificationDocumentKind;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorVerificationHistoryRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.storage.DocumentKey;
import com.harsh.hospitalmanagement.storage.DocumentStorage;
import com.harsh.hospitalmanagement.storage.VerificationImageValidator;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

@RequiresDisposablePostgres
@DataJpaTest(properties = "spring.sql.init.mode=never", showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
        PostgresTestTarget.TestDataSourceConfiguration.class,
        DoctorApplicationService.class,
        UserService.class,
        AppointmentService.class, BillService.class,
        AppointmentSlotService.class,
        DoctorAvailabilityService.class,
        DoctorLocationService.class,
        DoctorVerificationService.class,
        DoctorManagementAccess.class,
        AuditLogService.class,
        LgdDistrictDirectory.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DoctorApplicationSecurityPostgresTest {

    @Autowired private DoctorApplicationService applicationService;
    @Autowired private UserService userService;
    @Autowired private AppointmentService appointmentService;
    @Autowired private DoctorVerificationService verificationService;
    @Autowired private DoctorApplicationRepository applicationRepository;
    @Autowired private DoctorVerificationHistoryRepository historyRepository;
    @Autowired private EntityManager entityManager;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    @MockitoBean
    private PasswordEncoder passwordEncoder;

    @MockitoBean
    private DocumentStorage documentStorage;

    private final List<CleanupIds> cleanup = new ArrayList<>();

    @DynamicPropertySource
    static void disposablePostgres(DynamicPropertyRegistry registry) {
        PostgresTestTarget.registerProperties(registry);
    }

    @AfterEach
    void removeFixtures() {
        for (CleanupIds ids : cleanup) {
            jdbc.update("DELETE FROM audit_logs WHERE entity_name = 'DoctorApplication' AND entity_id = ?", ids.applicationId());
            jdbc.update("DELETE FROM doctor_verification_document_events WHERE doctor_id = ?", ids.doctorId());
            jdbc.update("DELETE FROM doctor_verification_documents WHERE doctor_id = ?", ids.doctorId());
            jdbc.update("DELETE FROM doctor_verification_history WHERE doctor_id = ?", ids.doctorId());
            jdbc.update("DELETE FROM appointments WHERE doctor_id = ? OR patient_id = ?", ids.doctorId(), ids.patientId());
            jdbc.update("DELETE FROM appointment_slots WHERE doctor_id = ?", ids.doctorId());
            jdbc.update("DELETE FROM doctor_availability WHERE doctor_id = ?", ids.doctorId());
            jdbc.update("DELETE FROM doctor_applications WHERE id = ?", ids.applicationId());
            jdbc.update("DELETE FROM patients WHERE id = ?", ids.patientId());
            jdbc.update("DELETE FROM doctors WHERE id = ?", ids.doctorId());
            jdbc.update("DELETE FROM specializations WHERE id = ?", ids.specializationId());
            jdbc.update("DELETE FROM users WHERE id IN (?, ?, ?)",
                    ids.doctorUserId(), ids.patientUserId(), ids.adminUserId());
        }
        cleanup.clear();
    }

    @Test
    void rejectApplicationHoldingDoctorLockBlocksConcurrentV1AndV2BookingUnderReadCommitted() throws Exception {
        RaceFixture fixture = createRaceFixture(VerificationStatus.VERIFIED);
        CountDownLatch rejectLockedDoctor = new CountDownLatch(1);
        CountDownLatch v1Started = new CountDownLatch(1);
        CountDownLatch v2Started = new CountDownLatch(1);
        CountDownLatch allowRejectCommit = new CountDownLatch(1);
        var rejectBackendPid = new java.util.concurrent.atomic.AtomicInteger();
        var executor = Executors.newFixedThreadPool(3);

        try {
            var rejectTx = executor.submit(() -> readCommitted(() -> {
                DoctorApplication rejected = applicationService.rejectApplication(
                        fixture.applicationId(), "Revoked in PG race", fixture.admin().id());
                Integer pid = jdbc.queryForObject("SELECT pg_catalog.pg_backend_pid()", Integer.class);
                rejectBackendPid.set(pid != null ? pid : 0);
                rejectLockedDoctor.countDown();
                await(allowRejectCommit);
                return rejected.getStatus();
            }));
            await(rejectLockedDoctor);
            assertThat(rejectBackendPid.get()).isPositive();

            var bookV1Tx = executor.submit(() -> readCommitted(() -> {
                v1Started.countDown();
                return appointmentService.bookAppointment(
                        fixture.patientId(), fixture.doctorId(), fixture.slotId(),
                        fixture.slotDate(), "Concurrent V1 check", fixture.patient());
            }));
            var bookV2Tx = executor.submit(() -> readCommitted(() -> {
                v2Started.countDown();
                return appointmentService.bookVersionedOffer(
                        fixture.slotId(), fixture.slotDate(), fixture.offerVersion(), "Concurrent V2 check", fixture.patient());
            }));
            await(v1Started);
            await(v2Started);

            Integer blockedSessions = countBlockedSessions(rejectBackendPid.get(), 2);
            assertThat(blockedSessions).isGreaterThanOrEqualTo(2);
            assertThrows(TimeoutException.class, () -> bookV1Tx.get(150, TimeUnit.MILLISECONDS),
                    "V1 booking must block on Doctor lock before reading mutable doctor/user state");
            assertThrows(TimeoutException.class, () -> bookV2Tx.get(150, TimeUnit.MILLISECONDS),
                    "V2 booking must block on Doctor lock before reading mutable doctor/user state");

            allowRejectCommit.countDown();
            assertThat(rejectTx.get(10, TimeUnit.SECONDS)).isEqualTo(ApplicationStatus.REJECTED);
            assertThatThrownBy(() -> bookV1Tx.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(ForbiddenException.class)
                    .cause()
                    .hasMessage("Doctor is not verified for patient appointments");
            assertThatThrownBy(() -> bookV2Tx.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(ForbiddenException.class)
                    .cause()
                    .hasMessage("Doctor is not verified for patient appointments");

            Boolean slotRetired = jdbc.queryForObject(
                    "SELECT retired FROM appointment_slots WHERE id = ?", Boolean.class, fixture.slotId());
            assertThat(slotRetired).isTrue();
            Integer appointmentsCreated = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM appointments WHERE doctor_id = ?", Integer.class, fixture.doctorId());
            assertThat(appointmentsCreated).isZero();
        } finally {
            allowRejectCommit.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void rejectApplicationLockSerializesAgainstConcurrentVerificationToVerified() throws Exception {
        RaceFixture fixture = createRaceFixture(VerificationStatus.UNDER_REVIEW);
        String reviewVersion = readCommitted(() -> {
            Doctor doc = entityManager.find(Doctor.class, fixture.doctorId());
            return DoctorVerificationService.computeReviewVersion(
                    doc, historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId()));
        });

        CountDownLatch rejectLockedDoctor = new CountDownLatch(1);
        CountDownLatch verifyStarted = new CountDownLatch(1);
        CountDownLatch allowRejectCommit = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);

        try {
            var rejectTx = executor.submit(() -> readCommitted(() -> {
                DoctorApplication rejected = applicationService.rejectApplication(
                        fixture.applicationId(), "Discrepancy found", fixture.admin().id());
                rejectLockedDoctor.countDown();
                await(allowRejectCommit);
                return rejected.getStatus();
            }));
            await(rejectLockedDoctor);

            Authentication adminAuth = new UsernamePasswordAuthenticationToken(
                    new LocalAccount.PasswordPrincipal(fixture.admin(), "", Role.ADMIN),
                    null,
                    new LocalAccount.PasswordPrincipal(fixture.admin(), "", Role.ADMIN).getAuthorities());
            var verifyTx = executor.submit(() -> readCommitted(() -> {
                verifyStarted.countDown();
                return verificationService.transition(
                        fixture.doctorId(), VerificationStatus.VERIFIED, null, reviewVersion, adminAuth);
            }));
            await(verifyStarted);
            assertThrows(TimeoutException.class, () -> verifyTx.get(250, TimeUnit.MILLISECONDS),
                    "Verification transition must block on Doctor lock held by rejectApplication");

            allowRejectCommit.countDown();
            assertThat(rejectTx.get(10, TimeUnit.SECONDS)).isEqualTo(ApplicationStatus.REJECTED);
            assertThatThrownBy(() -> verifyTx.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(ConflictException.class);

            Doctor persisted = readCommitted(() -> entityManager.find(Doctor.class, fixture.doctorId()));
            assertThat(persisted.getVerificationStatus()).isEqualTo(VerificationStatus.REJECTED);
        } finally {
            allowRejectCommit.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void approveApplicationLocksExistingDoctorProfileAndPreventsConcurrentApprove() throws Exception {
        RaceFixture fixture = createRaceFixture(VerificationStatus.UNVERIFIED);
        CountDownLatch firstApproveLocked = new CountDownLatch(1);
        CountDownLatch secondApproveStarted = new CountDownLatch(1);
        CountDownLatch allowFirstCommit = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);

        try {
            var winner = executor.submit(() -> readCommitted(() -> {
                DoctorApplication approved = applicationService.approveApplication(
                        fixture.applicationId(), fixture.admin().id());
                firstApproveLocked.countDown();
                await(allowFirstCommit);
                return approved.getStatus();
            }));
            await(firstApproveLocked);

            var contender = executor.submit(() -> readCommitted(() -> {
                secondApproveStarted.countDown();
                return applicationService.approveApplication(fixture.applicationId(), fixture.admin().id());
            }));
            await(secondApproveStarted);
            assertThrows(TimeoutException.class, () -> contender.get(250, TimeUnit.MILLISECONDS),
                    "Second approveApplication must serialize on locks before reading state");

            allowFirstCommit.countDown();
            assertThat(winner.get(10, TimeUnit.SECONDS)).isEqualTo(ApplicationStatus.APPROVED);
            assertThatThrownBy(() -> contender.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(BadRequestException.class);

            assertThat(applicationRepository.isEligibleForDoctorOperations(fixture.doctorUserId())).isTrue();
        } finally {
            allowFirstCommit.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void concurrentApproveAndPasswordRevocationSerializeWithoutLostColumnUpdates() throws Exception {
        RaceFixture fixture = createRaceFixture(VerificationStatus.UNVERIFIED);
        String googleId = "google-pg-race-" + UUID.randomUUID();
        readCommitted(() -> {
            jdbc.update("UPDATE users SET role = 'PATIENT', password = 'bcrypt-hash-value', google_id = ? WHERE id = ?",
                    googleId, fixture.doctorUserId());
            return null;
        });

        CountDownLatch revokeLockedUser = new CountDownLatch(1);
        CountDownLatch allowRevokeCommit = new CountDownLatch(1);
        CountDownLatch approveStarted = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);

        try {
            var revokeTx = executor.submit(() -> readCommitted(() -> {
                userService.revokePasswordForGoogleLinkedUser(fixture.doctorUserId());
                revokeLockedUser.countDown();
                await(allowRevokeCommit);
                return null;
            }));
            await(revokeLockedUser);

            var approveTx = executor.submit(() -> readCommitted(() -> {
                approveStarted.countDown();
                return applicationService.approveApplication(fixture.applicationId(), fixture.admin().id());
            }));
            await(approveStarted);
            assertThrows(TimeoutException.class, () -> approveTx.get(250, TimeUnit.MILLISECONDS),
                    "approveApplication must wait for the User FOR UPDATE lock before saving");

            allowRevokeCommit.countDown();
            revokeTx.get(10, TimeUnit.SECONDS);
            assertThat(approveTx.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(ApplicationStatus.APPROVED);

            User persisted = readCommitted(() -> entityManager.find(User.class, fixture.doctorUserId()));
            assertThat(persisted.getRole()).isEqualTo(Role.DOCTOR);
            assertThat(persisted.getPassword()).isNull();
            assertThat(persisted.getGoogleId()).isEqualTo(googleId);
        } finally {
            allowRevokeCommit.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void verificationApproveLockSerializesAgainstConcurrentApplicationApproveAndRejectWithoutDeadlock() throws Exception {
        RaceFixture fixture = createVerifiedDocRaceFixture();
        String reviewVersion = readCommitted(() -> {
            Doctor doc = entityManager.find(Doctor.class, fixture.doctorId());
            return DoctorVerificationService.computeReviewVersion(
                    doc, historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId()));
        });
        Authentication adminAuth = new UsernamePasswordAuthenticationToken(
                new LocalAccount.PasswordPrincipal(fixture.admin(), "", Role.ADMIN),
                null,
                new LocalAccount.PasswordPrincipal(fixture.admin(), "", Role.ADMIN).getAuthorities());

        CountDownLatch verifyLocked = new CountDownLatch(1);
        CountDownLatch approveStarted = new CountDownLatch(1);
        CountDownLatch rejectStarted = new CountDownLatch(1);
        CountDownLatch allowVerifyCommit = new CountDownLatch(1);
        var verifyBackendPid = new java.util.concurrent.atomic.AtomicInteger();
        var executor = Executors.newFixedThreadPool(3);

        try {
            var verifyTx = executor.submit(() -> readCommitted(() -> {
                VerificationStatus result = verificationService.transition(
                        fixture.doctorId(), VerificationStatus.VERIFIED, null, reviewVersion, adminAuth);
                Integer pid = jdbc.queryForObject("SELECT pg_catalog.pg_backend_pid()", Integer.class);
                verifyBackendPid.set(pid != null ? pid : 0);
                verifyLocked.countDown();
                await(allowVerifyCommit);
                return result;
            }));
            await(verifyLocked);
            assertThat(verifyBackendPid.get()).isPositive();

            var appApproveTx = executor.submit(() -> readCommitted(() -> {
                approveStarted.countDown();
                return applicationService.approveApplication(fixture.applicationId(), fixture.admin().id());
            }));
            var appRejectTx = executor.submit(() -> readCommitted(() -> {
                rejectStarted.countDown();
                return applicationService.rejectApplication(
                        fixture.applicationId(), "Concurrent rejection race", fixture.admin().id());
            }));
            await(approveStarted);
            await(rejectStarted);

            Integer blockedSessions = countBlockedSessions(verifyBackendPid.get(), 2);
            assertThat(blockedSessions).isGreaterThanOrEqualTo(2);
            assertThrows(TimeoutException.class, () -> appApproveTx.get(150, TimeUnit.MILLISECONDS),
                    "Concurrent approveApplication must wait on doctor_applications lock held by verification approve");
            assertThrows(TimeoutException.class, () -> appRejectTx.get(150, TimeUnit.MILLISECONDS),
                    "Concurrent rejectApplication must wait on doctor_applications lock held by verification approve");

            allowVerifyCommit.countDown();
            assertThat(verifyTx.get(10, TimeUnit.SECONDS)).isEqualTo(VerificationStatus.VERIFIED);

            assertThatThrownBy(() -> appApproveTx.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(BadRequestException.class);
            assertThatThrownBy(() -> appRejectTx.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(BadRequestException.class);

            readCommitted(() -> {
                Doctor persistedDoc = entityManager.find(Doctor.class, fixture.doctorId());
                DoctorApplication persistedApp = entityManager.find(DoctorApplication.class, fixture.applicationId());
                assertThat(persistedDoc.getVerificationStatus()).isEqualTo(VerificationStatus.VERIFIED);
                assertThat(persistedApp.getStatus()).isEqualTo(ApplicationStatus.APPROVED);
                assertThat(persistedApp.getReviewedAt()).isNotNull();
                assertThat(persistedApp.getReviewedBy().getId()).isEqualTo(fixture.admin().id());
                return null;
            });
        } finally {
            allowVerifyCommit.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void approveApplicationLockSerializesAgainstConcurrentVerificationToVerifiedWithoutDeadlock() throws Exception {
        RaceFixture fixture = createVerifiedDocRaceFixture();
        String reviewVersion = readCommitted(() -> {
            Doctor doc = entityManager.find(Doctor.class, fixture.doctorId());
            return DoctorVerificationService.computeReviewVersion(
                    doc, historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId()));
        });
        Authentication adminAuth = new UsernamePasswordAuthenticationToken(
                new LocalAccount.PasswordPrincipal(fixture.admin(), "", Role.ADMIN),
                null,
                new LocalAccount.PasswordPrincipal(fixture.admin(), "", Role.ADMIN).getAuthorities());

        CountDownLatch appApproveLocked = new CountDownLatch(1);
        CountDownLatch verifyStarted = new CountDownLatch(1);
        CountDownLatch allowAppApproveCommit = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);

        try {
            var appApproveTx = executor.submit(() -> readCommitted(() -> {
                DoctorApplication approved = applicationService.approveApplication(
                        fixture.applicationId(), fixture.admin().id());
                appApproveLocked.countDown();
                await(allowAppApproveCommit);
                return approved.getStatus();
            }));
            await(appApproveLocked);

            var verifyTx = executor.submit(() -> readCommitted(() -> {
                verifyStarted.countDown();
                return verificationService.transition(
                        fixture.doctorId(), VerificationStatus.VERIFIED, null, reviewVersion, adminAuth);
            }));
            await(verifyStarted);
            assertThrows(TimeoutException.class, () -> verifyTx.get(250, TimeUnit.MILLISECONDS),
                    "Verification approve must serialize on doctor_applications lock held by approveApplication");

            allowAppApproveCommit.countDown();
            assertThat(appApproveTx.get(10, TimeUnit.SECONDS)).isEqualTo(ApplicationStatus.APPROVED);
            assertThat(verifyTx.get(10, TimeUnit.SECONDS)).isEqualTo(VerificationStatus.VERIFIED);

            readCommitted(() -> {
                Doctor persistedDoc = entityManager.find(Doctor.class, fixture.doctorId());
                DoctorApplication persistedApp = entityManager.find(DoctorApplication.class, fixture.applicationId());
                assertThat(persistedDoc.getVerificationStatus()).isEqualTo(VerificationStatus.VERIFIED);
                assertThat(persistedApp.getStatus()).isEqualTo(ApplicationStatus.APPROVED);
                return null;
            });
        } finally {
            allowAppApproveCommit.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void verificationApprovalFailureRollsBackBothDoctorAndApplicationOnPostgres() throws Exception {
        RaceFixture fixture = createVerifiedDocRaceFixture();
        Doctor docSnapshot = readCommitted(() -> entityManager.find(Doctor.class, fixture.doctorId()));
        DocumentKey qualKey = DocumentKey.parse(docSnapshot.getQualificationDocumentPath());
        when(documentStorage.exists(qualKey)).thenReturn(false);

        String reviewVersion = readCommitted(() -> DoctorVerificationService.computeReviewVersion(
                docSnapshot, historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId())));
        Authentication adminAuth = new UsernamePasswordAuthenticationToken(
                new LocalAccount.PasswordPrincipal(fixture.admin(), "", Role.ADMIN),
                null,
                new LocalAccount.PasswordPrincipal(fixture.admin(), "", Role.ADMIN).getAuthorities());

        assertThatThrownBy(() -> verificationService.transition(
                fixture.doctorId(), VerificationStatus.VERIFIED, null, reviewVersion, adminAuth))
                .isInstanceOf(ConflictException.class)
                .hasMessage("Verification document file is missing from storage");

        readCommitted(() -> {
            Doctor persistedDoc = entityManager.find(Doctor.class, fixture.doctorId());
            DoctorApplication persistedApp = entityManager.find(DoctorApplication.class, fixture.applicationId());
            assertThat(persistedDoc.getVerificationStatus()).isEqualTo(VerificationStatus.UNDER_REVIEW);
            assertThat(persistedApp.getStatus()).isEqualTo(ApplicationStatus.PENDING);
            assertThat(persistedApp.getReviewedAt()).isNull();
            assertThat(persistedApp.getReviewedBy()).isNull();
            assertThat(historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId())).isEmpty();
            return null;
        });
    }

    @Test
    void administratorRoleRevokedBeforeApprovalLockRejectsDecision() throws Exception {
        RaceFixture fixture = createVerifiedDocRaceFixture();
        String version = verificationReviewVersion(fixture);
        DocumentKey qualification = readCommitted(() -> DocumentKey.parse(
                entityManager.find(Doctor.class, fixture.doctorId()).getQualificationDocumentPath()));
        var readingEvidence = new CountDownLatch(1);
        var continueApproval = new CountDownLatch(1);
        var approvalPid = new AtomicInteger();
        when(documentStorage.exists(qualification)).thenAnswer(invocation -> {
            approvalPid.set(backendPid());
            readingEvidence.countDown();
            await(continueApproval);
            return true;
        });

        var executor = Executors.newSingleThreadExecutor();
        try {
            var approval = executor.submit(() -> approveVerification(fixture, version));
            await(readingEvidence);
            int revocationPid = readCommitted(() -> {
                revokeRole(fixture.admin().id());
                return backendPid();
            });
            assertThat(revocationPid).isNotEqualTo(approvalPid.get());
            continueApproval.countDown();

            var failure = assertThrows(ExecutionException.class, () -> approval.get(10, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOf(ForbiddenException.class)
                    .hasMessage("Doctor or admin access is required");
            assertVerificationDidNotApprove(fixture);
        } finally {
            continueApproval.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void administratorRoleRevocationWaitsForApprovalCommit() throws Exception {
        RaceFixture fixture = createVerifiedDocRaceFixture();
        String version = verificationReviewVersion(fixture);
        var approvalLocked = new CountDownLatch(1);
        var allowApprovalCommit = new CountDownLatch(1);
        var revocationStarted = new CountDownLatch(1);
        var approvalPid = new AtomicInteger();
        var revocationPid = new AtomicInteger();
        var executor = Executors.newFixedThreadPool(2);
        try {
            var approval = executor.submit(() -> readCommitted(() -> {
                VerificationStatus status = approveVerification(fixture, version);
                approvalPid.set(backendPid());
                approvalLocked.countDown();
                await(allowApprovalCommit);
                return status;
            }));
            await(approvalLocked);
            var revocation = executor.submit(() -> readCommitted(() -> {
                revocationPid.set(backendPid());
                revocationStarted.countDown();
                revokeRole(fixture.admin().id());
                return null;
            }));
            await(revocationStarted);
            assertThat(revocationPid.get()).isNotEqualTo(approvalPid.get());
            assertThat(countBlockedSessions(approvalPid.get(), 1)).isGreaterThanOrEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT role FROM users WHERE id = ?",
                    String.class, fixture.admin().id())).isEqualTo(Role.ADMIN.name());
            allowApprovalCommit.countDown();

            assertThat(approval.get(10, TimeUnit.SECONDS)).isEqualTo(VerificationStatus.VERIFIED);
            revocation.get(10, TimeUnit.SECONDS);
            readCommitted(() -> {
                assertThat(entityManager.find(User.class, fixture.admin().id()).getRole()).isEqualTo(Role.PATIENT);
                assertVerifiedWithSingleDecision(fixture);
                return null;
            });
        } finally {
            allowApprovalCommit.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void concurrentVerificationApprovalsProduceOneDecision() throws Exception {
        RaceFixture fixture = createVerifiedDocRaceFixture();
        String version = verificationReviewVersion(fixture);
        var firstApproved = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);
        var firstPid = new AtomicInteger();
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> readCommitted(() -> {
                VerificationStatus status = approveVerification(fixture, version);
                firstPid.set(backendPid());
                firstApproved.countDown();
                await(allowCommit);
                return status;
            }));
            await(firstApproved);
            var second = executor.submit(() -> approveVerification(fixture, version));
            assertThat(countBlockedSessions(firstPid.get(), 1)).isGreaterThanOrEqualTo(1);
            allowCommit.countDown();

            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(VerificationStatus.VERIFIED);
            var failure = assertThrows(ExecutionException.class, () -> second.get(10, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOf(ConflictException.class)
                    .hasMessageContaining("Verification state has changed");
            readCommitted(() -> {
                assertVerifiedWithSingleDecision(fixture);
                return null;
            });
        } finally {
            allowCommit.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void concurrentDoctorRoleRevocationPreventsVerificationApproval() throws Exception {
        RaceFixture fixture = createVerifiedDocRaceFixture();
        String version = verificationReviewVersion(fixture);
        var doctorRoleLocked = new CountDownLatch(1);
        var allowRevocationCommit = new CountDownLatch(1);
        var revocationPid = new AtomicInteger();
        var executor = Executors.newFixedThreadPool(2);
        try {
            var revocation = executor.submit(() -> readCommitted(() -> {
                revokeRole(fixture.doctorUserId());
                revocationPid.set(backendPid());
                doctorRoleLocked.countDown();
                await(allowRevocationCommit);
                return null;
            }));
            await(doctorRoleLocked);
            var approval = executor.submit(() -> approveVerification(fixture, version));
            assertThat(countBlockedSessions(revocationPid.get(), 1)).isGreaterThanOrEqualTo(1);
            allowRevocationCommit.countDown();

            revocation.get(10, TimeUnit.SECONDS);
            var failure = assertThrows(ExecutionException.class, () -> approval.get(10, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOf(ForbiddenException.class)
                    .hasMessage("Doctor role is required before verification approval");
            assertVerificationDidNotApprove(fixture);
        } finally {
            allowRevocationCommit.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private int backendPid() {
        return jdbc.queryForObject("SELECT pg_catalog.pg_backend_pid()", Integer.class);
    }

    private void revokeRole(long userId) {
        assertThat(jdbc.update("UPDATE users SET role = ? WHERE id = ?", Role.PATIENT.name(), userId))
                .isEqualTo(1);
    }

    private VerificationStatus approveVerification(RaceFixture fixture, String version) {
        var admin = new LocalAccount.PasswordPrincipal(fixture.admin(), "", Role.ADMIN);
        Authentication authentication = new UsernamePasswordAuthenticationToken(admin, null, admin.getAuthorities());
        return verificationService.transition(
                fixture.doctorId(), VerificationStatus.VERIFIED, null, version, authentication);
    }

    private String verificationReviewVersion(RaceFixture fixture) {
        return readCommitted(() -> DoctorVerificationService.computeReviewVersion(
                entityManager.find(Doctor.class, fixture.doctorId()),
                historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId())));
    }

    private void assertVerifiedWithSingleDecision(RaceFixture fixture) {
        assertThat(entityManager.find(Doctor.class, fixture.doctorId()).getVerificationStatus())
                .isEqualTo(VerificationStatus.VERIFIED);
        DoctorApplication application = entityManager.find(DoctorApplication.class, fixture.applicationId());
        assertThat(application.getStatus()).isEqualTo(ApplicationStatus.APPROVED);
        assertThat(application.getReviewedAt()).isNotNull();
        assertThat(application.getReviewedBy().getId()).isEqualTo(fixture.admin().id());
        assertThat(historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId())).hasSize(1);
    }

    private void assertVerificationDidNotApprove(RaceFixture fixture) {
        readCommitted(() -> {
            assertThat(entityManager.find(Doctor.class, fixture.doctorId()).getVerificationStatus())
                    .isEqualTo(VerificationStatus.UNDER_REVIEW);
            DoctorApplication application = entityManager.find(DoctorApplication.class, fixture.applicationId());
            assertThat(application.getStatus()).isEqualTo(ApplicationStatus.PENDING);
            assertThat(application.getReviewedAt()).isNull();
            assertThat(application.getReviewedBy()).isNull();
            assertThat(historyRepository.findByDoctor_IdOrderByOccurredAtDescIdDesc(fixture.doctorId())).isEmpty();
            return null;
        });
    }

    private RaceFixture createVerifiedDocRaceFixture() throws IOException {
        RaceFixture fixture = createRaceFixture(VerificationStatus.UNDER_REVIEW);
        var validator = new VerificationImageValidator();
        byte[] pngBytes = createPngBytes();
        var validated = validator.validate("image/png", new ByteArrayInputStream(pngBytes));

        readCommitted(() -> {
            Doctor doc = entityManager.find(Doctor.class, fixture.doctorId());
            DocumentKey idKey = new DocumentKey(doc.getId(), DoctorVerificationService.DocumentKind.ID_PROOF, UUID.randomUUID());
            DocumentKey qualKey = new DocumentKey(doc.getId(), DoctorVerificationService.DocumentKind.QUALIFICATION, UUID.randomUUID());
            doc.setIdProofDocumentPath(idKey.toString());
            doc.setQualificationDocumentPath(qualKey.toString());
            entityManager.persist(new DoctorVerificationDocument(
                    idKey.version(), doc, VerificationDocumentKind.ID_PROOF, idKey.toString(),
                    validated.contentType(), validated.size(), validated.sha256Hex(), Instant.now()));
            entityManager.persist(new DoctorVerificationDocument(
                    qualKey.version(), doc, VerificationDocumentKind.QUALIFICATION, qualKey.toString(),
                    validated.contentType(), validated.size(), validated.sha256Hex(), Instant.now()));
            return null;
        });

        Doctor docSnapshot = readCommitted(() -> entityManager.find(Doctor.class, fixture.doctorId()));
        DocumentKey idKey = DocumentKey.parse(docSnapshot.getIdProofDocumentPath());
        DocumentKey qualKey = DocumentKey.parse(docSnapshot.getQualificationDocumentPath());
        when(documentStorage.exists(idKey)).thenReturn(true);
        when(documentStorage.exists(qualKey)).thenReturn(true);
        when(documentStorage.read(idKey)).thenAnswer(ignored ->
                new DocumentStorage.ReadDocument("image/png", "id.png", validated.copyBytes()));
        when(documentStorage.read(qualKey)).thenAnswer(ignored ->
                new DocumentStorage.ReadDocument("image/png", "qual.png", validated.copyBytes()));
        return fixture;
    }

    private static byte[] createPngBytes() throws IOException {
        var image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        image.setRGB(1, 1, Color.BLUE.getRGB());
        var bytes = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(bytes)) {
            ImageIO.write(image, "png", stream);
        }
        return bytes.toByteArray();
    }

    private RaceFixture createRaceFixture(VerificationStatus initialVerification) {
        return readCommitted(() -> {
            String suffix = UUID.randomUUID().toString();
            User docUser = createUser("pg-doc-" + suffix + "@test.invalid", Role.DOCTOR);
            User patUser = createUser("pg-pat-" + suffix + "@test.invalid", Role.PATIENT);
            User adminUser = createUser("pg-admin-" + suffix + "@test.invalid", Role.ADMIN);

            Specialization spec = new Specialization();
            spec.setName("PG Security Spec " + suffix);
            entityManager.persist(spec);

            Doctor doctor = new Doctor();
            doctor.setUser(docUser);
            doctor.setSpecialization(spec);
            doctor.setFirstName("PG");
            doctor.setLastName("Doctor");
            doctor.setQualification("MD");
            doctor.setExperience(7);
            doctor.setVerificationStatus(initialVerification);
            doctor.setVideoConsultationFee(new BigDecimal("500.00"));
            doctor.setRegistrationNumber("REG-" + suffix.substring(0, 8));
            doctor.setMedicalCouncil("National Council");
            doctor.setRegistrationYear(2017);
            entityManager.persist(doctor);

            doctor.setIdProofDocumentPath("verification/" + doctor.getId() + "/id-proof/" + UUID.randomUUID());
            doctor.setQualificationDocumentPath("verification/" + doctor.getId() + "/qualification/" + UUID.randomUUID());

            Patient patient = new Patient();
            patient.setUser(patUser);
            patient.setFirstName("PG");
            patient.setLastName("Patient");
            entityManager.persist(patient);

            DoctorApplication app = new DoctorApplication();
            app.setUser(docUser);
            app.setSpecialization(spec);
            app.setFirstName("PG");
            app.setLastName("Doctor");
            app.setQualification("MD");
            app.setExperience(7);
            app.setStatus(ApplicationStatus.PENDING);
            app.setCreatedAt(LocalDateTime.now());
            entityManager.persist(app);

            LocalDate slotDate = LocalDate.now().plusDays(10);
            DoctorAvailability avail = new DoctorAvailability();
            avail.setDoctor(doctor);
            avail.setDate(slotDate);
            avail.setStartTime(LocalTime.of(10, 0));
            avail.setEndTime(LocalTime.of(11, 0));
            avail.setRevision(1L);
            avail.setConsultationMode(ConsultationMode.VIDEO);
            entityManager.persist(avail);

            UUID offerVersion = UUID.randomUUID();
            AppointmentSlot slot = new AppointmentSlot();
            slot.setDoctor(doctor);
            slot.setAvailability(avail);
            slot.setAvailabilityRevision(1L);
            slot.setDate(slotDate);
            slot.setStartTime(LocalTime.of(10, 0));
            slot.setEndTime(LocalTime.of(10, 30));
            slot.setStatus(SlotStatus.AVAILABLE);
            slot.setRetired(false);
            slot.setConsultationMode(ConsultationMode.VIDEO);
            slot.setFee(new BigDecimal("500.00"));
            slot.setOfferVersion(offerVersion);
            entityManager.persist(slot);

            cleanup.add(new CleanupIds(
                    app.getId(), doctor.getId(), patient.getId(), spec.getId(),
                    docUser.getId(), patUser.getId(), adminUser.getId()));
            return new RaceFixture(
                    app.getId(), doctor.getId(), docUser.getId(), patient.getId(),
                    slot.getId(), slotDate, offerVersion,
                    new LocalAccount(patUser.getId(), patUser.getEmail()),
                    new LocalAccount(adminUser.getId(), adminUser.getEmail()));
        });
    }

    private User createUser(String email, Role role) {
        User u = new User();
        u.setEmail(email);
        u.setRole(role);
        entityManager.persist(u);
        return u;
    }

    private Integer countBlockedSessions(int blockingPid, int expectedCount) throws InterruptedException {
        long lockDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Integer blockedSessions = 0;
        while (System.nanoTime() < lockDeadline) {
            blockedSessions = jdbc.queryForObject("""
                    WITH RECURSIVE blocked(pid) AS (
                        SELECT a.pid
                        FROM pg_stat_activity a
                        WHERE a.datname = current_database()
                          AND a.pid <> pg_backend_pid()
                          AND a.state = 'active'
                          AND a.wait_event_type = 'Lock'
                          AND ? = ANY(pg_catalog.pg_blocking_pids(a.pid))
                        UNION
                        SELECT a.pid
                        FROM pg_stat_activity a
                        JOIN blocked b ON b.pid = ANY(pg_catalog.pg_blocking_pids(a.pid))
                        WHERE a.datname = current_database()
                          AND a.pid <> pg_backend_pid()
                          AND a.state = 'active'
                          AND a.wait_event_type = 'Lock'
                    )
                    SELECT COUNT(*) FROM blocked
                    """, Integer.class, blockingPid);
            if (blockedSessions != null && blockedSessions >= expectedCount) {
                break;
            }
            Thread.sleep(25);
        }
        return blockedSessions;
    }

    private <T> T readCommitted(Supplier<T> work) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template.execute(ignored -> work.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for concurrent transaction", ex);
        }
    }

    private record CleanupIds(
            Long applicationId, Long doctorId, Long patientId, Long specializationId,
            Long doctorUserId, Long patientUserId, Long adminUserId) {}

    private record RaceFixture(
            Long applicationId, Long doctorId, Long doctorUserId, Long patientId,
            Long slotId, LocalDate slotDate, UUID offerVersion,
            LocalAccount patient, LocalAccount admin) {}
}
