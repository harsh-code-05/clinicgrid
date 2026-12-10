package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.config.safety.PostgresTestTarget;
import com.harsh.hospitalmanagement.config.safety.RequiresDisposablePostgres;
import com.harsh.hospitalmanagement.dto.AdminUserRequest;
import com.harsh.hospitalmanagement.dto.DoctorRegisterRequest;
import com.harsh.hospitalmanagement.dto.DoctorUpdateRequest;
import com.harsh.hospitalmanagement.dto.PatientRegisterRequest;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = "hms.identity.database-boundary=true", showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@RequiresDisposablePostgres
@EnabledIfEnvironmentVariable(named = "HMS_IDENTITY_REHEARSAL", matches = "true")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({PostgresTestTarget.TestDataSourceConfiguration.class, DatabaseIdentityWrites.class,
        UserService.class, PatientService.class, DoctorService.class, DoctorApplicationService.class,
        CustomUserDetailsService.class, AuditLogService.class, LgdDistrictDirectory.class,
        IdentityWriteBoundaryPostgresTest.PasswordConfiguration.class})
class IdentityWriteBoundaryPostgresTest {

    private static final String EXISTING_ADMIN = "existing-admin@example.invalid";
    private static final String PASSWORD = "fixture-password-2026";

    @Autowired private UserService users;
    @Autowired private PatientService patients;
    @Autowired private DoctorService doctors;
    @Autowired private DoctorApplicationService applications;
    @Autowired private DoctorApplicationRepository applicationRepository;
    @Autowired private DoctorRepository doctorRepository;
    @Autowired private CustomUserDetailsService login;
    @Autowired private DatabaseIdentityWrites identity;
    @Autowired private PasswordEncoder passwords;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcTemplate sql;
    @Autowired private Environment environment;

    @DynamicPropertySource
    static void disposablePostgres(DynamicPropertyRegistry registry) {
        PostgresTestTarget.registerProperties(registry);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class PasswordConfiguration {
        @Bean PasswordEncoder passwordEncoder() {
            return new BCryptPasswordEncoder(4);
        }
    }

    @Test
    void runtimeCanCreateAndEditPatientProfileAndAuthenticateWithPassword() {
        Patient patient = patients.registerPatient(new PatientRegisterRequest(email(), PASSWORD, "Before",
                "Fixture", LocalDate.of(1995, 1, 1), "OTHER", "5551234567"));
        patient.setFirstName("After");
        assertThat(patients.savePatient(patient).getFirstName()).isEqualTo("After");
        assertThat(users.getUserByEmail(patient.getUser().getEmail()).getRole()).isEqualTo(Role.PATIENT);
        assertThat(passwords.matches(PASSWORD, login.loadUserByUsername(patient.getUser().getEmail()).getPassword())).isTrue();
        assertThatDenied("UPDATE public.users SET role='ADMIN' WHERE id=" + patient.getUser().getId());
    }

    @Test
    void publicDoctorSignupKeepsUnverifiedStatusAndDoctorProfileUpdatesWork() {
        DoctorRegisterRequest request = doctorRequest();
        Doctor doctor = doctors.registerDoctor(request);
        assertThat(doctor.getUser().getRole()).isEqualTo(Role.DOCTOR);
        assertThat(doctor.getVerificationStatus()).isEqualTo(VerificationStatus.UNVERIFIED);
        DoctorApplication application = applicationRepository.findByUser_Id(doctor.getUser().getId()).orElseThrow();
        assertThat(application.getStatus()).isEqualTo(ApplicationStatus.PENDING);

        DoctorUpdateRequest update = new DoctorUpdateRequest();
        update.setFirstName("Updated");
        update.setLastName("Doctor");
        update.setQualification("MBBS");
        update.setExperience(4);
        update.setSpecializationId(request.getSpecializationId());
        assertThat(doctors.updateDoctor(doctor.getId(), update, EXISTING_ADMIN).getFirstName()).isEqualTo("Updated");
        assertThat(users.getUserByEmail(request.getEmail()).getRole()).isEqualTo(Role.DOCTOR);

        User administrator = users.getUserByEmail(EXISTING_ADMIN);
        applications.rejectApplication(application.getId(), "Fixture status review", administrator.getId());
        assertThat(users.getUserByEmail(request.getEmail()).getRole()).isEqualTo(Role.PATIENT);
        assertThat(doctorRepository.findById(doctor.getId()).orElseThrow().getVerificationStatus())
                .isEqualTo(VerificationStatus.REJECTED);
    }

    @Test
    void approvalPromotesOnlyTheApplicantAndRollsBackWithTheApplication() {
        DoctorRegisterRequest request = doctorRequest();
        DoctorApplication application = applications.registerDoctor(request);
        User administrator = users.getUserByEmail(EXISTING_ADMIN);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            DoctorApplication updated = applications.approveApplication(application.getId(), administrator.getId());
            assertThat(updated.getUser().getRole()).isEqualTo(Role.DOCTOR);
            assertThat(updated.getStatus()).isEqualTo(ApplicationStatus.APPROVED);
            status.setRollbackOnly();
        });
        assertThat(users.getUserByEmail(request.getEmail()).getRole()).isEqualTo(Role.PATIENT);
        assertThat(applicationRepository.findById(application.getId()).orElseThrow().getStatus())
                .isEqualTo(ApplicationStatus.PENDING);
        assertThat(doctorRepository.existsByUser_Id(application.getUser().getId())).isFalse();

