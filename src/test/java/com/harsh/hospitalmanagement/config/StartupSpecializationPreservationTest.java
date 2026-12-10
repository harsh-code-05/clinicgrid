package com.harsh.hospitalmanagement.config;

import com.harsh.hospitalmanagement.HospitalManagementSystemApplication;
import com.harsh.hospitalmanagement.config.safety.SafetyTestProcessEnv;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.service.SpecializationCatalogService;
import com.harsh.hospitalmanagement.service.SpecializationService;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class StartupSpecializationPreservationTest {

    @Test
    void editedCanonicalDescriptionsPlaceholdersAndForeignKeysRemainUntouchedAcrossStartup() {
        String dbName = "spec_preserve_" + UUID.randomUUID().toString().replace("-", "");
        FixtureIds fixture = seedCustomCatalogAndPlaceholderFixture(dbName, true);
        SqlCapture.STATEMENTS.clear();

        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var ctx = new SpringApplication(HospitalManagementSystemApplication.class, SqlCaptureConfig.class)
                    .run("--server.address=127.0.0.1",
                            "--server.port=0",
                            "--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--spring.jpa.hibernate.ddl-auto=validate",
                            "--hms.startup.specializations-check=validate",
                            "--hms.dev.auto-seed-specializations=false",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                var specs = ctx.getBean(SpecializationRepository.class);
                var docs = ctx.getBean(DoctorRepository.class);
                var apps = ctx.getBean(DoctorApplicationRepository.class);
                var specService = ctx.getBean(SpecializationService.class);

                assertThat(specs.findByNameIgnoreCase("Cardiology")).get()
                        .extracting(Specialization::getDescription)
                        .isEqualTo("Custom clinician-edited cardiology description");
                assertThat(specs.findByNameIgnoreCase("Neurology")).get()
                        .extracting(Specialization::getDescription)
                        .isEqualTo("Specialization for legacy wording");
                assertThat(specs.findByNameIgnoreCase("Orthopedics")).get()
                        .extracting(Specialization::getDescription)
                        .isEqualTo(" ");

                assertThat(specs.findById(fixture.placeholderId())).isPresent();
                assertThat(docs.findById(fixture.doctorId())).get()
                        .extracting(d -> d.getSpecialization().getId())
                        .isEqualTo(fixture.placeholderId());
                assertThat(apps.findById(fixture.applicationId())).get()
                        .extracting(a -> a.getSpecialization().getId())
                        .isEqualTo(fixture.placeholderId());

                assertThat(specService.getAllSpecializations())
                        .hasSize(16)
                        .noneMatch(s -> s.getId().equals(fixture.placeholderId()));
            }
        });

        assertThat(SqlCapture.writeStatements()).isEmpty();
    }

    @Test
    void partialCatalogUnderNonEmptyOrOffNeverAutoInsertsMissingCanonicalRow() {
        String dbName = "spec_missing_noinsert_" + UUID.randomUUID().toString().replace("-", "");
        seedCustomCatalogAndPlaceholderFixture(dbName, false);
        SqlCapture.STATEMENTS.clear();

        for (String checkMode : List.of("non-empty", "off")) {
            SafetyTestProcessEnv.runWith(Map.of(), () -> {
                try (var ctx = new SpringApplication(HospitalManagementSystemApplication.class, SqlCaptureConfig.class)
                        .run("--server.address=127.0.0.1",
                                "--server.port=0",
                                "--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                                "--spring.jpa.hibernate.ddl-auto=validate",
                                "--hms.startup.specializations-check=" + checkMode,
                                "--hms.dev.auto-seed-specializations=false",
                                "--hms.document-storage.enabled=false",
                                "--hms.document-storage.multipart-staging-dir=")) {
                    var specs = ctx.getBean(SpecializationRepository.class);
                    assertThat(specs.findByNameIgnoreCase("Oncology")).isEmpty();
                    assertThat(specs.findByNameIgnoreCase("Cardiology")).get()
                            .extracting(Specialization::getDescription)
                            .isEqualTo("Custom clinician-edited cardiology description");
                }
            });
        }

        assertThat(SqlCapture.writeStatements()).isEmpty();
    }

    private static FixtureIds seedCustomCatalogAndPlaceholderFixture(String dbName, boolean includeOncology) {
        final FixtureIds[] holder = new FixtureIds[1];
        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            try (var ctx = new SpringApplicationBuilder(HospitalManagementSystemApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
                            "--spring.jpa.hibernate.ddl-auto=create",
                            "--hms.document-storage.enabled=false",
                            "--hms.document-storage.multipart-staging-dir=")) {
                var specs = ctx.getBean(SpecializationRepository.class);
                var users = ctx.getBean(UserRepository.class);
                var docs = ctx.getBean(DoctorRepository.class);
                var apps = ctx.getBean(DoctorApplicationRepository.class);

                for (var canonical : SpecializationCatalogService.CANONICAL_SPECIALTIES) {
                    if (!includeOncology && "Oncology".equals(canonical.name())) {
                        continue;
                    }
                    Specialization s = new Specialization();
                    s.setName(canonical.name());
                    if ("Cardiology".equals(canonical.name())) {
                        s.setDescription("Custom clinician-edited cardiology description");
                    } else if ("Neurology".equals(canonical.name())) {
                        s.setDescription("Specialization for legacy wording");
                    } else if ("Orthopedics".equals(canonical.name())) {
                        s.setDescription(" ");
                    } else {
                        s.setDescription(canonical.description());
                    }
                    specs.saveAndFlush(s);
                }

                Specialization placeholder = new Specialization();
                placeholder.setName("Doc Catalog Spec " + UUID.randomUUID());
                placeholder.setDescription("Legacy placeholder row");
                placeholder = specs.saveAndFlush(placeholder);

                User docUser = new User();
                docUser.setEmail("preserve.doc+" + UUID.randomUUID() + "@clinicgrid.test");
                docUser.setPassword("unused");
                docUser.setRole(Role.DOCTOR);
                docUser = users.saveAndFlush(docUser);

                Doctor doctor = new Doctor();
                doctor.setUser(docUser);
                doctor.setSpecialization(placeholder);
                doctor.setFirstName("Preserve");
                doctor.setLastName("Doctor");
                doctor.setVerificationStatus(VerificationStatus.UNVERIFIED);
                doctor = docs.saveAndFlush(doctor);

                DoctorApplication application = new DoctorApplication();
                application.setUser(docUser);
                application.setSpecialization(placeholder);
                application.setFirstName("Preserve");
                application.setLastName("Doctor");
                application.setQualification("MD");
                application.setExperience(7);
                application.setStatus(ApplicationStatus.PENDING);
                application = apps.saveAndFlush(application);

                holder[0] = new FixtureIds(placeholder.getId(), doctor.getId(), application.getId());
            }
        });
        return holder[0];
    }

    private record FixtureIds(Long placeholderId, Long doctorId, Long applicationId) {
    }

    static final class SqlCapture {
        static final List<String> STATEMENTS = new CopyOnWriteArrayList<>();

        static List<String> writeStatements() {
            return STATEMENTS.stream()
                    .filter(sql -> {
                        String normalized = sql.trim().toLowerCase(Locale.ROOT);
                        return normalized.startsWith("insert")
                                || normalized.startsWith("update")
                                || normalized.startsWith("delete")
                                || normalized.startsWith("merge");
                    })
                    .toList();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SqlCaptureConfig {
        @Bean
        HibernatePropertiesCustomizer sqlCaptureCustomizer() {
            return properties -> properties.put("hibernate.session_factory.statement_inspector",
                    (StatementInspector) sql -> {
                        if (sql != null) {
                            SqlCapture.STATEMENTS.add(sql);
                        }
                        return sql;
                    });
        }
    }
}
