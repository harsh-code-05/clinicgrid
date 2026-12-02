package com.harsh.hospitalmanagement.config.safety;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Fail-closed parser and contract validator for opt-in isolated PostgreSQL test mode.
 * Allows targeting an ephemeral local PostgreSQL container on 127.0.0.1:&lt;port&gt;
 * without weakening port 5433 default rules or production safety gates.
 */
final class IsolatedPostgresTestContract {

    static final String ENV_ENABLED = "HMS_POSTGRES_TEST_ENABLED";
    static final String ENV_ISOLATED = "HMS_POSTGRES_TEST_ISOLATED";
    static final String ENV_PORT = "HMS_POSTGRES_TEST_PORT";
    static final String ENV_NONCE = "HMS_POSTGRES_TEST_NONCE";
    static final String ENV_DATABASE = "HMS_POSTGRES_TEST_DATABASE";
    static final String ENV_OID = "HMS_POSTGRES_TEST_OID";
    static final String ENV_CONFIRM = "HMS_POSTGRES_TEST_CONFIRM";
    static final String ENV_USER = "HMS_POSTGRES_TEST_USER";
    static final String ENV_PASSWORD = "HMS_POSTGRES_TEST_PASSWORD";

    static final String ISOLATED_HOST = "127.0.0.1";
    static final int DEFAULT_LOCAL_PORT = 5433;
    static final int POSTGRES_DEFAULT_PORT = 5432;
    static final int MIN_ISOLATED_PORT = 1024;
    static final int MAX_ISOLATED_PORT = 65535;
    static final long PROTECTED_LIVE_OID = 16560L;

    static final Pattern DISPOSABLE_DB_PATTERN = Pattern.compile("^hms_dev_test_[0-9a-f]{32}$");
    static final Pattern NONCE_PATTERN = Pattern.compile("^[0-9a-f]{32}$");
    static final Pattern OID_PATTERN = Pattern.compile("^[1-9][0-9]{0,9}$");
    static final Pattern PORT_PATTERN = Pattern.compile("^[1-9][0-9]{3,4}$");
    static final List<String> MIGRATIONS = List.of(
            "BASELINE", "SCH-02", "DISCO-01", "DISCO-02", "DOC-01", "AI-01", "AI-02",
            "APPT-CANCEL-01", "BILL-01", "DISCO-03");

    private final String database;
    private final long oid;
    private final String user;
    private final String password;
    private final int port;
    private final String nonce;

    private IsolatedPostgresTestContract(String database, long oid, String user, String password, int port, String nonce) {
        this.database = database;
        this.oid = oid;
        this.user = user;
        this.password = password;
        this.port = port;
        this.nonce = nonce;
    }

    String database() {
        return database;
    }

    long oid() {
        return oid;
    }

    String user() {
        return user;
    }

    String password() {
        return password;
    }

    int port() {
        return port;
    }

    String nonce() {
        return nonce;
    }

    String jdbcUrl() {
        return "jdbc:postgresql://" + ISOLATED_HOST + ":" + port + "/" + database;
    }

    /**
     * Resolves and strictly validates isolated PostgreSQL test mode if requested in {@code environment}.
     * Returns empty when default port 5433 behavior is active and no isolated test variables are present.
     */
    static Optional<IsolatedPostgresTestContract> resolveOptional(Map<String, String> environment, boolean isProduction) {
        if (environment == null || environment.isEmpty()) {
            return Optional.empty();
        }

        String enabledRaw = environment.get(ENV_ENABLED);
        String isolatedRaw = environment.get(ENV_ISOLATED);
        String portRaw = environment.get(ENV_PORT);
        String nonceRaw = environment.get(ENV_NONCE);

        boolean hasIsolatedFlag = hasText(isolatedRaw) && !"false".equals(isolatedRaw);
        boolean hasIsolatedVars = hasText(portRaw) || hasText(nonceRaw);
        boolean testEnabledFlag = hasText(enabledRaw) && !"false".equals(enabledRaw);

        if (isProduction) {
            if (hasIsolatedFlag || hasIsolatedVars || testEnabledFlag) {
                throw new IllegalArgumentException(
                        "CRITICAL PRODUCTION SAFETY VIOLATION: Isolated or disposable PostgreSQL test mode cannot run in production."
                );
            }
            return Optional.empty();
        }

        if (!hasIsolatedFlag && !hasIsolatedVars) {
            return Optional.empty();
        }

        if (!"true".equals(enabledRaw)) {
            throw new IllegalArgumentException(ENV_ENABLED + " must be exact lowercase 'true' when isolated test mode is configured");
        }
        if (!"true".equals(isolatedRaw)) {
            throw new IllegalArgumentException(ENV_ISOLATED + " must be exact lowercase 'true'");
        }

        BaseTarget base = parseBaseTarget(environment);
        int port = parseIsolatedPort(required(environment, ENV_PORT));
        String nonce = parseNonce(required(environment, ENV_NONCE));

        return Optional.of(new IsolatedPostgresTestContract(
                base.database(), base.oid(), base.user(), base.password(), port, nonce));
    }

