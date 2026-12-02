package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.config.safety.PostgresTestTarget;
import com.harsh.hospitalmanagement.config.safety.RequiresDisposablePostgres;
import com.harsh.hospitalmanagement.entity.AppointmentSlot;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.DoctorAvailability;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.SlotStatus;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorVerificationHistoryRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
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

import java.math.BigDecimal;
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
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

@RequiresDisposablePostgres
@DataJpaTest(properties = "spring.sql.init.mode=never", showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
        PostgresTestTarget.TestDataSourceConfiguration.class,
        DoctorApplicationService.class,
        UserService.class,
        AppointmentService.class,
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

    private final List<CleanupIds> cleanup = new ArrayList<>();

    @DynamicPropertySource
    static void disposablePostgres(DynamicPropertyRegistry registry) {
        PostgresTestTarget.registerProperties(registry);
    }

    @AfterEach
    void removeFixtures() {
        for (CleanupIds ids : cleanup) {
            jdbc.update("DELETE FROM audit_logs WHERE entity_name = 'DoctorApplication' AND entity_id = ?", ids.applicationId());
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
                        """, Integer.class, rejectBackendPid.get());
                if (blockedSessions != null && blockedSessions >= 2) {
                    break;
                }
                Thread.sleep(25);
            }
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
