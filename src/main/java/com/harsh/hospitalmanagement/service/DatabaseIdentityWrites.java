package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.config.safety.DatabaseSafetyValidator;
import com.harsh.hospitalmanagement.config.safety.JdbcTls;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.support.SQLStateSQLExceptionTranslator;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Optional;
import java.util.Properties;

@Component
@Conditional(DatabaseIdentityWrites.Enabled.class)
public class DatabaseIdentityWrites {

    private static final String WORKFLOW_LOGIN = "hms_identity_workflow";
    private static final String PROVISIONING_LOGIN = "hms_identity_provisioner";

    private final Environment environment;
    private final ConnectionFactory connections;
    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    public DatabaseIdentityWrites(Environment environment) {
        this(environment, DriverManager::getConnection);
    }

    DatabaseIdentityWrites(Environment environment, ConnectionFactory connections) {
        this.environment = environment;
        this.connections = connections;
    }

    public User registerPatient(User user) {
        if (user.getGoogleId() != null) {
            authorize("register_google", null, null, user.getEmail(), user.getGoogleId());
        }
        return createdUser("select clinicgrid_identity.register_patient(?1, ?2, ?3)",
                user.getEmail(), user.getPassword(), user.getGoogleId());
    }

    public User registerDoctor(User user, Long administratorId, Runnable checkSession) {
        authorize("create_doctor", administratorId, null, user.getEmail(), user.getPassword());
        if (checkSession != null) {
            checkSession.run();
        }
        return createdUser("select clinicgrid_identity.create_doctor(?1, ?2, ?3)",
                administratorId, user.getEmail(), user.getPassword());
    }

    public void changeApplicantRole(long applicationId, long administratorId, User applicant, Role role,
                                    Runnable checkSession) {
        String decision = switch (role) {
            case DOCTOR -> "approve";
            case PATIENT -> "reject";
            case ADMIN -> throw new IllegalArgumentException("Invalid role for a doctor application decision");
        };
        authorize("doctor_decision", administratorId, applicationId, decision, applicant.getId().toString());
        checkSession.run();
        Object updated = query("select clinicgrid_identity.decide_doctor_role(?1, ?2, ?3, ?4)",
                applicationId, administratorId, applicant.getId(), decision);
        if (!applicant.getId().equals(updated)) {
            throw new IllegalStateException("Doctor application identity changed");
        }
        entityManager.refresh(applicant);
    }

    public Optional<User> lockUser(long id, boolean exclusive) {
        requireWriteTransaction();
        Object locked = query("select clinicgrid_identity.lock_user(?1, ?2)", id, exclusive);
        if (locked == null) {
            return Optional.empty();
        }
        User user = entityManager.find(User.class, id);
        entityManager.refresh(user);
        return Optional.of(user);
    }

    public User linkGoogle(User user, String email, String googleId, Runnable checkSession) {
        authorize("link_google", null, user.getId(), email, googleId);
        checkSession.run();
        query("select clinicgrid_identity.link_google(?1, ?2, ?3)", user.getId(), email, googleId);
        entityManager.refresh(user);
        return user;
    }

    public void revokePassword(User user, Runnable checkSession) {
        authorize("revoke_password", null, user.getId(), null, null);
        checkSession.run();
        query("select clinicgrid_identity.revoke_password(?1)", user.getId());
        entityManager.refresh(user);
    }

    public Long provisionAdmin(String email, String passwordHash, String ifExists) {
        return withLogin(PROVISIONING_LOGIN, "HMS_IDENTITY_PROVISIONER_PASSWORD",
                "select clinicgrid_identity.create_admin(?, ?, ?)", result ->
                        result.next() ? result.getObject(1, Long.class) : null, email, passwordHash, ifExists);
    }

    private User createdUser(String sql, Object... args) {
        requireWriteTransaction();
        Number id = (Number) query(sql, args);
        return entityManager.find(User.class, id.longValue());
    }

    private Object query(String sql, Object... args) {
        var query = entityManager.createNativeQuery(sql);
        for (int i = 0; i < args.length; i++) {
            query.setParameter(i + 1, args[i]);
        }
        return query.getSingleResult();
    }

    private void authorize(String task, Long actor, Long subject, String first, String second) {
        requireWriteTransaction();
        // PostgreSQL binds the proof to its actual backend and transaction, plus the exact typed arguments.
        Object[] scope = (Object[]) query("""
                select pg_catalog.pg_current_xact_id()::text, pg_catalog.pg_backend_pid(),
                       pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.jsonb_build_array(
                           cast(?1 as bigint), cast(?2 as bigint), cast(?3 as text), cast(?4 as text))::text, 'UTF8'))
                """, actor, subject, first, second);
        withLogin(WORKFLOW_LOGIN, "HMS_IDENTITY_WORKFLOW_PASSWORD",
                "select clinicgrid_identity.authorize(cast(? as xid8), ?, ?, ?)", result -> null,
                scope[0], scope[1], task, scope[2]);
    }

    private static void requireWriteTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("Identity operations require an active write transaction");
        }
    }

    private <T> T withLogin(String username, String passwordVariable, String sql,
                            ResultReader<T> reader, Object... args) {
        String password = DatabaseSafetyValidator.resolveProcessEnv(environment, passwordVariable);
        if (password == null || password.isBlank()) {
            throw new IllegalStateException(passwordVariable + " is required for this identity operation");
        }

        String url = environment.getRequiredProperty("spring.datasource.url").trim();
        boolean production = isProduction(environment);
        DatabaseSafetyValidator.validateDataSourceUrl(url, production);
        if (!url.startsWith("jdbc:postgresql://") || url.substring("jdbc:postgresql://".length()).split("[/?]", 2)[0].contains("@")) {
            throw new IllegalStateException("The identity login requires a PostgreSQL URL with no embedded credentials");
        }
        // Keep the validated endpoint and database. The operator login uses its own credentials and TLS settings.
        String endpoint = url.split("\\?", 2)[0];
        var properties = JdbcTls.verifiedProperties(environment);
        properties.setProperty("user", username);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", "5");
        properties.setProperty("socketTimeout", "10");
        try (var connection = connections.open(endpoint, properties);
             var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            try (var result = statement.executeQuery()) {
                return reader.read(result);
            }
        } catch (SQLException ex) {
            // Omit server details that may include identity arguments or connection data.
            SQLException sanitized = new SQLException("Identity database operation failed", ex.getSQLState());
            var translated = new SQLStateSQLExceptionTranslator().translate("Identity database operation", null, sanitized);
            if (translated != null) {
                throw translated;
            }
            throw new IllegalStateException("Identity database operation failed", sanitized);
        }
    }

    private static boolean isProduction(Environment environment) {
        return Arrays.stream(environment.getActiveProfiles())
                .anyMatch(profile -> profile.equalsIgnoreCase("prod") || profile.equalsIgnoreCase("production"))
                || "production".equalsIgnoreCase(environment.getProperty("hms.database.safety.mode"));
    }

    static final class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Environment environment = context.getEnvironment();
            return isProduction(environment)
                    || environment.getProperty("hms.identity.database-boundary", Boolean.class, false);
        }
    }

    @FunctionalInterface
    interface ConnectionFactory {
        Connection open(String url, Properties properties) throws SQLException;
    }

    @FunctionalInterface
    private interface ResultReader<T> {
        T read(java.sql.ResultSet result) throws SQLException;
    }
}
