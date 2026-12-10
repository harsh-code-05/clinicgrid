package com.harsh.hospitalmanagement.config.safety;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.web.context.WebApplicationContext;

import java.util.Locale;
import java.util.Set;

/**
 * Central fail-closed policy governing startup catalog checks, explicit one-shot provisioning,
 * dev-only test seeding, and legacy bootstrap environment variables.
 */
public final class StartupSafetyPolicy {

    public static final String PROP_PROVISIONING_TASK = "hms.provisioning.task";
    public static final String PROP_SPEC_PROVISIONING_ENABLED = "hms.provisioning.specializations.enabled";
    public static final String PROP_SPEC_PROVISIONING_CONFIRM = "hms.provisioning.specializations.confirm";
    public static final String PROP_SPEC_REMAP_CONFIRM = "hms.provisioning.specializations.confirm-remap";
    public static final String PROP_ADMIN_PROVISIONING_ENABLED = "hms.provisioning.admin.enabled";
    public static final String PROP_ADMIN_IF_EXISTS = "hms.provisioning.admin.if-exists";
    public static final String PROP_STARTUP_SPEC_CHECK = "hms.startup.specializations-check";
    public static final String PROP_STARTUP_ADMIN_CHECK = "hms.startup.admin-check";
    public static final String PROP_FORBID_LEGACY_ADMIN_ENV = "hms.startup.forbid-legacy-admin-env";
    public static final String PROP_DEV_AUTO_SEED_SPEC = "hms.dev.auto-seed-specializations";

    public static final String TASK_NONE = "none";
    public static final String TASK_SPECIALIZATIONS = "specializations";
    public static final String TASK_CLEANUP_PLACEHOLDERS = "cleanup-placeholder-specializations";
    public static final String TASK_ADMIN = "admin";

    public static final String SPEC_CHECK_VALIDATE = "validate";
    public static final String SPEC_CHECK_NON_EMPTY = "non-empty";
    public static final String SPEC_CHECK_OFF = "off";

    public static final String ADMIN_CHECK_OFF = "off";
    public static final String ADMIN_CHECK_REQUIRE = "require-at-least-one";

    public static final String ADMIN_IF_EXISTS_SKIP = "skip";
    public static final String ADMIN_IF_EXISTS_FAIL = "fail";

    public static final String CONFIRM_SEED_SPECIALTIES = "SEED_CANONICAL_SPECIALTIES";
    public static final String CONFIRM_REMAP_PLACEHOLDERS = "REMAP_PLACEHOLDER_SPECIALIZATIONS";

    public static final String LEGACY_ADMIN_EMAIL_ENV = "ADMIN_EMAIL";
    public static final String LEGACY_ADMIN_PASSWORD_ENV = "ADMIN_PASSWORD";

    public static final String PROVISION_AUTH_TOKEN_ENV = "HMS_ADMIN_PROVISION_AUTH_TOKEN";
    public static final String PROVISION_CONFIRM_ENV = "HMS_ADMIN_PROVISION_CONFIRM";
    public static final String PROVISION_ADMIN_EMAIL_ENV = "HMS_PROVISION_ADMIN_EMAIL";
    public static final String PROVISION_ADMIN_PASSWORD_ENV = "HMS_PROVISION_ADMIN_PASSWORD";

    private static final String PROP_LAZY_INITIALIZATION = "spring.main.lazy-initialization";

    private static final Set<String> ALLOWED_TASKS = Set.of(
            TASK_NONE,
            TASK_SPECIALIZATIONS,
            TASK_CLEANUP_PLACEHOLDERS,
            TASK_ADMIN
    );

    private static final Set<String> ALLOWED_SPEC_CHECKS = Set.of(
            SPEC_CHECK_VALIDATE,
            SPEC_CHECK_NON_EMPTY,
            SPEC_CHECK_OFF
    );

    private static final Set<String> ALLOWED_ADMIN_CHECKS = Set.of(
            ADMIN_CHECK_OFF,
            ADMIN_CHECK_REQUIRE
    );

    private static final Set<String> ALLOWED_ADMIN_IF_EXISTS = Set.of(
            ADMIN_IF_EXISTS_SKIP,
            ADMIN_IF_EXISTS_FAIL
    );

