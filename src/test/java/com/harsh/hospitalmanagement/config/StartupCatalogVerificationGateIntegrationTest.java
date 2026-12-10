package com.harsh.hospitalmanagement.config;

import com.harsh.hospitalmanagement.HospitalManagementSystemApplication;
import com.harsh.hospitalmanagement.config.safety.SafetyTestProcessEnv;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.service.SpecializationCatalogService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.servlet.context.ServletWebServerInitializedEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.security.crypto.password.PasswordEncoder;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StartupCatalogVerificationGateIntegrationTest {

    @Test
    void verificationGateExecutesBeforeTomcatBindsListeningPortAndBeforeRunners() throws Exception {
        String dbName = "gate_prebind_" + UUID.randomUUID().toString().replace("-", "");
        seedH2SchemaOnly(dbName, true, false);
        int port = findFreeLoopbackPort();
        LifecycleRecorder.EVENTS.clear();
        LifecycleRecorder.PORT_LISTENING_DURING_GATE.set(true);
        LifecycleRecorder.PROBED_PORT = port;

        try (var context = new SpringApplication(HospitalManagementSystemApplication.class, PreBindProbeConfiguration.class)
                .run(baseServletArgs(dbName, port, "validate", "off"))) {
            assertThat(context.containsBean("startupCatalogVerificationGate")).isTrue();
            assertThat(LifecycleRecorder.PORT_LISTENING_DURING_GATE.get())
                    .as("Embedded Tomcat port %d must NOT be listening while StartupCatalogVerificationGate runs", port)
                    .isFalse();
            assertThat(LifecycleRecorder.EVENTS).containsExactly(
                    "StartupCatalogVerificationGate:postConstruct:portClosed",
                    "ServletWebServerInitializedEvent",
                    "ApplicationRunner"
            );
            assertThat(isPortAcceptingConnections(port)).isTrue();
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"none", " nOnE "})
    void failedValidateOnEmptyCatalogBlocksTomcatBindCompletely(String taskOverride) throws Exception {
        String dbName = "gate_empty_" + UUID.randomUUID().toString().replace("-", "");
        seedH2SchemaOnly(dbName, false, false);
        int port = findFreeLoopbackPort();
        LifecycleRecorder.EVENTS.clear();

        var application = new SpringApplication(HospitalManagementSystemApplication.class, FailureProbeConfiguration.class);
        var environment = new StandardEnvironment();
        String environmentSource = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        environment.getPropertySources().replace(environmentSource, new SystemEnvironmentPropertySource(
                environmentSource, taskOverride == null ? Map.of() : Map.of("HMS_PROVISIONING_TASK", "specializations")));
        application.setEnvironment(environment);
        String[] baseArgs = baseServletArgs(dbName, port, "validate", "off");
        String[] args = taskOverride == null
                ? baseArgs
                : Stream.concat(Arrays.stream(baseArgs), Stream.of("--hms.provisioning.task=" + taskOverride))
                        .toArray(String[]::new);

        assertThatThrownBy(() -> SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var ignored = application.run(args)) {
                // Close the unexpected context if startup fails to enforce validation.
            }
        }))
                .isInstanceOf(BeanCreationException.class)
                .rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Canonical specializations catalog is incomplete");

        assertThat(LifecycleRecorder.EVENTS).doesNotContain("ServletWebServerInitializedEvent", "ApplicationRunner");
        assertThat(isPortAcceptingConnections(port)).isFalse();
    }

    @Test
    void validateFailsClosedWhenCatalogIsIncomplete15Of16Specialties() throws Exception {
        String dbName = "gate_incomplete_" + UUID.randomUUID().toString().replace("-", "");
        seedPartialCanonicalCatalog(dbName, 15);
        int port = findFreeLoopbackPort();

        assertThatThrownBy(() -> SafetyTestProcessEnv.runWith(
                Map.of(),
                () -> new SpringApplication(HospitalManagementSystemApplication.class)
                        .run(baseServletArgs(dbName, port, "validate", "off"))))
                .isInstanceOf(BeanCreationException.class)
                .rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing 1");

        assertThat(isPortAcceptingConnections(port)).isFalse();
    }

    @Test
    void nonEmptyModeSupportsCustomCatalogWhileRejectingEmptyOrPlaceholderOnlyCatalog() throws Exception {
        String emptyDb = "gate_nonempty_empty_" + UUID.randomUUID().toString().replace("-", "");
        seedH2SchemaOnly(emptyDb, false, false);
        int emptyPort = findFreeLoopbackPort();
        assertThatThrownBy(() -> SafetyTestProcessEnv.runWith(
                Map.of(),
                () -> new SpringApplication(HospitalManagementSystemApplication.class)
                        .run(baseServletArgs(emptyDb, emptyPort, "non-empty", "off"))))
                .isInstanceOf(BeanCreationException.class)
                .rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("contains no active specialties");

        String placeholderOnlyDb = "gate_nonempty_ph_" + UUID.randomUUID().toString().replace("-", "");
        seedPlaceholderOnly(placeholderOnlyDb);
        int phPort = findFreeLoopbackPort();
        assertThatThrownBy(() -> SafetyTestProcessEnv.runWith(
                Map.of(),
                () -> new SpringApplication(HospitalManagementSystemApplication.class)
                        .run(baseServletArgs(placeholderOnlyDb, phPort, "non-empty", "off"))))
                .isInstanceOf(BeanCreationException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class);

        String customDb = "gate_nonempty_custom_" + UUID.randomUUID().toString().replace("-", "");
        seedPartialCanonicalCatalog(customDb, 1);
        int customPort = findFreeLoopbackPort();
        try (var context = new SpringApplication(HospitalManagementSystemApplication.class)
                .run(baseServletArgs(customDb, customPort, "non-empty", "off"))) {
            assertThat(context.isRunning()).isTrue();
            assertThat(context.getBean(SpecializationRepository.class).count()).isEqualTo(1L);
        }
    }

    @Test
    void offModeBootsWithEmptyCatalogAndZeroWrites() throws Exception {
        String dbName = "gate_off_" + UUID.randomUUID().toString().replace("-", "");
        seedH2SchemaOnly(dbName, false, false);
        int port = findFreeLoopbackPort();

        try (var context = new SpringApplication(HospitalManagementSystemApplication.class)
                .run(baseServletArgs(dbName, port, "off", "off"))) {
            assertThat(context.isRunning()).isTrue();
            assertThat(context.getBean(SpecializationRepository.class).count()).isZero();
        }
    }

    @Test
    void adminCheckRequireAtLeastOneFailsClosedWhenZeroAdminsAndSucceedsWithExistingAdmin() throws Exception {
        String emptyAdminDb = "gate_admin_0_" + UUID.randomUUID().toString().replace("-", "");
        seedH2SchemaOnly(emptyAdminDb, true, false);
        int p1 = findFreeLoopbackPort();

        assertThatThrownBy(() -> SafetyTestProcessEnv.runWith(
                Map.of(),
                () -> new SpringApplication(HospitalManagementSystemApplication.class)
                        .run(baseServletArgs(emptyAdminDb, p1, "validate", "require-at-least-one"))))
                .isInstanceOf(BeanCreationException.class)
                .rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("At least one ADMIN user is required");
        assertThat(isPortAcceptingConnections(p1)).isFalse();

        String presentAdminDb = "gate_admin_1_" + UUID.randomUUID().toString().replace("-", "");
        seedH2SchemaOnly(presentAdminDb, true, true);
        int p2 = findFreeLoopbackPort();
        try (var context = new SpringApplication(HospitalManagementSystemApplication.class)
                .run(baseServletArgs(presentAdminDb, p2, "validate", "require-at-least-one"))) {
            assertThat(context.isRunning()).isTrue();
            assertThat(context.getBean(UserRepository.class).existsByRole(Role.ADMIN)).isTrue();
        }
    }

    @Test
    void databaseAccessFailureDuringCatalogVerificationFailsClosedBeforeTomcatBinds() throws Exception {
        String dbName = "gate_dbfail_" + UUID.randomUUID().toString().replace("-", "");
        seedH2SchemaOnly(dbName, true, false);
        int port = findFreeLoopbackPort();

        assertThatThrownBy(() -> SafetyTestProcessEnv.runWith(
                Map.of(),
                () -> new SpringApplication(HospitalManagementSystemApplication.class, ClosedConnectionFailureConfiguration.class)
                        .run(baseServletArgs(dbName, port, "validate", "off"))))
                .isInstanceOf(BeanCreationException.class);
        assertThat(isPortAcceptingConnections(port)).isFalse();
    }

    @Test
    void invalidCheckModesAndLazyInitUnderAttestationFailClosedBeforePortBind() throws Exception {
        String dbName = "gate_invalid_" + UUID.randomUUID().toString().replace("-", "");
        seedH2SchemaOnly(dbName, true, false);
        int port = findFreeLoopbackPort();

        for (String extraArg : List.of(
                "--hms.startup.specializations-check=invalid_mode",
                "--hms.startup.admin-check=invalid_admin_mode",
                "--hms.startup.specializations-check=   ",
                "--hms.release-attestation.required=true"
        )) {
            String[] base = baseServletArgs(dbName, port, "validate", "off");
            String[] args = extraArg.equals("--hms.release-attestation.required=true")
                    ? new String[]{base[0], base[1], base[2], base[3], base[4], base[5], base[6], base[7], base[8],
                    extraArg, "--spring.main.lazy-initialization=true"}
                    : new String[]{base[0], base[1], base[2], base[3], base[4], base[5], base[6], base[7], base[8],
                    extraArg};
            assertThatThrownBy(() -> SafetyTestProcessEnv.runWith(
                    Map.of(),
                    () -> new SpringApplication(HospitalManagementSystemApplication.class).run(args)))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(isPortAcceptingConnections(port)).isFalse();
        }
    }

    private static void seedH2SchemaOnly(String dbName, boolean seedSpecializations, boolean seedAdmin) {
        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var ctx = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--spring.jpa.hibernate.ddl-auto=create",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                if (seedSpecializations) {
                    ctx.getBean(SpecializationCatalogService.class).seedCanonicalSpecialties();
                }
                if (seedAdmin) {
                    User admin = new User();
                    admin.setEmail("gate.admin@clinicgrid.test");
                    admin.setPassword(ctx.getBean(PasswordEncoder.class).encode("ValidAdminPass987!"));
                    admin.setRole(Role.ADMIN);
                    ctx.getBean(UserRepository.class).saveAndFlush(admin);
                }
            }
        });
    }

    private static void seedPartialCanonicalCatalog(String dbName, int count) {
        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var ctx = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--spring.jpa.hibernate.ddl-auto=create",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                var repo = ctx.getBean(SpecializationRepository.class);
                for (int i = 0; i < count; i++) {
                    var canonical = SpecializationCatalogService.CANONICAL_SPECIALTIES.get(i);
                    Specialization s = new Specialization();
                    s.setName(canonical.name());
                    s.setDescription(canonical.description());
                    repo.saveAndFlush(s);
                }
            }
        });
    }

    private static void seedPlaceholderOnly(String dbName) {
        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var ctx = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--spring.jpa.hibernate.ddl-auto=create",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                Specialization s = new Specialization();
                s.setName("Doc Catalog Spec " + UUID.randomUUID());
                s.setDescription("Placeholder");
                ctx.getBean(SpecializationRepository.class).saveAndFlush(s);
            }
        });
    }

    private static String[] baseServletArgs(String dbName, int port, String specCheck, String adminCheck) {
        return new String[]{
                "--server.address=127.0.0.1",
                "--server.port=" + port,
                "--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                "--spring.jpa.hibernate.ddl-auto=validate",
                "--hms.startup.specializations-check=" + specCheck,
                "--hms.startup.admin-check=" + adminCheck,
                "--hms.dev.auto-seed-specializations=false",
                "--hms.document-storage.enabled=false",
                "--hms.document-storage.multipart-staging-dir="
        };
    }

    private static int findFreeLoopbackPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static boolean isPortAcceptingConnections(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 250);
            return true;
        } catch (ConnectException refused) {
            return false;
        } catch (IOException ignored) {
            return false;
        }
    }

    static final class LifecycleRecorder {
        static final List<String> EVENTS = new CopyOnWriteArrayList<>();
        static final AtomicBoolean PORT_LISTENING_DURING_GATE = new AtomicBoolean(true);
        static volatile int PROBED_PORT;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class PreBindProbeConfiguration {
        @Bean
        HibernatePropertiesCustomizer gateSqlHook(
                @Autowired(required = false) DataSource dataSource) {
            return properties -> properties.put("hibernate.session_factory.statement_inspector",
                    (org.hibernate.resource.jdbc.spi.StatementInspector) sql -> {
                        if (sql != null && sql.toLowerCase().contains("specializations")
                                && LifecycleRecorder.EVENTS.isEmpty()) {
                            boolean listening = isPortAcceptingConnections(LifecycleRecorder.PROBED_PORT);
                            LifecycleRecorder.PORT_LISTENING_DURING_GATE.set(listening);
                            LifecycleRecorder.EVENTS.add(
                                    "StartupCatalogVerificationGate:postConstruct:" + (listening ? "portOpen" : "portClosed"));
                        }
                        return sql;
                    });
        }

        @EventListener
        void onWebServerInitialized(ServletWebServerInitializedEvent event) {
            LifecycleRecorder.EVENTS.add("ServletWebServerInitializedEvent");
        }

        @Bean
        ApplicationRunner lifecycleRunner() {
            return args -> LifecycleRecorder.EVENTS.add("ApplicationRunner");
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FailureProbeConfiguration {
        @EventListener
        void onWebServerInitialized(ServletWebServerInitializedEvent event) {
            LifecycleRecorder.EVENTS.add("ServletWebServerInitializedEvent");
        }

        @Bean
        ApplicationRunner lifecycleRunner() {
            return args -> LifecycleRecorder.EVENTS.add("ApplicationRunner");
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ClosedConnectionFailureConfiguration {
        @Bean
        HibernatePropertiesCustomizer forceQueryFailureDuringGate() {
            return properties -> properties.put("hibernate.session_factory.statement_inspector",
                    (org.hibernate.resource.jdbc.spi.StatementInspector) sql -> {
                        if (sql != null && sql.toLowerCase().contains("specializations")) {
                            throw new IllegalStateException("Simulated database read failure during gate check");
                        }
                        return sql;
                    });
        }
    }
}
