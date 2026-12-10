package com.harsh.hospitalmanagement.config;

import com.harsh.hospitalmanagement.HospitalManagementSystemApplication;
import com.harsh.hospitalmanagement.config.safety.SafetyTestProcessEnv;
import com.harsh.hospitalmanagement.config.safety.StartupSafetyPolicy;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.service.SpecializationCatalogService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class OneShotProvisioningRunnerTest {

    private static final String VALID_AUTH_TOKEN = "ProvToken_9876543210_ClinicGrid_ZXCVBNM";

    @Test
    void specializationsCliRequiresEnableAndConfirmationAndRunsIdempotentlyWithoutTouchingPlaceholders(
            CapturedOutput output) {
        String dbName = "cli_spec_" + UUID.randomUUID().toString().replace("-", "");
        Long placeholderId = seedEmptySchemaWithPlaceholder(dbName);

        assertThatThrownBy(() -> SafetyTestProcessEnv.runWith(
                Map.of(),
                () -> new SpringApplication(HospitalManagementSystemApplication.class)
                        .run("--server.port=0",
                                "--spring.datasource.url=" + h2Url(dbName),
                                "--spring.jpa.hibernate.ddl-auto=validate",
                                "--hms.provisioning.task=specializations",
                                "--hms.provisioning.specializations.enabled=true",
                                "--hms.provisioning.specializations.confirm=SEED_CANONICAL_SPECIALTIES",
                                "--hms.document-storage.enabled=false",
                                "--hms.document-storage.multipart-staging-dir=")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("web-application-type=none");

        assertThatThrownBy(() -> runCli(dbName, Map.of(),
                "--hms.provisioning.task=specializations",
                "--hms.provisioning.specializations.confirm=SEED_CANONICAL_SPECIALTIES"))
                .hasMessageContaining("hms.provisioning.specializations.enabled=true");

        assertThatThrownBy(() -> runCli(dbName, Map.of(),
                "--hms.provisioning.task=specializations",
                "--hms.provisioning.specializations.enabled=true",
                "--hms.provisioning.specializations.confirm=WRONG_CONFIRM"))
                .hasMessageContaining("SEED_CANONICAL_SPECIALTIES");

        runCli(dbName, Map.of(),
                "--hms.provisioning.task=specializations",
                "--hms.provisioning.specializations.enabled=true",
                "--hms.provisioning.specializations.confirm=SEED_CANONICAL_SPECIALTIES");
        runCli(dbName, Map.of(),
                "--hms.provisioning.task=specializations",
                "--hms.provisioning.specializations.enabled=true",
                "--hms.provisioning.specializations.confirm=SEED_CANONICAL_SPECIALTIES");

        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var verify = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=" + h2Url(dbName),
                            "--spring.jpa.hibernate.ddl-auto=validate",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                var specs = verify.getBean(SpecializationRepository.class);
                assertThat(specs.count()).isEqualTo(17L);
                assertThat(specs.findById(placeholderId)).isPresent();
                verify.getBean(SpecializationCatalogService.class).verifyCanonicalSpecialtiesPresent();
            }
        });

        assertThat(output.getAll())
                .contains("Explicit specialization provisioning completed: inserted=16, updated=0, unchanged=0")
                .contains("Explicit specialization provisioning completed: inserted=0, updated=0, unchanged=16");

        assertThatThrownBy(() -> runCli(dbName, Map.of(),
                "--hms.provisioning.task=cleanup-placeholder-specializations",
                "--hms.provisioning.specializations.confirm-remap=WRONG"))
                .hasMessageContaining("REMAP_PLACEHOLDER_SPECIALIZATIONS");

        runCli(dbName, Map.of(),
                "--hms.provisioning.task=cleanup-placeholder-specializations",
                "--hms.provisioning.specializations.confirm-remap=REMAP_PLACEHOLDER_SPECIALIZATIONS");

        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var verify = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=" + h2Url(dbName),
                            "--spring.jpa.hibernate.ddl-auto=validate",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                assertThat(verify.getBean(SpecializationRepository.class).findById(placeholderId)).isEmpty();
                assertThat(verify.getBean(SpecializationRepository.class).count()).isEqualTo(16L);
            }
        });
    }

    @Test
    void adminCliEnforcesSeparateAuthorizationSanitizationNonEscalationAndRedactedLogging(
            CapturedOutput output) {
        String dbName = "cli_admin_" + UUID.randomUUID().toString().replace("-", "");
        seedEmptySchemaWithPlaceholder(dbName);

        String rawEmail = "  Chief.OpsAdmin@ClinicGrid.Test  ";
        String normalizedEmail = "chief.opsadmin@clinicgrid.test";
        String rawPassword = "Valid_Ops_Admin_Password_987!";

        assertThatThrownBy(() -> runCli(dbName, validAdminEnv(rawEmail, rawPassword),
                "--hms.provisioning.task=admin"))
                .hasMessageContaining("hms.provisioning.admin.enabled=true");

        for (Map<String, String> invalidEnv : new Map[]{
                withoutKey(validAdminEnv(rawEmail, rawPassword), StartupSafetyPolicy.PROVISION_AUTH_TOKEN_ENV),
                withKey(validAdminEnv(rawEmail, rawPassword), StartupSafetyPolicy.PROVISION_AUTH_TOKEN_ENV, "short-token"),
                withKey(validAdminEnv(rawEmail, rawPassword), StartupSafetyPolicy.PROVISION_AUTH_TOKEN_ENV, "dummy-token-12345678901234567890123456"),
                withKey(validAdminEnv(rawEmail, rawPassword), StartupSafetyPolicy.PROVISION_AUTH_TOKEN_ENV, "a".repeat(36)),
                withKey(validAdminEnv(rawEmail, rawPassword), StartupSafetyPolicy.PROVISION_AUTH_TOKEN_ENV, "ProvToken 9876543210 ClinicGrid ZXCV"),
                withKey(validAdminEnv(rawEmail, rawPassword), StartupSafetyPolicy.PROVISION_CONFIRM_ENV, "CREATE_ADMIN:Chief.OpsAdmin@ClinicGrid.Test"),
                withKey(validAdminEnv(rawEmail, rawPassword), StartupSafetyPolicy.PROVISION_CONFIRM_ENV, "WRONG_CONFIRM"),
                withKey(validAdminEnv("invalid-email-no-at", rawPassword), StartupSafetyPolicy.PROVISION_CONFIRM_ENV, "CREATE_ADMIN:invalid-email-no-at"),
                withKey(validAdminEnv(rawEmail, "short7"), StartupSafetyPolicy.PROVISION_CONFIRM_ENV, "CREATE_ADMIN:" + normalizedEmail),
                withKey(validAdminEnv(rawEmail, "X".repeat(73)), StartupSafetyPolicy.PROVISION_CONFIRM_ENV, "CREATE_ADMIN:" + normalizedEmail)
        }) {
            assertThatThrownBy(() -> runCli(dbName, invalidEnv,
                    "--hms.provisioning.task=admin",
                    "--hms.provisioning.admin.enabled=true"))
                    .isInstanceOf(RuntimeException.class);
        }

        runCli(dbName, validAdminEnv(rawEmail, rawPassword),
                "--hms.provisioning.task=admin",
                "--hms.provisioning.admin.enabled=true");

        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var verify = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=" + h2Url(dbName),
                            "--spring.jpa.hibernate.ddl-auto=validate",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                UserRepository users = verify.getBean(UserRepository.class);
                PasswordEncoder encoder = verify.getBean(PasswordEncoder.class);
                User created = users.findByEmail(normalizedEmail).orElseThrow();
                assertThat(created.getRole()).isEqualTo(Role.ADMIN);
                assertThat(encoder.matches(rawPassword, created.getPassword())).isTrue();
            }
        });

        String differentPassword = "DifferentAdminPassword_555!";
        runCli(dbName, validAdminEnv(normalizedEmail, differentPassword),
                "--hms.provisioning.task=admin",
                "--hms.provisioning.admin.enabled=true",
                "--hms.provisioning.admin.if-exists=skip");

        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var verify = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=" + h2Url(dbName),
                            "--spring.jpa.hibernate.ddl-auto=validate",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                UserRepository users = verify.getBean(UserRepository.class);
                PasswordEncoder encoder = verify.getBean(PasswordEncoder.class);
                User existing = users.findByEmail(normalizedEmail).orElseThrow();
                assertThat(encoder.matches(rawPassword, existing.getPassword())).isTrue();
                assertThat(encoder.matches(differentPassword, existing.getPassword())).isFalse();
            }
        });

        assertThatThrownBy(() -> runCli(dbName, validAdminEnv(normalizedEmail, differentPassword),
                "--hms.provisioning.task=admin",
                "--hms.provisioning.admin.enabled=true",
                "--hms.provisioning.admin.if-exists=fail"))
                .hasMessageContaining("target ADMIN account already exists");

        String doctorEmail = "Doctor.MixedCase@ClinicGrid.Test";
        String doctorEmailLower = "doctor.mixedcase@clinicgrid.test";
        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var setup = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=" + h2Url(dbName),
                            "--spring.jpa.hibernate.ddl-auto=validate",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                User nonAdmin = new User();
                nonAdmin.setEmail(doctorEmail);
                nonAdmin.setPassword(setup.getBean(PasswordEncoder.class).encode("OriginalDocPass123!"));
                nonAdmin.setRole(Role.DOCTOR);
                setup.getBean(UserRepository.class).saveAndFlush(nonAdmin);
            }
        });

        assertThatThrownBy(() -> runCli(dbName, validAdminEnv(doctorEmailLower, "AttemptPromotePass123!"),
                "--hms.provisioning.task=admin",
                "--hms.provisioning.admin.enabled=true",
                "--hms.provisioning.admin.if-exists=skip"))
                .hasMessageContaining("existing non-ADMIN account");

        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var verify = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=" + h2Url(dbName),
                            "--spring.jpa.hibernate.ddl-auto=validate",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                User stillDoctor = verify.getBean(UserRepository.class)
                        .findByEmailIgnoreCase(doctorEmailLower).orElseThrow();
                assertThat(stillDoctor.getRole()).isEqualTo(Role.DOCTOR);
            }
        });

        String logs = output.getAll();
        assertThat(logs)
                .contains("Explicit admin provisioning completed: created=true")
                .contains("role=ADMIN")
                .doesNotContain(normalizedEmail)
                .doesNotContain("Chief.OpsAdmin")
                .doesNotContain(rawPassword)
                .doesNotContain(differentPassword)
                .doesNotContain(VALID_AUTH_TOKEN)
                .doesNotContain("$2a$")
                .doesNotContain("$2b$");
    }

    private static void runCli(String dbName, Map<String, String> env, String... extraArgs) {
        String[] baseArgs = {
                "--spring.main.web-application-type=none",
                "--spring.datasource.url=" + h2Url(dbName),
                "--spring.jpa.hibernate.ddl-auto=validate",
                "--hms.document-storage.enabled=false",
                "--hms.document-storage.multipart-staging-dir="
        };
        String[] allArgs = new String[baseArgs.length + extraArgs.length];
        System.arraycopy(baseArgs, 0, allArgs, 0, baseArgs.length);
        System.arraycopy(extraArgs, 0, allArgs, baseArgs.length, extraArgs.length);

        SafetyTestProcessEnv.runWith(env, () -> {
            try (var context = new SpringApplication(HospitalManagementSystemApplication.class).run(allArgs)) {
                assertThat(context.containsBean("oneShotProvisioningRunner")).isTrue();
                assertThat(context.containsBean("startupCatalogVerificationGate")).isFalse();
            }
        });
    }

    private static Long seedEmptySchemaWithPlaceholder(String dbName) {
        final Long[] holder = new Long[1];
        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var setup = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=" + h2Url(dbName),
                            "--spring.jpa.hibernate.ddl-auto=create",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                var specs = setup.getBean(SpecializationRepository.class);
                var users = setup.getBean(UserRepository.class);
                var docs = setup.getBean(DoctorRepository.class);
                var apps = setup.getBean(DoctorApplicationRepository.class);

                Specialization placeholder = new Specialization();
                placeholder.setName("Doc Catalog Spec " + UUID.randomUUID());
                placeholder.setDescription("Placeholder spec");
                placeholder = specs.saveAndFlush(placeholder);

                User docUser = new User();
                docUser.setEmail("ph.doc+" + UUID.randomUUID() + "@clinicgrid.test");
                docUser.setPassword("unused");
                docUser.setRole(Role.DOCTOR);
                docUser = users.saveAndFlush(docUser);

                Doctor doc = new Doctor();
                doc.setUser(docUser);
                doc.setSpecialization(placeholder);
                doc.setFirstName("Cli");
                doc.setLastName("Doctor");
                doc.setVerificationStatus(VerificationStatus.UNVERIFIED);
                docs.saveAndFlush(doc);

                DoctorApplication app = new DoctorApplication();
                app.setUser(docUser);
                app.setSpecialization(placeholder);
                app.setFirstName("Cli");
                app.setLastName("Doctor");
                app.setQualification("MBBS");
                app.setExperience(4);
                app.setStatus(ApplicationStatus.PENDING);
                apps.saveAndFlush(app);

                holder[0] = placeholder.getId();
            }
        });
        return holder[0];
    }

    private static Map<String, String> validAdminEnv(String email, String password) {
        Map<String, String> map = new HashMap<>();
        map.put(StartupSafetyPolicy.PROVISION_AUTH_TOKEN_ENV, VALID_AUTH_TOKEN);
        map.put(StartupSafetyPolicy.PROVISION_ADMIN_EMAIL_ENV, email);
        map.put(StartupSafetyPolicy.PROVISION_ADMIN_PASSWORD_ENV, password);
        map.put(StartupSafetyPolicy.PROVISION_CONFIRM_ENV,
                "CREATE_ADMIN:" + email.trim().toLowerCase());
        return map;
    }

    private static Map<String, String> withKey(Map<String, String> base, String key, String val) {
        Map<String, String> copy = new HashMap<>(base);
        copy.put(key, val);
        return copy;
    }

    private static Map<String, String> withoutKey(Map<String, String> base, String key) {
        Map<String, String> copy = new HashMap<>(base);
        copy.remove(key);
        return copy;
    }

    private static String h2Url(String dbName) {
        return "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL";
    }
}
