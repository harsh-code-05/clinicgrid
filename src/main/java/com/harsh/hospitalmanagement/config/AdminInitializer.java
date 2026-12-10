package com.harsh.hospitalmanagement.config;

/**
 * Retired automatic admin bootstrap runner.
 * <p>
 * Intentionally not registered as a Spring bean or {@code CommandLineRunner} so normal
 * web startup never reads {@code ADMIN_EMAIL} / {@code ADMIN_PASSWORD} or mutates {@code users}.
 * Explicit, separately authorized one-shot admin provisioning lives in
 * {@link OneShotProvisioningRunner}.
 */
public final class AdminInitializer {

    private AdminInitializer() {
    }
}
