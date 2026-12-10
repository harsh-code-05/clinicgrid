package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.config.safety.DatabaseSafetyException;
import com.harsh.hospitalmanagement.config.safety.JdbcTls;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DatabaseIdentityWritesTest {

    @TempDir
    Path directory;

    @Test
    void provisionAdminUsesVerifiedTlsAndStripsQueryOverrides() throws Exception {
        Path ca = Files.createFile(directory.resolve("neon-ca.pem"));
        var environment = new MockEnvironment()
                .withProperty("spring.datasource.url",
                        "  jdbc:postgresql://ep-fixture.invalid:5432/clinicgrid_fixture?sslmode=verify-full&sslrootcert=/wrong  ")
                .withProperty(JdbcTls.CA_FILE, ca.toString())
                .withProperty("HMS_IDENTITY_PROVISIONER_PASSWORD", "fixture-provisioner-secret");
        environment.setActiveProfiles("prod");

        var capturedUrl = new AtomicReference<String>();
        var capturedProps = new AtomicReference<Properties>();
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getObject(1, Long.class)).thenReturn(42L);

        var writes = new DatabaseIdentityWrites(environment, (url, props) -> {
            capturedUrl.set(url);
            capturedProps.set(props);
            return connection;
        });

        Long adminId = writes.provisionAdmin("admin@clinicgrid.invalid", "$2a$10$hash", "fail");

        assertThat(adminId).isEqualTo(42L);
        assertThat(capturedUrl.get()).isEqualTo("jdbc:postgresql://ep-fixture.invalid:5432/clinicgrid_fixture");
        assertThat(capturedProps.get())
                .containsEntry("user", "hms_identity_provisioner")
                .containsEntry("password", "fixture-provisioner-secret")
                .containsEntry("sslmode", "verify-full")
                .containsEntry("sslrootcert", ca.toString())
                .containsEntry("gssEncMode", "disable")
                .containsEntry("connectTimeout", "5")
                .containsEntry("socketTimeout", "10");
    }

    @Test
    void workflowLoginUsesVerifiedTlsAndEnforcesEndpointTrustProperties() throws Exception {
        Path ca = Files.createFile(directory.resolve("neon-ca.pem"));
        var environment = new MockEnvironment()
                .withProperty("spring.datasource.url",
                        "jdbc:postgresql://ep-fixture.invalid:5432/clinicgrid_fixture?sslmode=verify-full")
                .withProperty(JdbcTls.CA_FILE, ca.toString())
                .withProperty("HMS_IDENTITY_WORKFLOW_PASSWORD", "fixture-workflow-secret");
        environment.setActiveProfiles("prod");

        var capturedUrl = new AtomicReference<String>();
        var capturedProps = new AtomicReference<Properties>();
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        var writes = new DatabaseIdentityWrites(environment, (url, props) -> {
            capturedUrl.set(url);
            capturedProps.set(props);
            return connection;
        });

        User doctor = new User();
        doctor.setId(99L);
        doctor.setEmail("doctor@clinicgrid.invalid");
        doctor.setPassword("$2a$10$hash");
        doctor.setRole(Role.DOCTOR);

        EntityManager entityManager = mock(EntityManager.class);
        Query nativeQuery = mock(Query.class);
        when(entityManager.createNativeQuery(anyString())).thenReturn(nativeQuery);
        when(nativeQuery.getSingleResult()).thenReturn(new Object[]{"123", 456, new byte[]{1, 2, 3}}, 99L);
        when(entityManager.find(User.class, 99L)).thenReturn(doctor);
        ReflectionTestUtils.setField(writes, "entityManager", entityManager);

        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        try {
            User saved = writes.registerDoctor(doctor, 7L, () -> {});
            assertThat(saved).isSameAs(doctor);
        } finally {
            TransactionSynchronizationManager.clear();
        }

        assertThat(capturedUrl.get()).isEqualTo("jdbc:postgresql://ep-fixture.invalid:5432/clinicgrid_fixture");
        assertThat(capturedProps.get())
                .containsEntry("user", "hms_identity_workflow")
                .containsEntry("password", "fixture-workflow-secret")
                .containsEntry("sslmode", "verify-full")
                .containsEntry("sslrootcert", ca.toString())
                .containsEntry("gssEncMode", "disable");
    }

    @Test
    void provisionAdminFailsClosedOnMissingCaFileEmbeddedCredentialsAndInsecureUrl() throws Exception {
        Path ca = Files.createFile(directory.resolve("neon-ca.pem"));
        var dialed = new AtomicBoolean(false);
        DatabaseIdentityWrites.ConnectionFactory failIfCalled = (url, props) -> {
            dialed.set(true);
            throw new AssertionError("Should fail closed before opening JDBC connection");
        };

        // 1. Missing password
        var missingPw = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:postgresql://ep-fixture.invalid:5432/clinicgrid_fixture?sslmode=verify-full")
                .withProperty(JdbcTls.CA_FILE, ca.toString());
        missingPw.setActiveProfiles("prod");
        assertThatThrownBy(() -> new DatabaseIdentityWrites(missingPw, failIfCalled)
                .provisionAdmin("admin@clinicgrid.invalid", "$2a$10$hash", "fail"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HMS_IDENTITY_PROVISIONER_PASSWORD");

        // 2. Missing HMS_JDBC_CA_FILE
        var missingCa = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:postgresql://ep-fixture.invalid:5432/clinicgrid_fixture?sslmode=verify-full")
                .withProperty("HMS_IDENTITY_PROVISIONER_PASSWORD", "fixture-secret");
        missingCa.setActiveProfiles("prod");
        assertThatThrownBy(() -> new DatabaseIdentityWrites(missingCa, failIfCalled)
                .provisionAdmin("admin@clinicgrid.invalid", "$2a$10$hash", "fail"))
                .isInstanceOf(DatabaseSafetyException.class)
                .hasMessageContaining(JdbcTls.CA_FILE);

        // 3. Embedded credentials in JDBC authority
        var embeddedCreds = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:postgresql://user@ep-fixture.invalid:5432/clinicgrid_fixture?sslmode=verify-full")
                .withProperty(JdbcTls.CA_FILE, ca.toString())
                .withProperty("HMS_IDENTITY_PROVISIONER_PASSWORD", "fixture-secret");
        embeddedCreds.setActiveProfiles("prod");
        assertThatThrownBy(() -> new DatabaseIdentityWrites(embeddedCreds, failIfCalled)
                .provisionAdmin("admin@clinicgrid.invalid", "$2a$10$hash", "fail"))
                .isInstanceOf(RuntimeException.class);

        // 4. Loopback URL rejected in prod
        var loopbackProd = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:postgresql://127.0.0.1:5432/clinicgrid_fixture?sslmode=verify-full")
                .withProperty(JdbcTls.CA_FILE, ca.toString())
                .withProperty("HMS_IDENTITY_PROVISIONER_PASSWORD", "fixture-secret");
        loopbackProd.setActiveProfiles("prod");
        assertThatThrownBy(() -> new DatabaseIdentityWrites(loopbackProd, failIfCalled)
                .provisionAdmin("admin@clinicgrid.invalid", "$2a$10$hash", "fail"))
                .isInstanceOf(DatabaseSafetyException.class);

        assertThat(dialed).isFalse();
    }
}
