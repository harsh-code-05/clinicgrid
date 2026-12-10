package com.harsh.hospitalmanagement.config.safety;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ssl.LibPQFactory;
import org.postgresql.util.PSQLException;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcTlsTest {
    @TempDir Path directory;

    @Test
    void retainsPoolSettingsAndReplacesEveryTlsOverride() throws Exception {
        Path ca = Files.createFile(directory.resolve("fixture-ca.pem"));
        var environment = new MockEnvironment().withProperty(JdbcTls.CA_FILE, ca.toString());
        try (var pool = new HikariDataSource()) {
            pool.setJdbcUrl("jdbc:postgresql://localhost:5433/fixture?prepareThreshold=0&sslmode=require&sslrootcert=other&%73slfactory=bad");
            pool.addDataSourceProperty("sslhostnameverifier", "bypass");
            pool.addDataSourceProperty("gssEncMode", "prefer");
            JdbcTls.configurePool(pool, environment);
            assertThat(pool.getJdbcUrl()).isEqualTo("jdbc:postgresql://localhost:5433/fixture?prepareThreshold=0");
            assertThat(pool.getDataSourceProperties()).containsEntry("sslmode", "verify-full")
                    .containsEntry("sslrootcert", ca.toString()).containsEntry("gssEncMode", "disable")
                    .doesNotContainKey("sslhostnameverifier");
        }
    }

    @Test
    void missingRelativeAndNonRegularRootsFailClosed() {
        for (String path : new String[]{"", "relative.crt", directory.toString(), directory.resolve("missing.pem").toString()}) {
            var environment = new MockEnvironment().withProperty(JdbcTls.CA_FILE, path);
            assertThatThrownBy(() -> JdbcTls.verifiedProperties(environment))
                    .isInstanceOf(DatabaseSafetyException.class).hasMessageContaining(JdbcTls.CA_FILE);
        }
    }

    @Test
    void trimsWhitespaceDropsBlankQuerySegmentsAndRejectsMalformedUrlEncoding() throws Exception {
        Path ca = Files.createFile(directory.resolve("fixture-ca.pem"));
        var environment = new MockEnvironment().withProperty(JdbcTls.CA_FILE, ca.toString());
        try (var pool = new HikariDataSource()) {
            pool.setJdbcUrl("  jdbc:postgresql://localhost:5433/fixture?&&prepareThreshold=0&&%20sslmode=require&  ");
            JdbcTls.configurePool(pool, environment);
            assertThat(pool.getJdbcUrl()).isEqualTo("jdbc:postgresql://localhost:5433/fixture?prepareThreshold=0");
            assertThat(pool.getDataSourceProperties())
                    .containsEntry("sslmode", "verify-full")
                    .containsEntry("sslrootcert", ca.toString())
                    .containsEntry("gssEncMode", "disable");
        }

        try (var malformed = new HikariDataSource()) {
            malformed.setJdbcUrl("jdbc:postgresql://localhost:5433/fixture?%ZZ=1");
            assertThatThrownBy(() -> JdbcTls.configurePool(malformed, environment))
                    .isInstanceOf(DatabaseSafetyException.class)
                    .hasMessageContaining("malformed query parameter encoding");
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void normalizesForwardSlashWindowsPathsAndRejectsRootlessUnixStylePath() throws Exception {
        Path nested = Files.createDirectories(directory.resolve("secrets"));
        Path ca = Files.createFile(nested.resolve("neon-ca.pem"));
        String forwardSlashPath = nested.resolve("../secrets/neon-ca.pem").toString().replace('\\', '/');
        var environment = new MockEnvironment().withProperty(JdbcTls.CA_FILE, forwardSlashPath);

        Properties props = JdbcTls.verifiedProperties(environment);
        assertThat(props.getProperty("sslrootcert")).isEqualTo(ca.toAbsolutePath().normalize().toString());

        var unixRelative = new MockEnvironment().withProperty(JdbcTls.CA_FILE, "/etc/secrets/neon-ca.pem");
        assertThatThrownBy(() -> JdbcTls.verifiedProperties(unixRelative))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining(JdbcTls.CA_FILE);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void resolvesUnixAbsoluteCaPathsInsideLinuxContainerRuntime() throws Exception {
        Path nested = Files.createDirectories(directory.resolve("secrets"));
        Path ca = Files.createFile(nested.resolve("neon-ca.pem"));
        var environment = new MockEnvironment().withProperty(JdbcTls.CA_FILE, nested + "/../secrets/neon-ca.pem");
        assertThat(JdbcTls.verifiedProperties(environment).getProperty("sslrootcert"))
                .isEqualTo(ca.toAbsolutePath().normalize().toString());
    }

    @Test
    void pgJdbcUsesExplicitSslrootcertRatherThanJvmTruststore() throws Exception {
        // Non-secret self-signed X.509 test certificate for CN=clinicgrid-fixture.invalid.
        String testCaPem = """
                -----BEGIN CERTIFICATE-----
                MIIC+zCCAeOgAwIBAgIIIFspuP2/PZkwDQYJKoZIhvcNAQEMBQAwJTEjMCEGA1UE
                AxMaY2xpbmljZ3JpZC1maXh0dXJlLmludmFsaWQwHhcNMjYxMjEwMDYwODE3WhcN
                MzYxMjA3MDYwODE3WjAlMSMwIQYDVQQDExpjbGluaWNncmlkLWZpeHR1cmUuaW52
                YWxpZDCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBALVKnCKCK7tZzRLI
                +bOMjto7beT594WzYtXDhU2Uo3Qsqx2BFiWekv1iQXD3JWv8OBDHVrqs3lC4kUBc
                8jM3noWL6ZTP0obd2UhhBt7t8Gft1FN+c3RXmRZfZTjYAQxXhzb602ITDeGzky0n
                29EWDB8TFWiecUq6cN9R9miGH8T0zOfDnz/AfLHAn4juX6WAsJFGui3iNwc9isgt
                IIWab0jiqueqkR7osnvAI8NaTV7BeZ0nLcyzsN69qrK46f6MQ6C0faCZXFlETXDX
                pB0yzwWJtjIvUtyF66ABlz2F0rjJeYF6CGHcGuZBy1LREeDDc5ZRxKZPTDDjGtfI
                EHn4waMCAwEAAaMvMC0wHQYDVR0OBBYEFPnZDm+GcuGQonqhcdWrq274xfIsMAwG
                A1UdEwQFMAMBAf8wDQYJKoZIhvcNAQEMBQADggEBAGNeOQmltwO8HYq+JHtlS3Mx
                tRQK0yHfnGYthpMq6y9DHTRG/rjWjrSkHS+01GjW/06r/o3DueADBFqxeCi3ziaw
                BjFnpwAoAdNto6ZCrHwhGDQOgP/MH9l11d6dhzsJBvKqo7CuXji6xCm+IMC9ED2m
                m3v2sm6Fz9XxlRyn3K2cScmilKcwfJvnsw9CFE41hLXkX0LyUrSPUukAFwgFo9gY
                HJpvzYUZNh4aIO+Y00+XHXJdmF9mKct73ouzsE0ZLaNR8bq2xAAGtHZkfTCbGPkw
                NVaIrb/RUh9xKgiIaagHzFCDnLpKtcNHj59KP68HHrVO9uMXFPlU8+tJag25tGc=
                -----END CERTIFICATE-----
                """;
        Path ca = Files.writeString(directory.resolve("neon-ca.crt"), testCaPem);
        Properties verified = JdbcTls.verifiedProperties(
                new MockEnvironment().withProperty(JdbcTls.CA_FILE, ca.toString()));

        // Valid explicit sslrootcert initializes pgJDBC's PKIX TrustManager cleanly.
        assertThat(new LibPQFactory(verified)).isNotNull();

        // Wrong sslrootcert fails even though the JVM has a default cacerts store.
        Properties missingRoot = new Properties();
        missingRoot.setProperty("sslmode", "verify-full");
        missingRoot.setProperty("sslrootcert", directory.resolve("absent-root.crt").toString());
        assertThatThrownBy(() -> new LibPQFactory(missingRoot))
                .isInstanceOf(PSQLException.class)
                .hasMessageContaining("Could not open SSL root certificate file");

        // When sslrootcert is omitted, pgJDBC looks for the OS user-profile default (~/.postgresql/root.crt
        // on Linux/Docker, %APPDATA%/postgresql/root.crt on Windows), never /etc/secrets or JVM cacerts.
        Path defaultRoot = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows")
                ? Path.of(System.getenv("APPDATA"), "postgresql", "root.crt")
                : Path.of(System.getProperty("user.home"), ".postgresql", "root.crt");
        Assumptions.assumeFalse(Files.exists(defaultRoot), "Host has a user-default root.crt");
        Properties omittedRoot = new Properties();
        omittedRoot.setProperty("sslmode", "verify-full");
        assertThatThrownBy(() -> new LibPQFactory(omittedRoot))
                .isInstanceOf(PSQLException.class)
                .hasMessageContaining("Could not open SSL root certificate file");
    }
}
