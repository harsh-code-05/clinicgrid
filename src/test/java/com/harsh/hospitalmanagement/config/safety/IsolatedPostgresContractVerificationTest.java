package com.harsh.hospitalmanagement.config.safety;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IsolatedPostgresContractVerificationTest {

    private static final Map<String, String> VALID_ISOLATED_ENV = Map.of(
            IsolatedPostgresTestContract.ENV_ENABLED, "true",
            IsolatedPostgresTestContract.ENV_ISOLATED, "true",
            IsolatedPostgresTestContract.ENV_PORT, "55434",
            IsolatedPostgresTestContract.ENV_NONCE, "0123456789abcdef0123456789abcdef",
            IsolatedPostgresTestContract.ENV_DATABASE, "hms_dev_test_0123456789abcdef0123456789abcdef",
            IsolatedPostgresTestContract.ENV_OID, "24576",
            IsolatedPostgresTestContract.ENV_CONFIRM, "hms_dev_test_0123456789abcdef0123456789abcdef:24576",
            IsolatedPostgresTestContract.ENV_USER, "hms_test_role",
            IsolatedPostgresTestContract.ENV_PASSWORD, "synthetic-fixture"
    );

    @Test
    void threadLocalTestEnvironmentIsScopedToCurrentThreadOnly() throws Exception {
        Map<String, String> baselineOnCaller = DatabaseSafetyValidator.currentProcessEnv();
        assertThat(baselineOnCaller).isNotNull();

        DatabaseSafetyValidator.runWithEnvironmentForTest(VALID_ISOLATED_ENV, () -> {
            assertThat(DatabaseSafetyValidator.currentProcessEnv()).isEqualTo(VALID_ISOLATED_ENV);
            Map<String, String> workerView = CompletableFuture
                    .supplyAsync(DatabaseSafetyValidator::currentProcessEnv)
                    .join();
            assertThat(workerView).isNotSameAs(VALID_ISOLATED_ENV);
        });

        assertThat(DatabaseSafetyValidator.currentProcessEnv()).isEqualTo(baselineOnCaller);
    }

    @Test
    void beanPostProcessorInvokesLiveAttestorBeforeEntityManagerInitializationAndFailsClosed() {
        AtomicInteger calls = new AtomicInteger();
        DatabaseSafetyBeanPostProcessor processor = new DatabaseSafetyBeanPostProcessor(
                () -> VALID_ISOLATED_ENV,
                (ds, contract) -> {
                    calls.incrementAndGet();
                    throw new DatabaseSafetyException("Wrong OID or nonce in live attestation");
                });

        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl("jdbc:postgresql://127.0.0.1:55434/hms_dev_test_0123456789abcdef0123456789abcdef");

        LocalContainerEntityManagerFactoryBean emf = new LocalContainerEntityManagerFactoryBean();
        emf.setDataSource(ds);

        assertThatThrownBy(() -> processor.postProcessBeforeInitialization(emf, "entityManagerFactory"))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("Wrong OID or nonce");
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void verifyLiveConnectionRejectsMismatchedOidOrNonceOnMockedJdbcTarget() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet identityRs = mock(ResultSet.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(identityRs);
        when(identityRs.next()).thenReturn(true, false);
        when(identityRs.getString(1)).thenReturn("hms_dev_test_0123456789abcdef0123456789abcdef");
        when(identityRs.getLong(2)).thenReturn(99999L); // mismatched OID!
        when(identityRs.getString(3)).thenReturn("hms_test_role");
        when(identityRs.getString(4)).thenReturn("hms_test_role");
        when(identityRs.getString(5)).thenReturn("127.0.0.1");
        when(identityRs.getInt(6)).thenReturn(55434);
        when(identityRs.getInt(7)).thenReturn(180001);
        when(identityRs.getString(8)).thenReturn("on");

        assertThatThrownBy(() -> IsolatedPostgresTestContract.verifyLiveConnection(
                dataSource,
                "hms_dev_test_0123456789abcdef0123456789abcdef",
                24576L,
                "hms_test_role",
                55434,
                true,
                "0123456789abcdef0123456789abcdef"))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining("identity did not match");
    }
}
