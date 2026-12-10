package com.harsh.hospitalmanagement.config.safety;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Selects and attests the synthetic PostgreSQL database before Spring initializes JPA. */
public final class PostgresTestTarget {

    static final String ENABLED = IsolatedPostgresTestContract.ENV_ENABLED;
    static final String ISOLATED = IsolatedPostgresTestContract.ENV_ISOLATED;
    static final String PORT_ENV = IsolatedPostgresTestContract.ENV_PORT;
    static final String NONCE = IsolatedPostgresTestContract.ENV_NONCE;
    private static final String HOST = IsolatedPostgresTestContract.ISOLATED_HOST;
    private static final int DEFAULT_PORT = IsolatedPostgresTestContract.DEFAULT_LOCAL_PORT;
    private static final String H2_URL = "jdbc:h2:mem:doctor_audit_atomicity;DB_CLOSE_DELAY=-1;"
            + "DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL";
    private static final List<String> MIGRATIONS = List.of(
            "BASELINE", "SCH-02", "DISCO-01", "DISCO-02", "DOC-01", "AI-01", "AI-02", "APPT-CANCEL-01",
            "BILL-01", "DISCO-03");

    private final String database;
    private final long oid;
    private final String user;
    private final String password;
    private final boolean isolated;
    private final int port;
    private final String nonce;

    private PostgresTestTarget(
            String database,
            long oid,
            String user,
            String password,
            boolean isolated,
            int port,
            String nonce) {
        this.database = database;
        this.oid = oid;
        this.user = user;
        this.password = password;
        this.isolated = isolated;
        this.port = port;
        this.nonce = nonce;
    }

    static boolean enabled(Map<String, String> environment) {
        return "true".equals(environment.get(ENABLED));
    }

    static PostgresTestTarget fromEnvironment(Map<String, String> environment) {
        if (!enabled(environment)) {
            throw new IllegalArgumentException(ENABLED + " must be exactly true");
        }
        Optional<IsolatedPostgresTestContract> isolatedContract =
                IsolatedPostgresTestContract.resolveOptional(environment, false);
        if (isolatedContract.isPresent()) {
            IsolatedPostgresTestContract spec = isolatedContract.get();
            return new PostgresTestTarget(
                    spec.database(), spec.oid(), spec.user(), spec.password(), true, spec.port(), spec.nonce());
        }
        IsolatedPostgresTestContract.BaseTarget base = IsolatedPostgresTestContract.parseBaseTarget(environment);
        return new PostgresTestTarget(
                base.database(), base.oid(), base.user(), base.password(), false, DEFAULT_PORT, null);
    }

    boolean isIsolated() {
        return isolated;
    }

    int port() {
        return port;
    }

    String nonce() {
        return nonce;
    }

    String url() {
        return "jdbc:postgresql://" + HOST + ":" + port + "/" + database;
    }

    public static void registerProperties(DynamicPropertyRegistry registry) {
        Map<String, String> environment = System.getenv();
        PostgresTestTarget target = enabled(environment) ? fromEnvironment(environment) : null;
        registry.add("spring.datasource.url", () -> target == null ? H2_URL : target.url());
        registry.add("spring.jpa.hibernate.ddl-auto", () -> target == null ? "create-drop" : "validate");
        registry.add("spring.jpa.generate-ddl", () -> false);
        registry.add("spring.sql.init.mode", () -> "never");
        registry.add("spring.flyway.enabled", () -> false);
        registry.add("spring.liquibase.enabled", () -> false);
        registry.add("hms.ai.cloudflare.account-id", () -> "");
        registry.add("hms.ai.cloudflare.api-token", () -> "");
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class TestDataSourceConfiguration {

        @Bean(destroyMethod = "close")
        HikariDataSource dataSource() {
            Map<String, String> environment = System.getenv();
            if (enabled(environment)) {
                return fromEnvironment(environment).attestedDataSource();
            }
            // The hybrid audit suite uses only this in-memory datasource without PostgreSQL opt-in.
            return PostgresTestTarget.dataSource(H2_URL, "sa", "", "org.h2.Driver");
        }
    }

    HikariDataSource attestedDataSource() {
        return attestedDataSource(false);
    }

    HikariDataSource attestedDataSource(boolean readOnly) {
        HikariDataSource dataSource = dataSource(url(), user, password, "org.postgresql.Driver");
        dataSource.setReadOnly(readOnly);
        if (System.getenv(JdbcTls.CA_FILE) != null) {
            JdbcTls.configurePool(dataSource, new org.springframework.core.env.StandardEnvironment());
        } else {
            dataSource.addDataSourceProperty("sslmode", "disable");
            dataSource.addDataSourceProperty("gssEncMode", "disable");
        }
        dataSource.addDataSourceProperty("connectTimeout", "5");
        try {
            verify(dataSource);
            return dataSource;
        } catch (RuntimeException failure) {
            dataSource.close();
            throw failure;
        }
    }

    private static HikariDataSource dataSource(String url, String user, String password, String driver) {
        var dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setUsername(user);
        dataSource.setPassword(password);
        dataSource.setDriverClassName(driver);
        dataSource.setConnectionTimeout(5000);
        dataSource.setMinimumIdle(0);
        return dataSource;
    }

    void verify(DataSource dataSource) {
        try {
            IsolatedPostgresTestContract.verifyLiveConnection(
                    dataSource, database, oid, user, port, isolated, nonce);
        } catch (DatabaseSafetyException failure) {
            throw new IllegalStateException(failure.getMessage());
        }
    }
}
