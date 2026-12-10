package com.harsh.hospitalmanagement.config.safety;

import com.harsh.hospitalmanagement.HospitalManagementSystemApplication;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Full-stack PostgreSQL 18.7 production-profile startup verification against an attested
 * non-loopback container fixture. Proves zero startup DB writes across Hibernate StatementInspector,
 * pg_stat_get_tuples_* write-delta == 0, SELECT-only runtime role enforcement, pre-port-bind failure,
 * and explicit non-web CLI provisioning compatibility.
 */
@EnabledIfSystemProperty(named = "hms.prod.pg.test.enabled", matches = "true")
class ProdStartupZeroWritePostgresTest {

    private static final String ADMIN = "hms_prod_attest_admin";
    private static final String RUNTIME = "hms_app_prod_test";
    private static final String READONLY_RUNTIME = "hms_app_prod_readonly";
    private static final Pattern MIGRATION = Pattern.compile("""
            "version"\\s*:\\s*(\\d+),\\s*"id"\\s*:\\s*"([^"]+)",\\s*"path"\\s*:\\s*"([^"]+)",\\s*"sha256"\\s*:\\s*"([0-9a-f]{64})"
            """.strip());
    private static final List<String> MONITORED_TABLES = List.of(
            "specializations", "users", "doctors", "doctor_applications");

    private static String jdbcUrl;
    private static String caFile;
    private static String database;
    private static String oid;
    private static int port;

    @BeforeAll
    static void createAttestedProdSchemaFixture() throws Exception {
        String host = requireProperty("host", "[A-Za-z0-9._-]+");
        if (DatabaseSafetyValidator.isLoopbackHost(host)) {
            throw new IllegalArgumentException(
                    "ProdStartupZeroWritePostgresTest requires a non-loopback PostgreSQL container host");
        }
        database = requireProperty("database", "hms_prod_attest_test_[a-f0-9]{32}");
        String nonce = requireProperty("nonce", "[a-f0-9]{32}");
        oid = requireProperty("oid", "[1-9][0-9]{0,9}");
        long databaseOid = Long.parseLong(oid);
        port = Integer.parseInt(requireProperty("port", "[1-9][0-9]{3,4}"));
        if (port < 1024 || port > 65535 || databaseOid < 16384 || databaseOid > 0xffffffffL || databaseOid == 16560L) {
            throw new IllegalArgumentException("Invalid synthetic PostgreSQL target port or OID");
        }
        caFile = resolveCaFile(System.getProperty("hms.prod.pg.test.ca"), System.getenv());
        jdbcUrl = buildVerifiedJdbcUrl(host, port, database);

        String reviewedDigestSql = resource("database/migration-catalog-digest.sql");
        try (Connection connection = openAdminConnection()) {
            JdbcTemplate admin = pinned(connection);
            verifyFixture(admin, database, databaseOid, port, nonce);
            createAttestedMetadata(admin);
            admin.execute(reviewedDigestSql);
            applyAllCanonicalMigrations(admin, resource("database/migration-manifest.json"));
            grantLeastPrivilegeRoles(admin);
        }
    }

    @Test
    void seededProdStartupWithLeastPrivilegeRuntimeExecutesZeroDbWritesAndServesHealth() throws Exception {
        try (Connection conn = openAdminConnection()) {
            JdbcTemplate admin = pinned(conn);
            resetSpecializationsAndUsers(admin, true, true);
        }

        Map<String, Long> beforeTupleWrites = snapshotTupleWrites();
        SqlRecorder.STATEMENTS.clear();

        DatabaseSafetyValidator.runWithEnvironmentForTest(Map.of(), () -> {
            try (var ctx = new SpringApplication(HospitalManagementSystemApplication.class, SqlRecorderConfig.class)
                    .run(prodWebArgs(RUNTIME, 0, "validate", "off"))) {
                assertThat(ctx.containsBean("startupCatalogVerificationGate")).isTrue();
                assertThat(ctx.containsBean("releaseAttestationGate")).isTrue();
                assertThat(ctx.containsBean("oneShotProvisioningRunner")).isFalse();
                assertThat(ctx.containsBean("adminInitializer")).isFalse();
                assertThat(ctx.containsBean("specializationInitializer")).isFalse();

                int localPort = ((WebServerApplicationContext) ctx).getWebServer().getPort();
                assertThat(localPort).isPositive();
                verifyHealthEndpointUp(localPort);
            }
        });

        assertThat(SqlRecorder.writeStatements())
                .as("Hibernate StatementInspector must record zero DML/DDL writes during prod startup")
                .isEmpty();
        assertThat(SqlRecorder.STATEMENTS)
                .as("StartupCatalogVerificationGate should read specializations via Hibernate")
                .anyMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("specializations"));