    private StartupSafetyPolicy() {
    }

    public static boolean isDeploymentMode(Environment environment) {
        if (environment == null) {
            return false;
        }
        String raw = environment.getProperty("hms.deployment.mode", "local");
        String trimmed = raw != null ? raw.trim() : "local";
        return "deployment".equalsIgnoreCase(trimmed) || Boolean.parseBoolean(trimmed);
    }

    public static boolean isAttestationRequired(Environment environment) {
        if (environment == null) {
            return false;
        }
        return isDeploymentMode(environment)
                || Boolean.parseBoolean(environment.getProperty("hms.release-attestation.required", "false").trim());
    }

    public static boolean isProdOrAttestedMode(Environment environment) {
        if (environment == null) {
            return false;
        }
        if (environment.acceptsProfiles(Profiles.of("prod", "production"))) {
            return true;
        }
        if ("production".equalsIgnoreCase(trimOrEmpty(environment.getProperty("hms.database.safety.mode")))) {
            return true;
        }
        return isAttestationRequired(environment);
    }

    public static WebApplicationType resolveEffectiveWebApplicationType(
            Environment environment,
            SpringApplication application) {
        if (environment != null) {
            String configured = environment.getProperty("spring.main.web-application-type");
            if (configured != null && !configured.isBlank()) {
                String normalized = configured.trim().toLowerCase(Locale.ROOT);
                return switch (normalized) {
                    case "none" -> WebApplicationType.NONE;
                    case "servlet" -> WebApplicationType.SERVLET;
                    case "reactive" -> WebApplicationType.REACTIVE;
                    default -> throw new IllegalStateException(
                            "Invalid spring.main.web-application-type value: " + configured);
                };
            }
        }
        return application != null ? application.getWebApplicationType() : WebApplicationType.SERVLET;
    }

    public static boolean isWebContext(ApplicationContext context) {
        return context instanceof WebServerApplicationContext || context instanceof WebApplicationContext;
    }

    public static String resolveProvisioningTask(Environment environment) {
        return resolveEnumOption(environment, PROP_PROVISIONING_TASK, TASK_NONE, ALLOWED_TASKS);
    }

    public static String resolveSpecializationsCheck(Environment environment) {
        return resolveEnumOption(environment, PROP_STARTUP_SPEC_CHECK, SPEC_CHECK_OFF, ALLOWED_SPEC_CHECKS);
    }

    public static String resolveAdminCheck(Environment environment) {
        return resolveEnumOption(environment, PROP_STARTUP_ADMIN_CHECK, ADMIN_CHECK_OFF, ALLOWED_ADMIN_CHECKS);
    }

    public static String resolveAdminIfExistsPolicy(Environment environment) {
        return resolveEnumOption(environment, PROP_ADMIN_IF_EXISTS, ADMIN_IF_EXISTS_SKIP, ALLOWED_ADMIN_IF_EXISTS);
    }

    public static boolean isProvisioningRun(Environment environment) {
        return environment != null && !TASK_NONE.equals(resolveProvisioningTask(environment));
    }

    public static boolean isDevAutoSeedSpecializations(Environment environment) {
        return parseStrictBoolean(environment, PROP_DEV_AUTO_SEED_SPEC, false);
    }

    public static boolean isForbidLegacyAdminEnv(Environment environment) {
        return parseStrictBoolean(environment, PROP_FORBID_LEGACY_ADMIN_ENV, false);
    }

    public static boolean hasLegacyAdminEnv(Environment environment) {
        String email = DatabaseSafetyValidator.resolveProcessEnv(environment, LEGACY_ADMIN_EMAIL_ENV);
        String password = DatabaseSafetyValidator.resolveProcessEnv(environment, LEGACY_ADMIN_PASSWORD_ENV);
        return (email != null && !email.isBlank()) || (password != null && !password.isBlank());
    }

