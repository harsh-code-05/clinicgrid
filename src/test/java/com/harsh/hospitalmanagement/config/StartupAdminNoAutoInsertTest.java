package com.harsh.hospitalmanagement.config;

import com.harsh.hospitalmanagement.HospitalManagementSystemApplication;
import com.harsh.hospitalmanagement.config.safety.SafetyTestProcessEnv;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class StartupAdminNoAutoInsertTest {

    @Test
    void legacyAdminEnvVarsAreIgnoredWithRedactedWarningAndZeroInserts(CapturedOutput output) {
        String dbName = "admin_no_insert_" + UUID.randomUUID().toString().replace("-", "");
        String secretEmail = "legacy.admin@clinicgrid.test";
        String secretPassword = "LegacySecretAdminPass987!";

        SafetyTestProcessEnv.runWith(
                Map.of("ADMIN_EMAIL", secretEmail, "ADMIN_PASSWORD", secretPassword),
                () -> {
                    try (var context = new SpringApplication(HospitalManagementSystemApplication.class)
                            .run("--server.address=127.0.0.1",
                                    "--server.port=0",
                                    "--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                                    "--spring.jpa.hibernate.ddl-auto=create-drop",
                                    "--hms.startup.specializations-check=off",
                                    "--hms.startup.admin-check=off",
                                    "--hms.startup.forbid-legacy-admin-env=false",
                                    "--hms.dev.auto-seed-specializations=false",
                                    "--hms.document-storage.enabled=false",
                                    "--hms.document-storage.multipart-staging-dir=")) {
                        UserRepository users = context.getBean(UserRepository.class);
                        assertThat(context.containsBean("adminInitializer")).isFalse();
                        assertThat(users.count()).isZero();
                        assertThat(users.existsByEmailIgnoreCase(secretEmail)).isFalse();
                        assertThat(users.existsByRole(Role.ADMIN)).isFalse();
                    }
                });

        String logs = output.getAll();
        assertThat(logs).contains("Legacy ADMIN_EMAIL/ADMIN_PASSWORD environment variables are present but ignored");
        assertThat(logs).doesNotContain(secretEmail);
        assertThat(logs).doesNotContain(secretPassword);
    }

    @Test
    void forbidLegacyAdminEnvAbortsStartupWithZeroDbWritesAndNoSecretLeak(CapturedOutput output) {
        String dbName = "admin_forbid_" + UUID.randomUUID().toString().replace("-", "");
        String secretEmail = "forbidden.legacy@clinicgrid.test";
        String secretPassword = "ForbiddenLegacyPassword987!";

        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var setup = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--spring.jpa.hibernate.ddl-auto=create",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                assertThat(setup.getBean(UserRepository.class).count()).isZero();
            }
        });

        SafetyTestProcessEnv.runWith(
                Map.of("ADMIN_EMAIL", secretEmail, "ADMIN_PASSWORD", secretPassword),
                () -> assertThatThrownBy(() -> new SpringApplication(HospitalManagementSystemApplication.class)
                        .run("--server.address=127.0.0.1",
                                "--server.port=0",
                                "--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                                "--spring.jpa.hibernate.ddl-auto=validate",
                                "--hms.startup.forbid-legacy-admin-env=true",
                                "--hms.document-storage.enabled=false",
                                "--hms.document-storage.multipart-staging-dir="))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("ADMIN_EMAIL/ADMIN_PASSWORD"));

        assertThat(output.getAll())
                .doesNotContain(secretEmail)
                .doesNotContain(secretPassword);

        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var verify = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--spring.jpa.hibernate.ddl-auto=validate",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                assertThat(verify.getBean(UserRepository.class).count()).isZero();
            }
        });
    }

    @Test
    void adminCheckRequireAtLeastOneNeverAutoInsertsMissingAdminEvenWithLegacyEnv(CapturedOutput output) {
        String dbName = "admin_req_one_" + UUID.randomUUID().toString().replace("-", "");
        String secretEmail = "missing.admin@clinicgrid.test";
        String secretPassword = "MissingAdminPassword987!";

        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var setup = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--spring.jpa.hibernate.ddl-auto=create",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                assertThat(setup.getBean(UserRepository.class).count()).isZero();
            }
        });

        SafetyTestProcessEnv.runWith(
                Map.of("ADMIN_EMAIL", secretEmail, "ADMIN_PASSWORD", secretPassword),
                () -> assertThatThrownBy(() -> new SpringApplication(HospitalManagementSystemApplication.class)
                        .run("--server.address=127.0.0.1",
                                "--server.port=0",
                                "--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                                "--spring.jpa.hibernate.ddl-auto=validate",
                                "--hms.startup.admin-check=require-at-least-one",
                                "--hms.startup.forbid-legacy-admin-env=false",
                                "--hms.document-storage.enabled=false",
                                "--hms.document-storage.multipart-staging-dir="))
                        .isInstanceOf(BeanCreationException.class)
                        .rootCause()
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("At least one ADMIN user is required"));

        assertThat(output.getAll())
                .doesNotContain(secretEmail)
                .doesNotContain(secretPassword);

        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var verify = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--spring.jpa.hibernate.ddl-auto=validate",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                UserRepository users = verify.getBean(UserRepository.class);
                assertThat(users.count()).isZero();

                User seeded = new User();
                seeded.setEmail("existing.admin@clinicgrid.test");
                seeded.setPassword(verify.getBean(PasswordEncoder.class).encode("ExistingAdminPass987!"));
                seeded.setRole(Role.ADMIN);
                users.saveAndFlush(seeded);
            }
            try (var booted = new SpringApplication(HospitalManagementSystemApplication.class)
                    .run("--server.address=127.0.0.1",
                            "--server.port=0",
                            "--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--spring.jpa.hibernate.ddl-auto=validate",
                            "--hms.startup.admin-check=require-at-least-one",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                assertThat(booted.getBean(UserRepository.class).count()).isEqualTo(1L);
            }
        });
    }
}