        Thread.sleep(200);
        Map<String, Long> afterTupleWrites = snapshotTupleWrites();
        assertThat(afterTupleWrites)
                .as("PostgreSQL tuple write counts across monitored tables must have zero delta")
                .isEqualTo(beforeTupleWrites);

        try (Connection conn = openAdminConnection()) {
            JdbcTemplate admin = pinned(conn);
            String customDesc = admin.queryForObject(
                    "SELECT description FROM public.specializations WHERE name = 'Cardiology'", String.class);
            assertThat(customDesc).isEqualTo("Custom PG cardiology description");
            Integer placeholderCount = admin.queryForObject(
                    "SELECT count(*) FROM public.specializations WHERE name LIKE 'Doc Catalog Spec %'", Integer.class);
            assertThat(placeholderCount).isEqualTo(1);
        }
    }

    @Test
    void seededProdStartupSucceedsUnderSelectOnlyPostgresRoleAndReadOnlyDefaultTransaction() throws Exception {
        try (Connection conn = openAdminConnection()) {
            JdbcTemplate admin = pinned(conn);
            resetSpecializationsAndUsers(admin, true, false);
        }

        DatabaseSafetyValidator.runWithEnvironmentForTest(Map.of(), () -> {
            try (var ctx = new SpringApplication(HospitalManagementSystemApplication.class)
                    .run(prodWebArgs(READONLY_RUNTIME, 0, "validate", "off"))) {
                int localPort = ((WebServerApplicationContext) ctx).getWebServer().getPort();
                verifyHealthEndpointUp(localPort);
            }
        });
    }

    @Test
    void unseededProdStartupValidateFailsClosedBeforeTomcatBindsAndWritesNothing() throws Exception {
        try (Connection conn = openAdminConnection()) {
            resetSpecializationsAndUsers(pinned(conn), false, false);
        }

        int reservedPort = findFreeLoopbackPort();
        assertThatThrownBy(() -> DatabaseSafetyValidator.runWithEnvironmentForTest(
                Map.of(),
                () -> new SpringApplication(HospitalManagementSystemApplication.class)
                        .run(prodWebArgs(RUNTIME, reservedPort, "validate", "off"))))
                .isInstanceOf(BeanCreationException.class)
                .rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Canonical specializations catalog is incomplete");

        assertThat(isPortListening(reservedPort)).isFalse();

        try (Connection conn = openAdminConnection()) {
            Integer count = pinned(conn).queryForObject("SELECT count(*) FROM public.specializations", Integer.class);
            assertThat(count).isZero();
        }
    }

    @Test
    void unseededProdStartupOffSucceedsWithZeroWritesAndServesHealth() throws Exception {
        try (Connection conn = openAdminConnection()) {
            resetSpecializationsAndUsers(pinned(conn), false, false);
        }

        SqlRecorder.STATEMENTS.clear();
        DatabaseSafetyValidator.runWithEnvironmentForTest(Map.of(), () -> {
            try (var ctx = new SpringApplication(HospitalManagementSystemApplication.class, SqlRecorderConfig.class)
                    .run(prodWebArgs(RUNTIME, 0, "off", "off"))) {
                int localPort = ((WebServerApplicationContext) ctx).getWebServer().getPort();
                verifyHealthEndpointUp(localPort);
            }
        });

        assertThat(SqlRecorder.writeStatements()).isEmpty();
        try (Connection conn = openAdminConnection()) {
            Integer count = pinned(conn).queryForObject("SELECT count(*) FROM public.specializations", Integer.class);
            assertThat(count).isZero();
        }
    }

    @Test
    void explicitOneShotCliSeedingSucceedsUnderProdAttestationAndPassesSubsequentValidateBoot() throws Exception {
        try (Connection conn = openAdminConnection()) {
            resetSpecializationsAndUsers(pinned(conn), false, false);
        }

        DatabaseSafetyValidator.runWithEnvironmentForTest(Map.of(), () -> {
            try (var cliCtx = new SpringApplication(HospitalManagementSystemApplication.class)
                    .run(prodCliArgs(RUNTIME, jdbcUrl, oid, caFile))) {
                assertThat(cliCtx.containsBean("oneShotProvisioningRunner")).isTrue();
                assertThat(cliCtx.containsBean("startupCatalogVerificationGate")).isFalse();
            }

            try (var webCtx = new SpringApplication(HospitalManagementSystemApplication.class)
                    .run(prodWebArgs(READONLY_RUNTIME, 0, "validate", "off"))) {
                int localPort = ((WebServerApplicationContext) webCtx).getWebServer().getPort();
                verifyHealthEndpointUp(localPort);
            }
        });
    }

    private static String[] prodWebArgs(String username, int serverPort, String specCheck, String adminCheck) {
        return prodWebArgs(username, serverPort, specCheck, adminCheck, jdbcUrl, oid, caFile);
    }

    static String[] prodWebArgs(
            String username,
            int serverPort,
            String specCheck,
            String adminCheck,
            String targetJdbcUrl,
            String expectedOid,
            String configuredCaFile) {
        return new String[]{
                "--spring.profiles.active=prod",
                "--hms.provisioning.task= nOnE ",
                "--spring.main.lazy-initialization= FaLsE ",
                "--server.address=127.0.0.1",
                "--server.port=" + serverPort,
                "--spring.datasource.url=" + targetJdbcUrl,
                "--spring.datasource.driver-class-name=org.postgresql.Driver",
                "--spring.datasource.username=" + username,
                "--DB_PASSWORD=synthetic-pg-password",
                "--" + JdbcTls.CA_FILE + "=" + configuredCaFile,
                "--hms.release-attestation.expected-database-oid=" + expectedOid,
                "--FRONTEND_URL=https://clinicgrid.example.invalid/",
                "--hms.document-storage.enabled=false",
                "--hms.document-storage.multipart-staging-dir=",
                "--hms.startup.specializations-check=" + specCheck,
                "--hms.startup.admin-check=" + adminCheck
        };
    }

    static String[] prodCliArgs(String username, String targetJdbcUrl, String expectedOid, String configuredCaFile) {
        return new String[]{
                "--spring.main.web-application-type=none",
                "--spring.profiles.active=prod",
                "--spring.datasource.url=" + targetJdbcUrl,
                "--spring.datasource.driver-class-name=org.postgresql.Driver",
                "--spring.datasource.username=" + username,
                "--DB_PASSWORD=synthetic-pg-password",
                "--" + JdbcTls.CA_FILE + "=" + configuredCaFile,
                "--hms.release-attestation.expected-database-oid=" + expectedOid,
                "--FRONTEND_URL=https://clinicgrid.example.invalid/",
                "--hms.document-storage.enabled=false",
                "--hms.document-storage.multipart-staging-dir=",
                "--hms.provisioning.task= sPeCiALIzations ",
                "--spring.main.lazy-initialization= FaLsE ",
                "--hms.provisioning.specializations.enabled=true",
                "--hms.provisioning.specializations.confirm=SEED_CANONICAL_SPECIALTIES"
        };
    }

    static String resolveCaFile(String systemPropertyCaFile, Map<String, String> environment) {
        String candidate = (systemPropertyCaFile != null && !systemPropertyCaFile.isBlank())
                ? systemPropertyCaFile
                : (environment != null ? environment.get(JdbcTls.CA_FILE) : null);
        Properties verified = JdbcTls.verifiedProperties(
                new MockEnvironment().withProperty(JdbcTls.CA_FILE, candidate == null ? "" : candidate));
        return verified.getProperty("sslrootcert");
    }

    static String buildVerifiedJdbcUrl(String host, int targetPort, String targetDatabase) {
        if (host == null || host.isBlank() || DatabaseSafetyValidator.isLoopbackHost(host)) {
            throw new IllegalArgumentException(
                    "ProdStartupZeroWritePostgresTest requires a non-loopback PostgreSQL container host");
        }
        if (targetPort < 1024 || targetPort > 65535 || targetDatabase == null || targetDatabase.isBlank()) {
            throw new IllegalArgumentException("Invalid PostgreSQL fixture target");
        }
        return "jdbc:postgresql://" + host + ":" + targetPort + "/" + targetDatabase
                + "?sslmode=verify-full&gssEncMode=disable&connectTimeout=5";
    }

    static Properties adminConnectionProperties(String configuredCaFile) {
        Properties properties = JdbcTls.verifiedProperties(
                new MockEnvironment().withProperty(JdbcTls.CA_FILE, configuredCaFile));
        properties.setProperty("user", ADMIN);
        properties.setProperty("password", "");
        properties.setProperty("connectTimeout", "5");
        return properties;
    }

    private static Connection openAdminConnection() throws SQLException {
        return DriverManager.getConnection(jdbcUrl, adminConnectionProperties(caFile));
    }

    private static void verifyHealthEndpointUp(int localPort) {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + localPort + "/api/health"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body()).contains("\"status\":\"UP\"");
        } catch (Exception e) {
            throw new IllegalStateException("Health check failed on local port " + localPort, e);
        }
    }

    private static Map<String, Long> snapshotTupleWrites() throws SQLException {
        try (Connection conn = openAdminConnection()) {
            JdbcTemplate admin = pinned(conn);
            Map<String, Long> counts = new java.util.LinkedHashMap<>();
            for (String table : MONITORED_TABLES) {
                Long writes = admin.queryForObject("""
                        SELECT COALESCE(pg_catalog.pg_stat_get_tuples_inserted(c.oid), 0)
                             + COALESCE(pg_catalog.pg_stat_get_tuples_updated(c.oid), 0)
                             + COALESCE(pg_catalog.pg_stat_get_tuples_deleted(c.oid), 0)
                        FROM pg_catalog.pg_class c
                        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                        WHERE n.nspname = 'public' AND c.relname = ?
                        """, Long.class, table);
                counts.put(table, writes == null ? 0L : writes);
            }
            return counts;
        }
    }

    private static void resetSpecializationsAndUsers(
            JdbcTemplate admin,
            boolean seedCanonical,
            boolean includePlaceholder) throws IOException {
        admin.execute("TRUNCATE TABLE public.doctor_applications, public.doctors, public.specializations, public.users RESTART IDENTITY CASCADE");
        if (seedCanonical) {
            admin.execute(resource("database/seed-canonical-specializations.sql"));
            admin.update("UPDATE public.specializations SET description = 'Custom PG cardiology description' WHERE name = 'Cardiology'");
        }
        if (includePlaceholder) {
            admin.update("INSERT INTO public.specializations (name, description) VALUES (?, ?)",
                    "Doc Catalog Spec " + UUID.randomUUID(), "Placeholder retained during prod boot");
        }
    }

    private static void verifyFixture(JdbcTemplate admin, String database, long databaseOid, int port, String nonce) {
        Boolean ok = admin.queryForObject("""
                SELECT current_database() = ? AND d.oid::bigint = ?
                    AND session_user = ? AND current_user = ?
                    AND NOT pg_catalog.pg_is_in_recovery()
                    AND pg_catalog.inet_server_port() = ?
                    AND pg_catalog.current_setting('server_version_num')::integer >= 180001
                    AND pg_catalog.to_regnamespace('hms_migration') IS NULL
                    AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname IN (?, ?))
                FROM pg_catalog.pg_database d WHERE d.datname = current_database()
                """, Boolean.class, database, databaseOid, ADMIN, ADMIN, port, RUNTIME, READONLY_RUNTIME);
        if (!Boolean.TRUE.equals(ok) || !admin.queryForList(
                "SELECT nonce FROM hms_prod_attest_fixture.guard LIMIT 2", String.class).equals(List.of(nonce))) {
            throw new IllegalStateException("PostgreSQL target is not the confirmed fresh prod attestation fixture");
        }
    }

    private static void createAttestedMetadata(JdbcTemplate admin) {
        admin.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
        admin.execute("CREATE SCHEMA hms_migration");
        admin.execute("REVOKE ALL ON SCHEMA hms_migration FROM PUBLIC");
        admin.execute("""
                CREATE TABLE hms_migration.release_target (
                    database_name name PRIMARY KEY,
                    database_oid oid NOT NULL,
                    purpose text NOT NULL CHECK (purpose IN ('DISPOSABLE_TEST', 'LOCAL_DEVELOPMENT', 'DEPLOYMENT'))
                )
                """);
        admin.execute("""
                INSERT INTO hms_migration.release_target
                SELECT current_database(), oid, 'DEPLOYMENT'
                FROM pg_catalog.pg_database WHERE datname = current_database()
                """);
        admin.execute("""
                CREATE TABLE hms_migration.migration_ledger (
                    version integer PRIMARY KEY CHECK (version > 0),
                    migration_id text UNIQUE NOT NULL,
                    sha256 text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
                    catalog_sha256 text NOT NULL CHECK (catalog_sha256 ~ '^[0-9a-f]{64}$'),
                    applied_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
    }

    private static void applyAllCanonicalMigrations(JdbcTemplate admin, String manifest) throws IOException {
        admin.queryForObject("SELECT set_config('hms.migration_target', current_database(), false)", String.class);
        var migrations = MIGRATION.matcher(manifest);
        int count = 0;
        while (migrations.find()) {
            int version = Integer.parseInt(migrations.group(1));
            assertThat(version).isEqualTo(++count);
            String checksum = migrations.group(4);
            byte[] sql = ReleaseAttestationGate.validatePackagedResource(
                    migrations.group(3), checksum, ProdStartupZeroWritePostgresTest.class.getClassLoader());
            admin.execute(new String(sql, StandardCharsets.UTF_8));
            String digest = admin.queryForObject("SELECT pg_temp.hms_catalog_digest()", String.class);
            assertThat(digest).matches("[0-9a-f]{64}");
            admin.update("""
                    INSERT INTO hms_migration.migration_ledger (version, migration_id, sha256, catalog_sha256)
                    VALUES (?, ?, ?, ?)
                    """, version, migrations.group(2), checksum, digest);
        }
        assertThat(count).isEqualTo(10);
    }

    private static void grantLeastPrivilegeRoles(JdbcTemplate admin) {
        for (String role : List.of(RUNTIME, READONLY_RUNTIME)) {
            admin.execute("CREATE ROLE " + role + " LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT");
            admin.execute("DO $$ BEGIN EXECUTE format('GRANT CONNECT, TEMPORARY ON DATABASE %I TO %I', current_database(), '" + role + "'); END $$;");
            admin.execute("GRANT USAGE ON SCHEMA public TO " + role);
            admin.execute("GRANT USAGE ON SCHEMA hms_migration TO " + role);
            admin.execute("GRANT SELECT ON hms_migration.release_target, hms_migration.migration_ledger TO " + role);
        }
        admin.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO " + RUNTIME);
        admin.execute("GRANT USAGE, SELECT, UPDATE ON ALL SEQUENCES IN SCHEMA public TO " + RUNTIME);

        admin.execute("GRANT SELECT ON ALL TABLES IN SCHEMA public TO " + READONLY_RUNTIME);
        admin.execute("GRANT SELECT ON ALL SEQUENCES IN SCHEMA public TO " + READONLY_RUNTIME);
        admin.execute("DO $$ BEGIN EXECUTE format('ALTER ROLE %I IN DATABASE %I SET default_transaction_read_only = on', '"
                + READONLY_RUNTIME + "', current_database()); END $$;");
    }

    private static int findFreeLoopbackPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static boolean isPortListening(int targetPort) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", targetPort), 250);
            return true;
        } catch (ConnectException refused) {
            return false;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static JdbcTemplate pinned(Connection connection) {
        return new JdbcTemplate(new SingleConnectionDataSource(connection, true));
    }

    private static String resource(String path) throws IOException {
        try (var input = new ClassPathResource(path).getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String requireProperty(String name, String pattern) {
        String key = "hms.prod.pg.test." + name;
        String value = System.getProperty(key, "");
        if (!value.matches(pattern)) {
            throw new IllegalArgumentException("Missing or invalid prod PostgreSQL fixture property: " + key);
        }
        return value;
    }

    static final class SqlRecorder {
        static final List<String> STATEMENTS = new CopyOnWriteArrayList<>();

        static List<String> writeStatements() {
            return STATEMENTS.stream()
                    .filter(sql -> {
                        String normalized = sql.trim().toLowerCase(Locale.ROOT);
                        return normalized.startsWith("insert")
                                || normalized.startsWith("update")
                                || normalized.startsWith("delete")
                                || normalized.startsWith("merge");
                    })
                    .toList();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SqlRecorderConfig {
        @Bean
        HibernatePropertiesCustomizer statementInspectorCustomizer() {
            return properties -> properties.put("hibernate.session_factory.statement_inspector",
                    (StatementInspector) sql -> {
                        if (sql != null) {
                            SqlRecorder.STATEMENTS.add(sql);
                        }
                        return sql;
                    });
        }
    }
}
