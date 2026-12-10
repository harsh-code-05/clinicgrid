package com.harsh.hospitalmanagement.config.safety;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unconditional unit regression coverage verifying {@link ProdStartupZeroWritePostgresTest}'s TLS
 * and target-isolation configuration without requiring a live PostgreSQL fixture.
 */
class ProdStartupZeroWritePostgresTlsConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void prodFixtureUsesVerifyFullAndExplicitSslrootcertForWebCliAndAdminConnections() throws Exception {
        Path ca = Files.createFile(tempDir.resolve("fixture-ca.pem"));
        String resolvedCa = ProdStartupZeroWritePostgresTest.resolveCaFile(
                null, Map.of(JdbcTls.CA_FILE, ca.toString()));
        assertThat(resolvedCa).isEqualTo(ca.toAbsolutePath().normalize().toString());

        String url = ProdStartupZeroWritePostgresTest.buildVerifiedJdbcUrl(
                "pg-fixture.example.invalid", 5432, "hms_prod_attest_test_0123456789abcdef0123456789abcdef");
        assertThat(url)
                .startsWith("jdbc:postgresql://pg-fixture.example.invalid:5432/")
                .contains("sslmode=verify-full")
                .contains("gssEncMode=disable")
                .doesNotContain("sslmode=disable");

        Properties adminProps = ProdStartupZeroWritePostgresTest.adminConnectionProperties(resolvedCa);
        assertThat(adminProps)
                .containsEntry("sslmode", "verify-full")
                .containsEntry("sslrootcert", resolvedCa)
                .containsEntry("gssEncMode", "disable")
                .containsEntry("user", "hms_prod_attest_admin");

        assertThat(ProdStartupZeroWritePostgresTest.prodWebArgs(
                "hms_app_prod_test", 0, "validate", "off", url, "30500", resolvedCa))
                .contains("--" + JdbcTls.CA_FILE + "=" + resolvedCa)
                .anySatisfy(arg -> assertThat(arg).contains("sslmode=verify-full"));

        assertThat(ProdStartupZeroWritePostgresTest.prodCliArgs(
                "hms_app_prod_test", url, "30500", resolvedCa))
                .contains("--" + JdbcTls.CA_FILE + "=" + resolvedCa)
                .anySatisfy(arg -> assertThat(arg).contains("sslmode=verify-full"));

        // Verify mandatory production BeanPostProcessor accepts the exact fixture datasource configuration.
        var env = new MockEnvironment()
                .withProperty("spring.datasource.url", url)
                .withProperty(JdbcTls.CA_FILE, resolvedCa);
        env.setActiveProfiles("prod");
        var postProcessor = new DatabaseSafetyBeanPostProcessor(Map::of);
        postProcessor.setEnvironment(env);

        try (var hikari = new HikariDataSource()) {
            hikari.setJdbcUrl(url);
            hikari.setDriverClassName("org.postgresql.Driver");
            assertThat(postProcessor.postProcessBeforeInitialization(hikari, "dataSource")).isSameAs(hikari);
            assertThat(postProcessor.postProcessAfterInitialization(hikari, "dataSource")).isSameAs(hikari);
            assertThat(hikari.getDataSourceProperties())
                    .containsEntry("sslmode", "verify-full")
                    .containsEntry("sslrootcert", resolvedCa)
                    .containsEntry("gssEncMode", "disable");
        }
    }

    @Test
    void rejectsMissingOrInvalidCaFileAndInsecureOrLoopbackFixtureSettings() {
        assertThatThrownBy(() -> ProdStartupZeroWritePostgresTest.resolveCaFile(null, Map.of()))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining(JdbcTls.CA_FILE);

        for (String badPath : new String[]{"", "relative/ca.pem", tempDir.toString(), tempDir.resolve("missing.pem").toString()}) {
            assertThatThrownBy(() -> ProdStartupZeroWritePostgresTest.resolveCaFile(badPath, Map.of()))
                    .isInstanceOf(DatabaseSafetyException.class)
                    .hasMessageContaining(JdbcTls.CA_FILE);
        }

        for (String loopback : new String[]{"127.0.0.1", "localhost", "::1"}) {
            assertThatThrownBy(() -> ProdStartupZeroWritePostgresTest.buildVerifiedJdbcUrl(
                    loopback, 5432, "hms_prod_attest_test_0123456789abcdef0123456789abcdef"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("non-loopback");
        }

        String insecureUrl = "jdbc:postgresql://pg-fixture.example.invalid:5432/"
                + "hms_prod_attest_test_0123456789abcdef0123456789abcdef?sslmode=disable";
        var missingCaEnv = new MockEnvironment().withProperty("spring.datasource.url", insecureUrl);
        missingCaEnv.setActiveProfiles("prod");
        var postProcessor = new DatabaseSafetyBeanPostProcessor(Map::of);
        postProcessor.setEnvironment(missingCaEnv);
        try (var hikari = new HikariDataSource()) {
            hikari.setJdbcUrl(insecureUrl);
            assertThatThrownBy(() -> postProcessor.postProcessBeforeInitialization(hikari, "dataSource"))
                    .isInstanceOf(DatabaseSafetyException.class)
                    .hasMessageContaining(JdbcTls.CA_FILE);
        }

        // Loopback host in prod URL is rejected by DatabaseSafetyValidator before pool setup.
        assertThatThrownBy(() -> DatabaseSafetyValidator.validateDataSourceUrl(
                "jdbc:postgresql://127.0.0.1:5432/hms_prod_attest_test_0123456789abcdef0123456789abcdef?sslmode=verify-full",
                true,
                Map.of()))
                .isInstanceOf(DatabaseSafetyException.class);
    }
}
