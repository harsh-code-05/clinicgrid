package com.harsh.hospitalmanagement.config;

import com.harsh.hospitalmanagement.config.safety.DatabaseSafetyValidator;
import com.harsh.hospitalmanagement.config.safety.ReleaseAttestationGate;
import com.harsh.hospitalmanagement.config.safety.StartupSafetyPolicy;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.service.DatabaseIdentityWrites;
import com.harsh.hospitalmanagement.service.SpecializationCatalogService;
import com.harsh.hospitalmanagement.service.TextInputSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnNotWebApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Optional;

/**
 * Explicit one-shot provisioning CLI runner active strictly in non-web mode
 * ({@code --spring.main.web-application-type=none}) when {@code hms.provisioning.task}
 * selects an explicit provisioning operation.
 */
@Component
@ConditionalOnNotWebApplication
@Conditional(OneShotProvisioningRunner.ExplicitProvisioningTaskCondition.class)
public class OneShotProvisioningRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(OneShotProvisioningRunner.class);
    private static final int MIN_AUTH_TOKEN_LENGTH = 32;
    private static final int MIN_AUTH_TOKEN_DISTINCT_CHARS = 8;
    private static final int MIN_ADMIN_PASSWORD_LENGTH = 8;

    private final ConfigurableApplicationContext applicationContext;
    private final Environment environment;
    private final SpecializationCatalogService catalogService;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final PlatformTransactionManager transactionManager;
    @Autowired(required = false)
    private DatabaseIdentityWrites identityWrites;

    @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
    @Autowired
    public OneShotProvisioningRunner(
            ConfigurableApplicationContext applicationContext,
            Environment environment,
            SpecializationCatalogService catalogService,
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            Optional<PlatformTransactionManager> transactionManager,
            Optional<ReleaseAttestationGate> releaseAttestationGate) {
        this.applicationContext = applicationContext;
        this.environment = environment;
        this.catalogService = catalogService;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.transactionManager = transactionManager.orElse(null);
    }

    @Override
    public void run(ApplicationArguments args) {
        if (StartupSafetyPolicy.isWebContext(applicationContext)) {
            throw new IllegalStateException("OneShotProvisioningRunner cannot run inside a web context");
        }
        StartupSafetyPolicy.validateContext(applicationContext);

        String task = StartupSafetyPolicy.resolveProvisioningTask(environment);
        switch (task) {
            case StartupSafetyPolicy.TASK_SPECIALIZATIONS -> runSpecializationsProvisioning();
            case StartupSafetyPolicy.TASK_CLEANUP_PLACEHOLDERS -> runPlaceholderCleanup();
            case StartupSafetyPolicy.TASK_ADMIN -> runAdminProvisioning();
            case StartupSafetyPolicy.TASK_NONE -> log.debug("No provisioning task selected");
            default -> throw new IllegalStateException("Unsupported provisioning task: " + task);
        }
    }

    private void runSpecializationsProvisioning() {
        boolean enabled = StartupSafetyPolicy.parseStrictBoolean(
                environment, StartupSafetyPolicy.PROP_SPEC_PROVISIONING_ENABLED, false);
        if (!enabled) {
            throw new IllegalStateException(
                    "Specialization provisioning requires " + StartupSafetyPolicy.PROP_SPEC_PROVISIONING_ENABLED + "=true");
        }
        String confirm = environment.getProperty(StartupSafetyPolicy.PROP_SPEC_PROVISIONING_CONFIRM);
        if (!StartupSafetyPolicy.CONFIRM_SEED_SPECIALTIES.equals(confirm)) {
            throw new IllegalStateException(
                    "Specialization provisioning requires explicit confirmation "
                            + StartupSafetyPolicy.PROP_SPEC_PROVISIONING_CONFIRM + "="
                            + StartupSafetyPolicy.CONFIRM_SEED_SPECIALTIES);
        }

        SpecializationCatalogService.SeedResult result = catalogService.seedCanonicalSpecialties();
        log.info("Explicit specialization provisioning completed: inserted={}, updated={}, unchanged={}",
                result.inserted(), result.updated(), result.unchanged());
    }

    private void runPlaceholderCleanup() {
        String confirm = environment.getProperty(StartupSafetyPolicy.PROP_SPEC_REMAP_CONFIRM);
        if (!StartupSafetyPolicy.CONFIRM_REMAP_PLACEHOLDERS.equals(confirm)) {
            throw new IllegalStateException(
                    "Placeholder cleanup requires explicit confirmation "
                            + StartupSafetyPolicy.PROP_SPEC_REMAP_CONFIRM + "="
                            + StartupSafetyPolicy.CONFIRM_REMAP_PLACEHOLDERS);
        }

        int remapped = catalogService.cleanupLegacyPlaceholders();
        log.info("Explicit placeholder specialization cleanup completed: remappedAndDeleted={}", remapped);
    }

    private void runAdminProvisioning() {
        boolean enabled = StartupSafetyPolicy.parseStrictBoolean(
                environment, StartupSafetyPolicy.PROP_ADMIN_PROVISIONING_ENABLED, false);
        if (!enabled) {
            throw new IllegalStateException(
                    "Admin provisioning requires " + StartupSafetyPolicy.PROP_ADMIN_PROVISIONING_ENABLED + "=true");
        }

        String authToken = DatabaseSafetyValidator.resolveProcessEnv(
                environment, StartupSafetyPolicy.PROVISION_AUTH_TOKEN_ENV);
        validateAuthorizationToken(authToken);

        String rawEmail = DatabaseSafetyValidator.resolveProcessEnv(
                environment, StartupSafetyPolicy.PROVISION_ADMIN_EMAIL_ENV);
        String rawPassword = DatabaseSafetyValidator.resolveProcessEnv(
                environment, StartupSafetyPolicy.PROVISION_ADMIN_PASSWORD_ENV);
        String confirm = DatabaseSafetyValidator.resolveProcessEnv(
                environment, StartupSafetyPolicy.PROVISION_CONFIRM_ENV);

        String trimmedEmail = TextInputSanitizer.requireBoundedText(rawEmail, 255, "Admin email");
        String normalizedEmail = trimmedEmail.toLowerCase(Locale.ROOT);
        validateEmailFormat(normalizedEmail);

        validateAdminPassword(rawPassword);
        validateAdminConfirmation(confirm, normalizedEmail);

        String ifExistsPolicy = StartupSafetyPolicy.resolveAdminIfExistsPolicy(environment);
        if (identityWrites != null) {
            Long adminId = identityWrites.provisionAdmin(normalizedEmail, passwordEncoder.encode(rawPassword), ifExistsPolicy);
            if (adminId == null) {
                log.info("Explicit admin provisioning skipped: target ADMIN account already exists");
            } else {
                log.info("Explicit admin provisioning completed: created=true, userId={}, role=ADMIN", adminId);
            }
        } else if (transactionManager != null) {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            tx.executeWithoutResult(status ->
                    provisionAdminTransactional(trimmedEmail, normalizedEmail, rawPassword, ifExistsPolicy));
        } else {
            provisionAdminTransactional(trimmedEmail, normalizedEmail, rawPassword, ifExistsPolicy);
        }
    }

    private void provisionAdminTransactional(
            String trimmedEmail,
            String normalizedEmail,
            String rawPassword,
            String ifExistsPolicy) {
        Optional<User> existingOpt = userRepository.findByEmail(trimmedEmail)
                .or(() -> userRepository.findByEmailIgnoreCase(normalizedEmail));
        if (existingOpt.isPresent()) {
            User existing = existingOpt.get();
            if (existing.getRole() != Role.ADMIN) {
                throw new IllegalStateException(
                        "Refusing admin provisioning: an existing non-ADMIN account already owns the target email");
            }
            if (StartupSafetyPolicy.ADMIN_IF_EXISTS_FAIL.equals(ifExistsPolicy)) {
                throw new IllegalStateException("Admin provisioning failed: target ADMIN account already exists");
            }
            log.info("Explicit admin provisioning skipped: target ADMIN account already exists (userId={})",
                    existing.getId());
            return;
        }

        User admin = new User();
        admin.setEmail(normalizedEmail);
        admin.setPassword(passwordEncoder.encode(rawPassword));
        admin.setRole(Role.ADMIN);
        User saved = userRepository.save(admin);
        log.info("Explicit admin provisioning completed: created=true, userId={}, role=ADMIN", saved.getId());
    }

    private static void validateAuthorizationToken(String authToken) {
        if (authToken == null || authToken.isBlank()) {
            throw new IllegalStateException(
                    "Admin provisioning requires non-blank " + StartupSafetyPolicy.PROVISION_AUTH_TOKEN_ENV);
        }
        String trimmed = authToken.trim();
        if (trimmed.length() < MIN_AUTH_TOKEN_LENGTH
                || GoogleOAuthConfiguration.isDummyOrPlaceholder(trimmed)
                || trimmed.chars().anyMatch(Character::isWhitespace)
                || trimmed.chars().distinct().count() < MIN_AUTH_TOKEN_DISTINCT_CHARS) {
            throw new IllegalStateException(
                    StartupSafetyPolicy.PROVISION_AUTH_TOKEN_ENV
                            + " must be a non-placeholder secret token of at least 32 non-whitespace characters");
        }
    }

    private static void validateEmailFormat(String normalizedEmail) {
        int atIdx = normalizedEmail.indexOf('@');
        if (atIdx <= 0
                || atIdx != normalizedEmail.lastIndexOf('@')
                || atIdx >= normalizedEmail.length() - 1
                || normalizedEmail.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("Valid admin email is required");
        }
    }

    private static void validateAdminPassword(String rawPassword) {
        TextInputSanitizer.requireValidBcryptPassword(rawPassword);
        if (rawPassword.length() < MIN_ADMIN_PASSWORD_LENGTH
                || GoogleOAuthConfiguration.isDummyOrPlaceholder(rawPassword)) {
            throw new IllegalArgumentException(
                    "Admin password must be at least 8 non-placeholder characters and at most 72 UTF-8 bytes");
        }
    }

    private static void validateAdminConfirmation(String confirm, String normalizedEmail) {
        if (confirm == null || confirm.isBlank()) {
            throw new IllegalStateException(
                    "Admin provisioning requires " + StartupSafetyPolicy.PROVISION_CONFIRM_ENV);
        }
        byte[] expected = ("CREATE_ADMIN:" + normalizedEmail).getBytes(StandardCharsets.UTF_8);
        byte[] actual = confirm.trim().getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new IllegalStateException(
                    StartupSafetyPolicy.PROVISION_CONFIRM_ENV
                            + " must exactly match CREATE_ADMIN:<lowercase-email>");
        }
    }

    static final class ExplicitProvisioningTaskCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return StartupSafetyPolicy.isProvisioningRun(context.getEnvironment());
        }
    }
}