    public static void validateEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (environment == null) {
            return;
        }
        WebApplicationType effectiveWebType = resolveEffectiveWebApplicationType(environment, application);
        validateCommon(environment, effectiveWebType != WebApplicationType.NONE);
    }

    public static void validateContext(ConfigurableApplicationContext context) {
        if (context == null) {
            return;
        }
        Environment environment = context.getEnvironment();
        boolean isWeb = isWebContext(context)
                || resolveEffectiveWebApplicationType(environment, null) != WebApplicationType.NONE;
        validateCommon(environment, isWeb);
    }

    private static void validateCommon(Environment environment, boolean isWebRuntime) {
        validateAttestationStartup(environment);
        String task = resolveProvisioningTask(environment);
        resolveSpecializationsCheck(environment);
        resolveAdminCheck(environment);
        resolveAdminIfExistsPolicy(environment);

        boolean specEnabled = parseStrictBoolean(environment, PROP_SPEC_PROVISIONING_ENABLED, false);
        boolean adminEnabled = parseStrictBoolean(environment, PROP_ADMIN_PROVISIONING_ENABLED, false);
        boolean devAutoSeed = isDevAutoSeedSpecializations(environment);
        boolean forbidLegacyAdmin = isForbidLegacyAdminEnv(environment);
        boolean hasTask = !TASK_NONE.equals(task);

        if (isWebRuntime && (hasTask || specEnabled || adminEnabled)) {
            throw new IllegalStateException(
                    "Explicit provisioning modes cannot be enabled during web server startup "
                            + "(requires spring.main.web-application-type=none)");
        }
        if (specEnabled && !TASK_SPECIALIZATIONS.equals(task)) {
            throw new IllegalStateException(
                    PROP_SPEC_PROVISIONING_ENABLED + "=true requires " + PROP_PROVISIONING_TASK + "=" + TASK_SPECIALIZATIONS);
        }
        if (adminEnabled && !TASK_ADMIN.equals(task)) {
            throw new IllegalStateException(
                    PROP_ADMIN_PROVISIONING_ENABLED + "=true requires " + PROP_PROVISIONING_TASK + "=" + TASK_ADMIN);
        }
        if (devAutoSeed && isProdOrAttestedMode(environment)) {
            throw new IllegalStateException(
                    PROP_DEV_AUTO_SEED_SPEC + " is strictly forbidden in prod, deployment, or release-attested mode");
        }
        if (forbidLegacyAdmin && hasLegacyAdminEnv(environment)) {
            throw new IllegalStateException(
                    "Legacy ADMIN_EMAIL/ADMIN_PASSWORD environment variables are forbidden when "
                            + PROP_FORBID_LEGACY_ADMIN_ENV + "=true; remove them from the environment");
        }
    }

    private static void validateAttestationStartup(Environment environment) {
        if (!environment.acceptsProfiles(Profiles.of("prod"))) {
            if (isAttestationRequired(environment)) {
                throw new IllegalStateException("Release attestation requires the prod profile and eager bean initialization");
            }
            return;
        }

        // Resolve the same effective property as SpringApplication, including relaxed names and source precedence.
        String configured = Binder.get(environment).bind(PROP_LAZY_INITIALIZATION, String.class).orElse(null);
        if (configured != null && !"false".equalsIgnoreCase(configured.trim())) {
            throw new IllegalStateException(
                    "Release attestation requires eager bean initialization: " + PROP_LAZY_INITIALIZATION
                            + " must be false or unset");
        }
    }

    public static boolean parseStrictBoolean(Environment environment, String propertyName, boolean defaultValue) {
        if (environment == null) {
            return defaultValue;
        }
        String raw = environment.getProperty(propertyName);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(normalized)) {
            return true;
        }
        if ("false".equals(normalized)) {
            return false;
        }
        throw new IllegalStateException("Invalid boolean value for " + propertyName + ": " + raw);
    }

    private static String resolveEnumOption(
            Environment environment,
            String propertyName,
            String defaultValue,
            Set<String> allowedValues) {
        if (environment == null) {
            return defaultValue;
        }
        String raw = environment.getProperty(propertyName);
        if (raw == null) {
            return defaultValue;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw new IllegalStateException("Property " + propertyName + " cannot be blank");
        }
        if (!allowedValues.contains(normalized)) {
            throw new IllegalStateException(
                    "Invalid value '" + raw + "' for " + propertyName + "; allowed values: " + allowedValues);
        }
        return normalized;
    }

    private static String trimOrEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