        assertThat(applications.approveApplication(application.getId(), administrator.getId()).getUser().getRole())
                .isEqualTo(Role.DOCTOR);
        assertThat(users.getUserByEmail(EXISTING_ADMIN).getRole()).isEqualTo(Role.ADMIN);
    }

    @Test
    void googleRegistrationLinkingAndPasswordRevocationUseAuthorizedWorkflows() {
        String email = email();
        String subject = UUID.randomUUID().toString();
        User google = users.findOrCreateGoogleUser(email, subject);
        assertThat(google.getRole()).isEqualTo(Role.PATIENT);
        assertThat(users.findOrCreateGoogleUser(email, subject).getId()).isEqualTo(google.getId());
        assertThat(patients.getPatientByUserId(google.getId()).getFirstName()).isEqualTo("Google");

        String dualEmail = email();
        long adminId = identity.provisionAdmin(dualEmail, passwords.encode(PASSWORD), "fail");
        assertThat(login.loadUserByUsername(dualEmail).getAuthorities()).extracting("authority").contains("ROLE_ADMIN");
        String linkedSubject = UUID.randomUUID().toString();
        assertThat(users.linkGoogleAccountAfterPasswordVerification(adminId, dualEmail, linkedSubject).getGoogleId())
                .isEqualTo(linkedSubject);
        users.revokePasswordForGoogleLinkedUser(adminId);
        assertThatThrownBy(() -> login.loadUserByUsername(dualEmail)).isInstanceOf(UsernameNotFoundException.class);
        assertThat(users.findOrCreateGoogleUser(dualEmail, linkedSubject).getRole()).isEqualTo(Role.ADMIN);
        assertThatDenied("UPDATE public.users SET google_id=NULL WHERE id=" + adminId);
    }

    @Test
    void staffCreationRequiresLiveAdminAndCannotCreateAdmin() {
        User administrator = users.getUserByEmail(EXISTING_ADMIN);
        User patient = users.getUserByEmail("fixture-patient@example.invalid");
        AdminUserRequest request = new AdminUserRequest();
        request.setEmail(email());
        request.setPassword(PASSWORD);
        request.setRole(Role.DOCTOR);
        assertThatThrownBy(() -> users.createStaffUser(request, new LocalAccount(patient.getId(), patient.getEmail())))
                .isInstanceOf(ForbiddenException.class);
        LocalAccount actor = new LocalAccount(administrator.getId(), administrator.getEmail());
        assertThat(users.createStaffUser(request, actor).getRole()).isEqualTo(Role.DOCTOR);
        request.setRole(Role.ADMIN);
        request.setEmail(email());
        assertThatThrownBy(() -> users.createStaffUser(request, actor)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void authorizationRejectsArgumentSubstitutionAndAnotherTransaction() {
        User patient = users.getUserByEmail("fixture-patient@example.invalid");
        User administrator = users.getUserByEmail(EXISTING_ADMIN);
        String subject = UUID.randomUUID().toString();
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        assertThatDenied(() -> transaction.executeWithoutResult(status -> {
            authorizeFixtureLink(patient, subject);
            sql.queryForList("SELECT clinicgrid_identity.link_google(?, ?, ?)",
                    administrator.getId(), administrator.getEmail(), subject);
        }));
        // The issuer committed the earlier authorization. A new transaction cannot consume it.
        assertThatDenied(() -> transaction.executeWithoutResult(status ->
                sql.queryForList("SELECT clinicgrid_identity.link_google(?, ?, ?)",
                        patient.getId(), patient.getEmail(), subject)));
    }

    private void authorizeFixtureLink(User patient, String subject) {
        var scope = sql.queryForMap("""
                SELECT pg_current_xact_id()::text AS xid, pg_backend_pid() AS pid,
                       sha256(convert_to(jsonb_build_array(null::bigint, ?::bigint, ?::text, ?::text)::text, 'UTF8')) AS hash
                """, patient.getId(), patient.getEmail(), subject);
        try (var workflow = DriverManager.getConnection(environment.getRequiredProperty("spring.datasource.url"),
                fixtureWorkflowProperties());
             var issue = workflow.prepareStatement("SELECT clinicgrid_identity.authorize(?::xid8, ?, 'link_google', ?)")) {
            issue.setString(1, scope.get("xid").toString());
            issue.setObject(2, scope.get("pid"));
            issue.setObject(3, scope.get("hash"));
            issue.executeQuery().close();
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not issue synthetic workflow authorization", failure);
        }
    }

    private java.util.Properties fixtureWorkflowProperties() {
        var properties = com.harsh.hospitalmanagement.config.safety.JdbcTls.verifiedProperties(environment);
        properties.setProperty("user", "hms_identity_workflow");
        properties.setProperty("password", environment.getRequiredProperty("HMS_IDENTITY_WORKFLOW_PASSWORD"));
        return properties;
    }

    @Test
    void runtimePoolUsesTls() {
        assertThat(sql.queryForObject("SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()", Boolean.class)).isTrue();
    }

    private DoctorRegisterRequest doctorRequest() {
        Long specialization = sql.queryForObject(
                "INSERT INTO public.specializations (name) VALUES (?) RETURNING id", Long.class, email());
        DoctorRegisterRequest request = new DoctorRegisterRequest();
        request.setEmail(email());
        request.setPassword(PASSWORD);
        request.setFirstName("Test");
        request.setLastName("Doctor");
        request.setQualification("MBBS");
        request.setExperience(3);
        request.setSpecializationId(specialization);
        request.setPracticeStateCode(9);
        request.setPracticeDistrictCode(157);
        return request;
    }

    private void assertThatDenied(String statement) {
        assertThatDenied(() -> sql.update(statement));
    }

    private void assertThatDenied(Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(DataAccessException.class,
                error -> assertThat(error.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                        postgres -> assertThat(postgres.getSQLState()).isEqualTo("42501")));
    }

    private static String email() {
        return UUID.randomUUID() + "@identity.example.invalid";
    }
}
