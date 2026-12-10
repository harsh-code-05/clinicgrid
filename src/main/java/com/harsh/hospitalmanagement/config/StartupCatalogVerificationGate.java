package com.harsh.hospitalmanagement.config;

import com.harsh.hospitalmanagement.config.safety.ReleaseAttestationGate;
import com.harsh.hospitalmanagement.config.safety.StartupSafetyPolicy;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.service.SpecializationCatalogService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;

/**
 * Pre-web-server-bind startup verification gate executed during singleton initialization
 * (strictly after {@link ReleaseAttestationGate} in {@code prod} and strictly before embedded
 * Tomcat begins listening on its port).
 * <p>
 * Performs strictly read-only catalog and optional admin checks in production; never writes
 * to {@code specializations}, {@code doctors}, {@code doctor_applications}, or {@code users}
 * in {@code prod}, {@code deployment}, or release-attested contexts.
 */
@Component
@Conditional(StartupCatalogVerificationGate.OrdinaryStartupCondition.class)
public class StartupCatalogVerificationGate {

    private static final Logger log = LoggerFactory.getLogger(StartupCatalogVerificationGate.class);

    private final Environment environment;
    private final SpecializationCatalogService catalogService;
    private final UserRepository userRepository;
    private final PlatformTransactionManager transactionManager;

    @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
    @Autowired
    public StartupCatalogVerificationGate(
            Environment environment,
            SpecializationCatalogService catalogService,
            UserRepository userRepository,
            Optional<PlatformTransactionManager> transactionManager,
            Optional<ReleaseAttestationGate> releaseAttestationGate) {
        this.environment = environment;
        this.catalogService = catalogService;
        this.userRepository = userRepository;
        this.transactionManager = transactionManager.orElse(null);
        // Constructor injection of Optional<ReleaseAttestationGate> guarantees ReleaseAttestationGate's
        // @PostConstruct completes before StartupCatalogVerificationGate's @PostConstruct runs in prod.
    }

    @PostConstruct
    void verifyBeforeWebServerStartup() {
        if (environment instanceof ConfigurableEnvironment configurable) {
            StartupSafetyPolicy.validateEnvironment(configurable, null);
        }

        if (!StartupSafetyPolicy.isForbidLegacyAdminEnv(environment)
                && StartupSafetyPolicy.hasLegacyAdminEnv(environment)) {
            log.warn("Legacy ADMIN_EMAIL/ADMIN_PASSWORD environment variables are present but ignored by hardened startup; remove them from the web service environment.");
        }

        if (!environment.acceptsProfiles(Profiles.of("prod", "production"))
                && !StartupSafetyPolicy.isProdOrAttestedMode(environment)
                && StartupSafetyPolicy.isDevAutoSeedSpecializations(environment)) {
            catalogService.seedCanonicalSpecialties();
        }

        String specializationsCheck = StartupSafetyPolicy.resolveSpecializationsCheck(environment);
        switch (specializationsCheck) {
            case StartupSafetyPolicy.SPEC_CHECK_VALIDATE -> catalogService.verifyCanonicalSpecialtiesPresent();
            case StartupSafetyPolicy.SPEC_CHECK_NON_EMPTY -> catalogService.verifyNonEmptyCatalog();
            case StartupSafetyPolicy.SPEC_CHECK_OFF -> log.debug("HMS startup specializations check is disabled (off)");
            default -> throw new IllegalStateException(
                    "Unsupported specializations check mode: " + specializationsCheck);
        }

        String adminCheck = StartupSafetyPolicy.resolveAdminCheck(environment);
        if (StartupSafetyPolicy.ADMIN_CHECK_REQUIRE.equals(adminCheck)) {
            boolean adminPresent = verifyAdminExistsReadOnly();
            if (!adminPresent) {
                throw new IllegalStateException(
                        "At least one ADMIN user is required before starting the application. "
                                + "Run explicit one-shot admin provisioning first.");
            }
        }
    }

    private boolean verifyAdminExistsReadOnly() {
        if (transactionManager == null) {
            return userRepository.existsByRole(Role.ADMIN);
        }
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        tx.setReadOnly(true);
        return Boolean.TRUE.equals(tx.execute(status -> userRepository.existsByRole(Role.ADMIN)));
    }

    static final class OrdinaryStartupCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !StartupSafetyPolicy.isProvisioningRun(context.getEnvironment());
        }
    }
}
