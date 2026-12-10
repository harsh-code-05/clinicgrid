package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Manages read-only verification and explicit out-of-band provisioning of the canonical
 * medical specialization catalog. Never executes writes automatically on production web startup.
 */
@Service
public class SpecializationCatalogService {

    private static final Logger log = LoggerFactory.getLogger(SpecializationCatalogService.class);

    public record CanonicalSpecialty(String name, String description) {
    }

    public record SeedResult(int inserted, int updated, int unchanged) {
    }

    public static final List<CanonicalSpecialty> CANONICAL_SPECIALTIES = List.of(
            new CanonicalSpecialty("Cardiology", "Comprehensive cardiovascular care for heart health, hypertension, arrhythmias, and coronary conditions."),
            new CanonicalSpecialty("Neurology", "Advanced diagnosis and treatment of brain, spinal cord, and nervous system disorders."),
            new CanonicalSpecialty("Orthopedics", "Expert care for musculoskeletal system, joint replacements, fractures, and sports injuries."),
            new CanonicalSpecialty("Dermatology", "Clinical and cosmetic care for skin, hair, and nail conditions, allergies, and lesions."),
            new CanonicalSpecialty("Pediatrics", "Specialized, compassionate medical care for infants, children, and adolescents."),
            new CanonicalSpecialty("Gynecology", "Comprehensive women's reproductive health, obstetrics, and preventive gynecological care."),
            new CanonicalSpecialty("General Medicine", "Primary healthcare, preventive medicine, chronic illness management, and diagnostic evaluations."),
            new CanonicalSpecialty("Ophthalmology", "Complete eye care, vision examinations, corrective treatments, and ocular surgery."),
            new CanonicalSpecialty("ENT (Otolaryngology)", "Specialized care for ear, nose, throat, sinuses, head, and neck conditions."),
            new CanonicalSpecialty("Psychiatry", "Mental health assessment, psychotherapy, behavioral medicine, and psychiatric care."),
            new CanonicalSpecialty("Gastroenterology", "Diagnosis and treatment of digestive tract, stomach, liver, pancreas, and intestinal diseases."),
            new CanonicalSpecialty("Endocrinology", "Specialized hormone, diabetes, thyroid, metabolism, and endocrine gland management."),
            new CanonicalSpecialty("Urology", "Comprehensive care for urinary tract, bladder, kidneys, and male reproductive health."),
            new CanonicalSpecialty("Pulmonology", "Expert respiratory care for lungs, asthma, COPD, chronic cough, and breathing disorders."),
            new CanonicalSpecialty("Nephrology", "Specialized kidney health, chronic kidney disease, dialysis, and electrolyte disorder management."),
            new CanonicalSpecialty("Oncology", "Comprehensive multidisciplinary cancer care, oncology consultations, and treatment therapies.")
    );

    private final SpecializationRepository specializationRepository;
    private final JdbcTemplate jdbcTemplate;

    public SpecializationCatalogService(SpecializationRepository specializationRepository) {
        this(specializationRepository, null);
    }

    @Autowired
    public SpecializationCatalogService(
            SpecializationRepository specializationRepository,
            @Autowired(required = false) JdbcTemplate jdbcTemplate) {
        this.specializationRepository = specializationRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Strictly read-only verification that all 16 canonical specialties exist in the catalog.
     * Logs a non-mutating warning if legacy placeholder rows exist without modifying any data.
     */
    @Transactional(readOnly = true)
    public void verifyCanonicalSpecialtiesPresent() {
        List<Specialization> all = specializationRepository.findAll();
        Set<String> presentNames = new HashSet<>();
        int placeholderCount = 0;
        for (Specialization entry : all) {
            if (entry.getName() != null) {
                presentNames.add(entry.getName().trim().toLowerCase(Locale.ROOT));
            }
            if (SpecializationService.isPlaceholder(entry.getName())) {
                placeholderCount++;
            }
        }

        List<String> missing = new ArrayList<>();
        for (CanonicalSpecialty canonical : CANONICAL_SPECIALTIES) {
            if (!presentNames.contains(canonical.name().trim().toLowerCase(Locale.ROOT))) {
                missing.add(canonical.name());
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                    "Canonical specializations catalog is incomplete (missing " + missing.size()
                            + ": " + String.join(", ", missing)
                            + "). Run explicit specialization provisioning before starting the application.");
        }
        if (placeholderCount > 0) {
            log.warn("HMS Specialization Catalog check: detected {} legacy placeholder record(s); leaving database unmodified during startup.",
                    placeholderCount);
        }
    }

    /**
     * Strictly read-only check that at least one non-placeholder specialization exists.
     */
    @Transactional(readOnly = true)
    public void verifyNonEmptyCatalog() {
        boolean hasActive = specializationRepository.findAll().stream()
                .anyMatch(s -> !SpecializationService.isPlaceholder(s.getName()));
        if (!hasActive) {
            throw new IllegalStateException(
                    "Specializations catalog contains no active specialties. Run explicit specialization provisioning before starting the application.");
        }
    }

    /**
     * Explicitly seeds canonical medical specialties idempotently without modifying or deleting
     * existing placeholder records or doctor foreign keys.
     */
    @Transactional
    public SeedResult seedCanonicalSpecialties() {
        int inserted = 0;
        int updated = 0;
        int unchanged = 0;

        for (CanonicalSpecialty spec : CANONICAL_SPECIALTIES) {
            Specialization existing = specializationRepository.findByNameIgnoreCase(spec.name()).orElse(null);
            if (existing == null) {
                Specialization created = new Specialization();
                created.setName(spec.name());
                created.setDescription(spec.description());
                specializationRepository.save(created);
                inserted++;
                log.info("HMS Specialization Catalog: registered canonical specialty '{}'", spec.name());
            } else if (existing.getDescription() == null
                    || existing.getDescription().isBlank()
                    || existing.getDescription().startsWith("Specialization for")) {
                existing.setDescription(spec.description());
                specializationRepository.save(existing);
                updated++;
            } else {
                unchanged++;
            }
        }
        return new SeedResult(inserted, updated, unchanged);
    }

    /**
     * Explicitly remaps doctors and doctor applications away from legacy placeholder specialties
     * onto a canonical fallback and deletes the placeholder rows. Must only be invoked by an
     * explicit maintenance task, never during application startup or routine catalog seeding.
     */
    @Transactional
    public int cleanupLegacyPlaceholders() {
        if (jdbcTemplate == null) {
            throw new IllegalStateException("JdbcTemplate is required for placeholder specialization cleanup");
        }
        Specialization defaultFallback = specializationRepository.findByNameIgnoreCase("General Medicine")
                .or(() -> specializationRepository.findByNameIgnoreCase("Cardiology"))
                .orElseThrow(() -> new IllegalStateException(
                        "Cannot remap legacy placeholders without 'General Medicine' or 'Cardiology' specialization present"));

        int remapped = 0;
        for (Specialization candidate : specializationRepository.findAll()) {
            if (SpecializationService.isPlaceholder(candidate.getName())) {
                log.warn("HMS Specialization Maintenance: remapping legacy placeholder specialization id={} to fallback id={}",
                        candidate.getId(), defaultFallback.getId());
                jdbcTemplate.update("UPDATE doctors SET specialization_id = ? WHERE specialization_id = ?",
                        defaultFallback.getId(), candidate.getId());
                jdbcTemplate.update("UPDATE doctor_applications SET specialization_id = ? WHERE specialization_id = ?",
                        defaultFallback.getId(), candidate.getId());
                specializationRepository.delete(candidate);
                remapped++;
            }
        }
        return remapped;
    }
}
