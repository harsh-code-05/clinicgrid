package com.harsh.hospitalmanagement.config;

import com.harsh.hospitalmanagement.service.SpecializationCatalogService;

import java.util.List;

/**
 * Retired startup specialization runner.
 * <p>
 * Intentionally not registered as a Spring bean or {@code CommandLineRunner} so normal
 * application startup never performs automatic database mutations on {@code specializations},
 * {@code doctors}, or {@code doctor_applications}. Read-only startup checks live in
 * {@link StartupCatalogVerificationGate}, and explicit provisioning lives in
 * {@link SpecializationCatalogService} / {@link OneShotProvisioningRunner}.
 */
public final class SpecializationInitializer {

    public static final List<SpecializationCatalogService.CanonicalSpecialty> CANONICAL_SPECIALTIES =
            SpecializationCatalogService.CANONICAL_SPECIALTIES;

    private SpecializationInitializer() {
    }
}
