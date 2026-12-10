package com.harsh.hospitalmanagement.config.safety;

import com.harsh.hospitalmanagement.HospitalManagementSystemApplication;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseSafetyStartupTest {

    @org.junit.jupiter.api.extension.RegisterExtension
    static final DatabaseSafetyValidatorTest.CleanProcessEnvExtension ISOLATED_ENV_GUARD =
            new DatabaseSafetyValidatorTest.CleanProcessEnvExtension();

    private void runWithArgs(String... args) {
        DatabaseSafetyValidator.runWithEnvironmentForTest(
                java.util.Map.of(),
                () -> new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                        .web(WebApplicationType.NONE)
                        .run(args));
    }

    @Test
    @DisplayName("Startup fails immediately if spring.datasource.url targets hospital_management")
    void startupRejectsHospitalManagement() {
        assertThatThrownBy(() -> runWithArgs(
                "--spring.datasource.url=jdbc:postgresql://localhost:5433/hospital_management",
                "--spring.jpa.hibernate.ddl-auto=validate"
        ))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("hospital_management");
    }

    @Test
    @DisplayName("Startup fails immediately if spring.datasource.url is missing")
    void startupRejectsMissingUrl() {
        assertThatThrownBy(() -> runWithArgs(
                "--spring.datasource.url=",
                "--spring.jpa.hibernate.ddl-auto=validate"
        ))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("Database connection URL is missing");
    }

    @Test
    @DisplayName("Startup fails immediately if database name does not match hms_dev_*")
    void startupRejectsNonAllowlistedDatabase() {
        assertThatThrownBy(() -> runWithArgs(
                "--spring.datasource.url=jdbc:postgresql://localhost:5433/production_backup",
                "--spring.jpa.hibernate.ddl-auto=validate"
        ))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("safety constraints");
    }

    @Test
    @DisplayName("Startup fails immediately if port is not 5433")
    void startupRejectsWrongPort() {
        assertThatThrownBy(() -> runWithArgs(
                "--spring.datasource.url=jdbc:postgresql://localhost:5432/hms_dev_test",
                "--spring.jpa.hibernate.ddl-auto=validate"
        ))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("Database port");
    }

    @Test
    @DisplayName("Startup fails immediately if ddl-auto is update for PostgreSQL")
    void startupRejectsMutatingDdlAuto() {
        assertThatThrownBy(() -> runWithArgs(
                "--spring.datasource.url=jdbc:postgresql://localhost:5433/hms_dev_test",
                "--spring.jpa.hibernate.ddl-auto=update"
        ))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("CRITICAL SCHEMA SAFETY VIOLATION");
    }

    @Test
    @DisplayName("Startup fails immediately if spring.jpa.generate-ddl is true for PostgreSQL")
    void startupRejectsGenerateDdlTrue() {
        assertThatThrownBy(() -> runWithArgs(
                "--spring.datasource.url=jdbc:postgresql://localhost:5433/hms_dev_test",
                "--spring.jpa.hibernate.ddl-auto=none",
                "--spring.jpa.generate-ddl=true"
        ))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("spring.jpa.generate-ddl");
    }

    @Test
    @DisplayName("Startup fails immediately if H2 URL contains INIT escape hook")
    void startupRejectsH2InitEscape() {
        assertThatThrownBy(() -> runWithArgs(
                "--spring.datasource.url=jdbc:h2:mem:audit;INIT=CREATE SCHEMA audit_marker",
                "--spring.jpa.hibernate.ddl-auto=validate"
        ))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("INIT");
    }

    @Test
    @DisplayName("Startup fails immediately if Hikari property references hospital_management")
    void startupRejectsHikariPropertyForbiddenDb() {
        assertThatThrownBy(() -> runWithArgs(
                "--spring.datasource.url=jdbc:postgresql://localhost:5433/hms_dev_test",
                "--spring.datasource.hikari.data-source-properties.databaseName=hospital_management",
                "--spring.jpa.hibernate.ddl-auto=validate"
        ))
                .hasRootCauseInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("hospital_management");
    }

    @Test
    @DisplayName("Default startup strictly rejects isolated port 5434 when isolated mode is not active")
    void startupRejectsPort5434InDefaultMode() {
        assertThatThrownBy(() -> runWithArgs(
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5434/hms_dev_test_0123456789abcdef0123456789abcdef",
                "--spring.jpa.hibernate.ddl-auto=validate"
        ))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("5433");
    }

    @Test
    @DisplayName("Production startup rejects loopback isolated PostgreSQL URL")
    void productionStartupRejectsLoopbackIsolatedUrl() {
        assertThatThrownBy(() -> runWithArgs(
                "--spring.profiles.active=prod",
                "--hms.release-attestation.required=false",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:55434/hms_dev_test_0123456789abcdef0123456789abcdef",
                "--spring.datasource.username=hms_app_prod",
                "--DB_PASSWORD=synthetic-fixture",
                "--FRONTEND_URL=https://clinicgrid.tech/",
                "--spring.jpa.hibernate.ddl-auto=validate"
        ))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("CRITICAL PRODUCTION SAFETY VIOLATION");
    }

    @Test
    @DisplayName("Servlet startup rejects explicit provisioning task and flags before context creation")
    void servletStartupRejectsProvisioningFlags() {
        for (String arg : new String[]{
                "--hms.provisioning.task=specializations",
                "--hms.provisioning.task=admin",
                "--hms.provisioning.task=cleanup-placeholder-specializations",
                "--hms.provisioning.specializations.enabled=true",
                "--hms.provisioning.admin.enabled=true"
        }) {
            assertThatThrownBy(() -> DatabaseSafetyValidator.runWithEnvironmentForTest(
                    Map.of(),
                    () -> new SpringApplication(HospitalManagementSystemApplication.class)
                            .run("--server.port=0",
                                    "--spring.datasource.url=jdbc:h2:mem:safety_servlet_reject;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                                    "--hms.document-storage.enabled=false",
                                    "--hms.document-storage.multipart-staging-dir=",
                                    arg)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("Production or attested mode strictly forbids hms.dev.auto-seed-specializations=true")
    void prodAndAttestedModesForbidDevAutoSeed() {
        for (String profileOrMode : new String[]{
                "--spring.profiles.active=prod",
                "--hms.deployment.mode=deployment",
                "--hms.release-attestation.required=true"
        }) {
            assertThatThrownBy(() -> DatabaseSafetyValidator.runWithEnvironmentForTest(
                    Map.of(),
                    () -> new SpringApplication(HospitalManagementSystemApplication.class)
                            .run("--spring.main.web-application-type=none",
                                    profileOrMode,
                                    "--hms.dev.auto-seed-specializations=true",
                                    "--spring.datasource.url=jdbc:h2:mem:safety_devseed_reject;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                                    "--DB_PASSWORD=synthetic-fixture",
                                    "--FRONTEND_URL=https://clinicgrid.example.invalid/",
                                    "--hms.document-storage.enabled=false",
                                    "--hms.document-storage.multipart-staging-dir=")))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("Legacy ADMIN_EMAIL/ADMIN_PASSWORD env fails closed when forbid-legacy-admin-env=true")
    void forbidLegacyAdminEnvFailsClosed() {
        Map<String, String> legacyEnv = Map.of(
                "ADMIN_EMAIL", "legacy.admin@clinicgrid.example.invalid",
                "ADMIN_PASSWORD", "LegacySecretPass123!"
        );
        assertThatThrownBy(() -> DatabaseSafetyValidator.runWithEnvironmentForTest(
                legacyEnv,
                () -> new SpringApplication(HospitalManagementSystemApplication.class)
                        .run("--spring.main.web-application-type=none",
                                "--hms.startup.forbid-legacy-admin-env=true",
                                "--spring.datasource.url=jdbc:h2:mem:safety_legacy_reject;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                                "--hms.document-storage.enabled=false",
                                "--hms.document-storage.multipart-staging-dir=")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ADMIN_EMAIL/ADMIN_PASSWORD")
                .satisfies(ex -> assertThat(ex.getMessage())
                        .doesNotContain("legacy.admin@clinicgrid.example.invalid")
                        .doesNotContain("LegacySecretPass123!"));
    }

    @Test
    @DisplayName("Real SpringApplication CLI --spring.main.web-application-type=none honors Boot 4.1.1 EnvironmentPostProcessor")
    void cliWebApplicationTypeNoneHonorsEnvironmentPostProcessorBeforeBinding() {
        DatabaseSafetyValidator.runWithEnvironmentForTest(Map.of(), () -> {
            try (var ctx = new SpringApplication(HospitalManagementSystemApplication.class)
                    .run("--spring.main.web-application-type=none",
                            "--hms.provisioning.task= sPeCiALIzations ",
                            "--hms.provisioning.specializations.enabled=true",
                            "--hms.provisioning.specializations.confirm=SEED_CANONICAL_SPECIALTIES",
                            "--spring.datasource.url=jdbc:h2:mem:safety_cli_none;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                assertThat(StartupSafetyPolicy.isWebContext(ctx)).isFalse();
                assertThat(ctx.containsBean("oneShotProvisioningRunner")).isTrue();
                assertThat(ctx.containsBean("startupCatalogVerificationGate")).isFalse();
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "unknown-task"})
    void rejectsBlankOrInvalidTaskFromEnvironment(String task) {
        var application = applicationWithEnvironment(Map.of("HMS_PROVISIONING_TASK", task));
        assertThatThrownBy(() -> runApplication(application,
                "--spring.datasource.url=jdbc:h2:mem:safety_invalid_task",
                "--hms.document-storage.enabled=false", "--server.port=0"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hms.provisioning.task");
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", " TrUe ", "on", "yes", "1", "off", "invalid", "", "  "})
    void attestedServletRejectsLazyAndMalformedValuesFromEnvironment(String lazy) {
        assertThatThrownBy(() -> runAttestedApplication(Map.of("SPRING_MAIN_LAZY_INITIALIZATION", lazy)))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageContaining("eager bean initialization")
                .hasMessageContaining("spring.main.lazy-initialization");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"false", " FaLsE "})
    void attestedServletWithEagerOrMissingSettingContinuesToDatabaseGuard(String lazy) {
        Map<String, Object> environment = lazy == null
                ? Map.of()
                : Map.of("SPRING_MAIN_LAZY_INITIALIZATION", lazy);
        assertThatThrownBy(() -> runAttestedApplication(environment))
                .isExactlyInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("Database connection URL is missing");
    }

    @Test
    void springPropertyTakesPrecedenceOverEnvironmentForLazyInitialization() {
        assertThatThrownBy(() -> runAttestedApplication(
                Map.of("SPRING_MAIN_LAZYINITIALIZATION", "on"), "--spring.main.lazy-initialization= FaLsE "))
                .isExactlyInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("Database connection URL is missing");

        assertThatThrownBy(() -> runAttestedApplication(
                Map.of("SPRING_MAIN_LAZY_INITIALIZATION", "false"), "--spring.main.lazy-initialization= on "))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageContaining("eager bean initialization");
    }

    @Test
    void attestedNonWebProvisioningAlsoRequiresEagerInitialization() {
        String[] nonWeb = {"--spring.main.web-application-type=none", "--hms.provisioning.task=specializations"};
        assertThatThrownBy(() -> runAttestedApplication(Map.of("SPRING_MAIN_LAZYINITIALIZATION", "yes"), nonWeb))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageContaining("eager bean initialization");

        assertThatThrownBy(() -> runAttestedApplication(Map.of("SPRING_MAIN_LAZYINITIALIZATION", "false"), nonWeb))
                .isExactlyInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("Database connection URL is missing");
    }

    private static SpringApplication applicationWithEnvironment(Map<String, Object> values) {
        var environment = new StandardEnvironment();
        String sourceName = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        environment.getPropertySources().replace(sourceName, new SystemEnvironmentPropertySource(sourceName, values));
        var application = new SpringApplication(HospitalManagementSystemApplication.class);
        application.setEnvironment(environment);
        return application;
    }

    private static void runAttestedApplication(Map<String, Object> environment, String... overrides) {
        String[] args = Stream.concat(
                Stream.of("--spring.profiles.active=prod", "--spring.datasource.url="),
                Arrays.stream(overrides)).toArray(String[]::new);
        runApplication(applicationWithEnvironment(environment), args);
    }

    private static void runApplication(SpringApplication application, String... args) {
        DatabaseSafetyValidator.runWithEnvironmentForTest(Map.of(), () -> {
            try (var ignored = application.run(args)) {
                // Close the unexpected context if startup succeeds.
            }
        });
    }

    @Test
    @DisplayName("Startup policy rejects invalid enum values and context-level web-mode bypasses")
    void rejectsInvalidEnumValuesAndContextGuards() {
        for (String arg : new String[]{
                "--hms.provisioning.task=invalid_task",
                "--hms.startup.specializations-check=invalid_mode",
                "--hms.startup.admin-check=invalid_admin_mode",
                "--hms.provisioning.admin.if-exists=invalid_policy",
                "--hms.dev.auto-seed-specializations=notabool"
        }) {
            assertThatThrownBy(() -> runWithArgs(
                    "--spring.datasource.url=jdbc:h2:mem:safety_invalid_enum;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                    "--hms.document-storage.enabled=false",
                    "--hms.document-storage.multipart-staging-dir=",
                    arg))
                    .isInstanceOf(IllegalStateException.class);
        }
    }
}