    static BaseTarget parseBaseTarget(Map<String, String> environment) {
        String database = required(environment, ENV_DATABASE);
        if (!DISPOSABLE_DB_PATTERN.matcher(database).matches()) {
            throw new IllegalArgumentException(ENV_DATABASE + " must match hms_dev_test_[0-9a-f]{32}");
        }
        String oidText = required(environment, ENV_OID);
        if (!OID_PATTERN.matcher(oidText).matches()) {
            throw new IllegalArgumentException(ENV_OID + " must be a positive decimal OID");
        }
        long oid = Long.parseLong(oidText);
        if (oid > 0xffffffffL || oid == PROTECTED_LIVE_OID) {
            throw new IllegalArgumentException(ENV_OID + " is outside the permitted OID range");
        }
        if (!(database + ":" + oidText).equals(required(environment, ENV_CONFIRM))) {
            throw new IllegalArgumentException(ENV_CONFIRM + " must exactly match the disposable database name and OID");
        }
        return new BaseTarget(database, oid, required(environment, ENV_USER), required(environment, ENV_PASSWORD));
    }

    static int parseIsolatedPort(String portText) {
        if (!PORT_PATTERN.matcher(portText).matches()) {
            throw new IllegalArgumentException(ENV_PORT + " must be an integer port between 1024 and 65535");
        }
        int port = Integer.parseInt(portText);
        if (port < MIN_ISOLATED_PORT || port > MAX_ISOLATED_PORT
                || port == POSTGRES_DEFAULT_PORT || port == DEFAULT_LOCAL_PORT) {
            throw new IllegalArgumentException(
                    ENV_PORT + " must be between " + MIN_ISOLATED_PORT + " and " + MAX_ISOLATED_PORT
                            + " excluding " + POSTGRES_DEFAULT_PORT + " and " + DEFAULT_LOCAL_PORT
            );
        }
        return port;
    }

    static String parseNonce(String nonce) {
        if (!NONCE_PATTERN.matcher(nonce).matches()) {
            throw new IllegalArgumentException(ENV_NONCE + " must be a 32-character lowercase hexadecimal value");
        }
        return nonce;
    }

    private static String required(Map<String, String> environment, String key) {
        String value = environment.get(key);
        if (!hasText(value)) {
            throw new IllegalArgumentException("Required test environment variable is missing: " + key);
        }
        return value;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    record BaseTarget(String database, long oid, String user, String password) {
    }

    void verifyLiveTarget(DataSource dataSource) {
        verifyLiveConnection(dataSource, database, oid, user, port, true, nonce);
    }

    static void verifyLiveConnection(
            DataSource dataSource,
            String database,
            long oid,
            String user,
            int port,
            boolean isolated,
            String nonce) {
        try (var connection = dataSource.getConnection()) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.setQueryTimeout(5);
                try (var result = statement.executeQuery("""
                        SELECT pg_catalog.current_database(), d.oid::bigint, current_user, session_user,
                            pg_catalog.host(pg_catalog.inet_server_addr()), pg_catalog.inet_server_port(),
                            pg_catalog.current_setting('server_version_num')::integer,
                            pg_catalog.current_setting('transaction_read_only')
                        FROM pg_catalog.pg_database d WHERE d.datname = pg_catalog.current_database()
                        """)) {
                    if (!result.next()
                            || !database.equals(result.getString(1)) || oid != result.getLong(2)
                            || !user.equals(result.getString(3)) || !user.equals(result.getString(4))
                            || !ISOLATED_HOST.equals(result.getString(5)) || result.getInt(6) != port
                            || result.getInt(7) < 180001 || !"on".equals(result.getString(8))
                            || result.next()) {
                        throw new DatabaseSafetyException(
                                "PostgreSQL test target identity did not match the explicit opt-in");
                    }
                }
                if (isolated) {
                    try (var guard = statement.executeQuery("SELECT nonce FROM hms_disposable_guard.guard LIMIT 2")) {
                        if (!guard.next() || nonce == null || !nonce.equals(guard.getString(1)) || guard.next()) {
                            throw new DatabaseSafetyException(
                                    "PostgreSQL isolated test target failed disposable guard nonce verification");
                        }
                    }
                }
                try (var result = statement.executeQuery("""
                        SELECT database_name::text, database_oid::bigint, purpose
                        FROM hms_migration.release_target LIMIT 2
                        """)) {
                    if (!result.next() || !database.equals(result.getString(1))
                            || oid != result.getLong(2) || !"DISPOSABLE_TEST".equals(result.getString(3))
                            || result.next()) {
                        throw new DatabaseSafetyException(
                                "PostgreSQL test target must have exactly one matching disposable attestation");
                    }
                }
                try (var result = statement.executeQuery("""
                        SELECT version, migration_id, sha256, catalog_sha256, applied_at IS NOT NULL
                        FROM hms_migration.migration_ledger ORDER BY version
                        """)) {
                    for (int i = 0; i < MIGRATIONS.size(); i++) {
                        if (!result.next() || result.getInt(1) != i + 1
                                || !MIGRATIONS.get(i).equals(result.getString(2))
                                || !isSha256(result.getString(3)) || !isSha256(result.getString(4))
                                || !result.getBoolean(5)) {
                            throw new DatabaseSafetyException(
                                    "PostgreSQL test target has an incomplete migration ledger");
                        }
                    }
                    if (result.next()) {
                        throw new DatabaseSafetyException(
                                "PostgreSQL test target has unexpected migrations");
                    }
                }
            } finally {
                connection.rollback();
            }
        } catch (DatabaseSafetyException failure) {
            throw failure;
        } catch (SQLException | com.zaxxer.hikari.pool.HikariPool.PoolInitializationException failure) {
            throw new DatabaseSafetyException("Could not verify the authenticated disposable PostgreSQL test connection");
        }
    }

    private static boolean isSha256(String checksum) {
        return checksum != null && checksum.matches("[0-9a-f]{64}");
    }
}
