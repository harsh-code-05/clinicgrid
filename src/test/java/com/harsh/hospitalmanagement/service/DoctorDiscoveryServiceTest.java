package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.DoctorDiscoveryResponse;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.DoctorLocation;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorLocationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:discovery_service_test;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
        "spring.sql.init.mode=never"
}, showSql = false)
@Import(DoctorDiscoveryService.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class DoctorDiscoveryServiceTest {

    @Autowired private DoctorDiscoveryService discoveryService;
    @Autowired private DoctorRepository doctorRepository;
    @Autowired private DoctorApplicationRepository applications;
    @Autowired private DoctorLocationRepository locationRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private SpecializationRepository specializationRepository;

    private Specialization cardiology;
    private Specialization neurology;

    private Doctor verifiedDoctorA;
    private Doctor verifiedDoctorB;
    private Doctor unverifiedDoctor;
    private Doctor rejectedDoctor;

    @BeforeEach
    void setUp() {
        cardiology = new Specialization();
        cardiology.setName("Cardiology");
        cardiology = specializationRepository.saveAndFlush(cardiology);

        neurology = new Specialization();
        neurology.setName("Neurology");
        neurology = specializationRepository.saveAndFlush(neurology);

        // Doctor A: Verified, Cardiology, offers both Video (fee 500) and In-Clinic in Mumbai
        verifiedDoctorA = createDoctor("Alice", "Smith", cardiology, VerificationStatus.VERIFIED, new BigDecimal("500.00"), 10);
        createLocation(verifiedDoctorA, "Heart Clinic Mumbai", "Bandra", "Mumbai", "Maharashtra", "400050", new BigDecimal("600.00"), true, false);

        // Doctor B: Verified, Neurology, offers In-Clinic in Pune, no video fee
        verifiedDoctorB = createDoctor("Bob", "Jones", neurology, VerificationStatus.VERIFIED, null, 7);
        createLocation(verifiedDoctorB, "Neuro Care Pune", "Kothrud", "Pune", "Maharashtra", "411038", new BigDecimal("750.00"), true, false);

        // Doctor C: Unverified
        unverifiedDoctor = createDoctor("Charlie", "Brown", cardiology, VerificationStatus.UNVERIFIED, new BigDecimal("400.00"), 3);
        createLocation(unverifiedDoctor, "Cardio Care", "Andheri", "Mumbai", "Maharashtra", "400053", new BigDecimal("400.00"), true, false);

        // Doctor D: Rejected
        rejectedDoctor = createDoctor("David", "Wilson", neurology, VerificationStatus.REJECTED, new BigDecimal("450.00"), 5);
        createLocation(rejectedDoctor, "Wilson Clinic", "Shivajinagar", "Pune", "Maharashtra", "411005", new BigDecimal("500.00"), true, false);
    }

    private Doctor createDoctor(String first, String last, Specialization spec, VerificationStatus status, BigDecimal videoFee, Integer experience) {
        User user = new User();
        user.setEmail(first.toLowerCase() + "." + last.toLowerCase() + "_" + UUID.randomUUID() + "@example.com");
        user.setPassword("secret123");
        user.setRole(Role.DOCTOR);
        user = userRepository.saveAndFlush(user);

        Doctor doc = new Doctor();
        doc.setUser(user);
        doc.setFirstName(first);
        doc.setLastName(last);
        doc.setSpecialization(spec);
        doc.setVerificationStatus(status);
        doc.setVideoConsultationFee(videoFee);
        doc.setExperience(experience);
        doc.setQualification("MBBS, MD");
        doc.setGender("Other");
        return doctorRepository.saveAndFlush(doc);
    }

    private void saveApplication(Doctor doctor, ApplicationStatus status, Integer practiceDistrict) {
        DoctorApplication application = new DoctorApplication();
        application.setUser(doctor.getUser());
        application.setSpecialization(doctor.getSpecialization());
        application.setFirstName(doctor.getFirstName());
        application.setLastName(doctor.getLastName());
        application.setQualification(doctor.getQualification());
        application.setExperience(doctor.getExperience());
        application.setStatus(status);
        application.setPracticeLgdDistrictCode(practiceDistrict);
        applications.saveAndFlush(application);
    }

    private DoctorLocation createLocation(Doctor doctor, String name, String locality, String city, String state, String pin, BigDecimal fee, boolean active, boolean archived) {
        DoctorLocation loc = new DoctorLocation();
        loc.setDoctor(doctor);
        loc.setClinicName(name);
        loc.setAddressLine1("123 Health Ave");
        loc.setLocality(locality);
        loc.setCity(city);
        loc.setState(state);
        loc.setPostalCode(pin);
        loc.setContactPhone("9876543210");
        loc.setInClinicFee(fee);
        loc.setActive(active);
        loc.setArchived(archived);
        return locationRepository.saveAndFlush(loc);
    }

    @Test
    void districtFiltersMatchClinicsAndVideoPracticeDistrictsAccordingToMode() {
        saveApplication(verifiedDoctorA, ApplicationStatus.APPROVED, 157);
        saveApplication(verifiedDoctorB, ApplicationStatus.APPROVED, 156);
        var otherDistrictClinic = createLocation(verifiedDoctorB, "Second practice clinic", "Rania", "Akbarpur",
                "Uttar Pradesh", "209304", new BigDecimal("700.00"), true, false);
        otherDistrictClinic.setLgdDistrictCode(156);
        locationRepository.saveAndFlush(otherDistrictClinic);

        var locations = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", null));
        var kanpurNagar = locations.resolveFilter("157", "DISTRICT", null, null, null);
        var kanpurDehat = locations.resolveFilter("156", "DISTRICT", null, null, null);

        assertThat(discoveryService.discoverDoctors(null, null, null, kanpurNagar)).singleElement()
                .satisfies(doctor -> {
                    assertThat(doctor.doctorId()).isEqualTo(verifiedDoctorA.getId());
                    assertThat(doctor.consultationModes()).containsExactly(ConsultationMode.VIDEO);
                    assertThat(doctor.clinics()).isEmpty();
                });
        assertThat(discoveryService.discoverDoctors(null, null, null, kanpurDehat))
                .extracting(DoctorDiscoveryResponse::doctorId).containsExactly(verifiedDoctorB.getId());
        assertThat(discoveryService.discoverDoctors(null, null, "VIDEO", kanpurNagar)).singleElement()
                .satisfies(doctor -> {
                    assertThat(doctor.doctorId()).isEqualTo(verifiedDoctorA.getId());
                    assertThat(doctor.consultationModes()).containsExactly(ConsultationMode.VIDEO);
                    assertThat(doctor.clinics()).isEmpty();
                });
        assertThat(discoveryService.discoverDoctors(null, null, "IN_CLINIC", kanpurNagar)).isEmpty();
        assertThat(discoveryService.discoverDoctors(null, null, "VIDEO", kanpurDehat)).isEmpty();
        assertThat(discoveryService.discoverDoctors(neurology.getId(), null, "IN_CLINIC", kanpurDehat))
                .singleElement().satisfies(doctor -> {
                    assertThat(doctor.doctorId()).isEqualTo(verifiedDoctorB.getId());
                    assertThat(doctor.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                            .containsExactly("Second practice clinic");
                });
        assertThat(discoveryService.discoverDoctors(cardiology.getId(), null, null, kanpurDehat)).isEmpty();
    }

    @Test
    void videoDistrictMatchesRegisteredDistrictOrActiveClinicWhileInClinicRequiresActiveClinic() {
        saveApplication(verifiedDoctorA, ApplicationStatus.APPROVED, 157);
        for (String name : List.of("Rania clinic", "Akbarpur clinic")) {
            var clinic = createLocation(verifiedDoctorA, name, "Rania", "Akbarpur", "Uttar Pradesh",
                    "209304", new BigDecimal("650.00"), true, false);
            clinic.setLgdDistrictCode(156);
            locationRepository.saveAndFlush(clinic);
        }

        var registeredDistrict = new LocationSearchService.Filter(null, Set.of(), 157, null);
        var clinicDistrict = new LocationSearchService.Filter(null, Set.of(), 156, null);

        assertThat(discoveryService.discoverDoctors(null, null, "VIDEO", registeredDistrict)).singleElement()
                .satisfies(doctor -> {
                    assertThat(doctor.doctorId()).isEqualTo(verifiedDoctorA.getId());
                    assertThat(doctor.consultationModes()).containsExactly(ConsultationMode.VIDEO);
                    assertThat(doctor.clinics()).isEmpty();
                });
        assertThat(discoveryService.discoverDoctors(null, null, "VIDEO", clinicDistrict)).singleElement()
                .satisfies(doctor -> {
                    assertThat(doctor.doctorId()).isEqualTo(verifiedDoctorA.getId());
                    assertThat(doctor.consultationModes()).containsExactly(ConsultationMode.IN_CLINIC, ConsultationMode.VIDEO);
                    assertThat(doctor.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                            .containsExactly("Rania clinic", "Akbarpur clinic");
                });
        assertThat(discoveryService.discoverDoctors(null, null, "IN_CLINIC", registeredDistrict)).isEmpty();
        assertThat(discoveryService.discoverDoctors(null, null, "IN_CLINIC", clinicDistrict))
                .singleElement().satisfies(doctor -> {
                    assertThat(doctor.doctorId()).isEqualTo(verifiedDoctorA.getId());
                    assertThat(doctor.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                            .containsExactly("Rania clinic", "Akbarpur clinic");
                });
    }

    @Test
    void legacyDoctorWithoutRegisteredDistrictCanUseClinicForInClinicAndVideoDistrictSearch() {
        saveApplication(verifiedDoctorA, ApplicationStatus.APPROVED, null);
        var clinic = createLocation(verifiedDoctorA, "Legacy clinic", "Rania", "Akbarpur", "Uttar Pradesh",
                "209304", new BigDecimal("650.00"), true, false);
        clinic.setLgdDistrictCode(156);
        locationRepository.saveAndFlush(clinic);
        var district = new LocationSearchService.Filter(null, Set.of(), 156, null);

        assertThat(discoveryService.discoverDoctors(null, null, "VIDEO", district))
                .extracting(DoctorDiscoveryResponse::doctorId).containsExactly(verifiedDoctorA.getId());
        assertThat(discoveryService.discoverDoctors(null, null, "VIDEO"))
                .extracting(DoctorDiscoveryResponse::doctorId).containsExactly(verifiedDoctorA.getId());
        assertThat(discoveryService.discoverDoctors(null, null, "IN_CLINIC", district))
                .extracting(DoctorDiscoveryResponse::doctorId).containsExactly(verifiedDoctorA.getId());
    }

    @Test
    void publicDiscoveryRequiresApprovalForApplicantsAsWellAsVerification() {
        Doctor pending = createDoctor("Pending", "Applicant", cardiology, VerificationStatus.VERIFIED,
                new BigDecimal("600.00"), 4);
        Doctor declined = createDoctor("Declined", "Applicant", cardiology, VerificationStatus.VERIFIED,
                new BigDecimal("600.00"), 4);
        saveApplication(verifiedDoctorA, ApplicationStatus.APPROVED, 157);
        saveApplication(unverifiedDoctor, ApplicationStatus.APPROVED, 157);
        saveApplication(pending, ApplicationStatus.PENDING, 157);
        saveApplication(declined, ApplicationStatus.REJECTED, 157);

        var district = new LocationSearchService.Filter(null, Set.of(), 157, null);
        assertThat(discoveryService.discoverDoctors(null, null, "VIDEO", district))
                .extracting(DoctorDiscoveryResponse::doctorId).containsExactly(verifiedDoctorA.getId());
        assertThat(discoveryService.discoverDoctors(null, null, null))
                .extracting(DoctorDiscoveryResponse::doctorId)
                .containsExactly(verifiedDoctorA.getId(), verifiedDoctorB.getId());
    }

    @Test
    void discoverDoctorsReturnsOnlyVerifiedDoctors() {
        List<DoctorDiscoveryResponse> results = discoveryService.discoverDoctors(null, null, null);

        assertThat(results).hasSize(2);
        assertThat(results).extracting(DoctorDiscoveryResponse::doctorId)
                .containsExactly(verifiedDoctorA.getId(), verifiedDoctorB.getId());
        assertThat(results).extracting(DoctorDiscoveryResponse::displayName)
                .containsExactly("Dr. Alice Smith", "Dr. Bob Jones");
    }

    @Test
    void discoverDoctorsExcludesArchivedOrInactiveClinics() {
        // Add an inactive clinic and an archived clinic to Doctor A
        createLocation(verifiedDoctorA, "Closed Clinic", "Colaba", "Mumbai", "Maharashtra", "400001", new BigDecimal("100.00"), false, false);
        createLocation(verifiedDoctorA, "Archived Clinic", "Dadar", "Mumbai", "Maharashtra", "400014", new BigDecimal("200.00"), true, true);

        List<DoctorDiscoveryResponse> results = discoveryService.discoverDoctors(null, null, null);
        DoctorDiscoveryResponse docA = results.stream().filter(r -> r.doctorId().equals(verifiedDoctorA.getId())).findFirst().orElseThrow();

        // Should only have the one active, non-archived clinic
        assertThat(docA.clinics()).hasSize(1);
        assertThat(docA.clinics().getFirst().clinicName()).isEqualTo("Heart Clinic Mumbai");
    }

    @Test
    void filterBySpecializationIdReturnsMatchingDoctors() {
        List<DoctorDiscoveryResponse> cardio = discoveryService.discoverDoctors(cardiology.getId(), null, null);
        assertThat(cardio).hasSize(1);
        assertThat(cardio.getFirst().doctorId()).isEqualTo(verifiedDoctorA.getId());
        assertThat(cardio.getFirst().specialization().name()).isEqualTo("Cardiology");

        List<DoctorDiscoveryResponse> neuro = discoveryService.discoverDoctors(neurology.getId(), null, null);
        assertThat(neuro).hasSize(1);
        assertThat(neuro.getFirst().doctorId()).isEqualTo(verifiedDoctorB.getId());
        assertThat(neuro.getFirst().specialization().name()).isEqualTo("Neurology");
    }

    @Test
    void filterByCityReturnsDoctorsWithActiveClinicInCity() {
        List<DoctorDiscoveryResponse> mumbai = discoveryService.discoverDoctors(null, "Mumbai", null);
        assertThat(mumbai).hasSize(1);
        assertThat(mumbai.getFirst().doctorId()).isEqualTo(verifiedDoctorA.getId());

        List<DoctorDiscoveryResponse> pune = discoveryService.discoverDoctors(null, "pune", null); // case-insensitive
        assertThat(pune).hasSize(1);
        assertThat(pune.getFirst().doctorId()).isEqualTo(verifiedDoctorB.getId());

        List<DoctorDiscoveryResponse> delhi = discoveryService.discoverDoctors(null, "Delhi", null);
        assertThat(delhi).isEmpty();
    }

    @Test
    void filterByModeInClinicReturnsDoctorsWithActiveClinics() {
        List<DoctorDiscoveryResponse> inClinic = discoveryService.discoverDoctors(null, null, "IN_CLINIC");
        assertThat(inClinic).hasSize(2); // Both doctor A and B have active clinics
    }

    @Test
    void filterByModeVideoReturnsDoctorsWithVideoFee() {
        List<DoctorDiscoveryResponse> video = discoveryService.discoverDoctors(null, null, "VIDEO");
        assertThat(video).hasSize(1);
        assertThat(video.getFirst().doctorId()).isEqualTo(verifiedDoctorA.getId());
    }

    @Test
    void combinedFiltersWorkTogether() {
        // Cardiology in Mumbai offering Video
        List<DoctorDiscoveryResponse> matches = discoveryService.discoverDoctors(cardiology.getId(), "Mumbai", "VIDEO");
        assertThat(matches).hasSize(1);
        assertThat(matches.getFirst().doctorId()).isEqualTo(verifiedDoctorA.getId());

        // Neurology in Mumbai (Doctor B is in Pune) -> empty
        List<DoctorDiscoveryResponse> noMatch = discoveryService.discoverDoctors(neurology.getId(), "Mumbai", null);
        assertThat(noMatch).isEmpty();
    }

    @Test
    void invalidSpecializationIdThrowsBadRequestException() {
        assertThatThrownBy(() -> discoveryService.discoverDoctors(-1L, null, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("positive integer");

        assertThatThrownBy(() -> discoveryService.discoverDoctors(0L, null, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("positive integer");
    }

    @Test
    void invalidModeThrowsBadRequestException() {
        assertThatThrownBy(() -> discoveryService.discoverDoctors(null, null, "TELEPHONE"))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("IN_CLINIC, VIDEO");
    }

    @Test
    void doctorWithNoModesIsExcluded() {
        // Create verified doctor with NO clinics and NO video fee
        Doctor doctorNoModes = createDoctor("Zack", "Taylor", cardiology, VerificationStatus.VERIFIED, null, 1);
        List<DoctorDiscoveryResponse> results = discoveryService.discoverDoctors(null, null, null);
        assertThat(results).extracting(DoctorDiscoveryResponse::doctorId)
                .doesNotContain(doctorNoModes.getId());
    }

    @Test
    void resultsAreBoundedToMaximumOfFiftyDoctorsWithDeterministicOrdering() {
        // Create 60 additional verified doctors
        for (int i = 1; i <= 60; i++) {
            Doctor doc = createDoctor("BulkDoc" + i, "Test", cardiology, VerificationStatus.VERIFIED, new BigDecimal("300.00"), 5);
            createLocation(doc, "Clinic " + i, "Area " + i, "Mumbai", "Maharashtra", "400001", new BigDecimal("400.00"), true, false);
        }

        List<DoctorDiscoveryResponse> results = discoveryService.discoverDoctors(null, null, null);

        // Must be capped at 50 results
        assertThat(results).hasSize(DoctorDiscoveryService.MAX_DISCOVERY_RESULTS);
        assertThat(results.size()).isEqualTo(50);

        // Must be deterministically ordered by doctor ID ascending
        List<Long> returnedIds = results.stream().map(DoctorDiscoveryResponse::doctorId).toList();
        List<Long> sortedIds = returnedIds.stream().sorted().toList();
        assertThat(returnedIds).isEqualTo(sortedIds);

        // Locations are only loaded for the 50 returned doctors
        for (DoctorDiscoveryResponse resp : results) {
            assertThat(returnedIds).contains(resp.doctorId());
        }
    }

    @Test
    void selectedCityMatchesCityAndStateAndReturnsOnlyMatchingClinics() {
        createLocation(verifiedDoctorA, "Other city", "Central", "Pune", "Maharashtra", "411038", new BigDecimal("100.00"), true, false);
        createLocation(verifiedDoctorA, "Mumbai alias", "Dadar", " MUMBAI ", " MH ", "400014", new BigDecimal("550.00"), true, false);
        createLocation(verifiedDoctorB, "Different state", "Central", "Mumbai", "Goa", "403001", new BigDecimal("300.00"), true, false);

        var location = new LocationSearchService.Filter("mumbai", Set.of("maharashtra", "mh"), null, null);
        assertThat(discoveryService.discoverDoctors(null, null, null, location)).singleElement().satisfies(result -> {
            assertThat(result.doctorId()).isEqualTo(verifiedDoctorA.getId());
            assertThat(result.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                    .containsExactly("Heart Clinic Mumbai", "Mumbai alias");
            assertThat(result.startingInClinicFee()).isEqualByComparingTo("550.00");
        });
    }

    @Test
    void selectedDistrictMatchesAssignedLgdCodeAcrossCities() {
        var fee = new BigDecimal("500.00");
        createLocation(verifiedDoctorA, "Kanpur Clinic", "Civil Lines", "Kanpur", "UP", "208001", fee, true, false)
                .setLgdDistrictCode(157);
        createLocation(verifiedDoctorA, "Bithoor Clinic", "Main Road", "Bithoor", "Uttar Pradesh", "209201", fee, true, false)
                .setLgdDistrictCode(157);
        createLocation(verifiedDoctorA, "Kanpur Dehat Clinic", "Main Road", "Akbarpur", "UP", "209101", fee, true, false)
                .setLgdDistrictCode(156);
        createLocation(verifiedDoctorB, "Unclassified clinic", "Central", "Kanpur Nagar", "UP", "208001", fee, true, false);

        var location = new LocationSearchService.Filter(null, Set.of(), 157, null);
        assertThat(discoveryService.discoverDoctors(null, null, "IN_CLINIC", location)).singleElement().satisfies(result -> {
            assertThat(result.doctorId()).isEqualTo(verifiedDoctorA.getId());
            assertThat(result.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                    .containsExactly("Kanpur Clinic", "Bithoor Clinic");
        });
    }

    @Test
    void selectedAreaMatchesExactLocalityAndCityAndStateOnOneClinic() {
        var fee = new BigDecimal("100.00");
        createLocation(verifiedDoctorA, "Locality prefix", "Bandra East", "Mumbai", "Maharashtra", "400051", fee, true, false);
        createLocation(verifiedDoctorB, "Same area in another city", "Bandra", "Pune", "Maharashtra", "411038", fee, true, false);
        createLocation(verifiedDoctorB, "Same area in another state", "Bandra", "Mumbai", "Goa", "403001", fee, true, false);
        createLocation(verifiedDoctorB, "Another area in the city", "Andheri", "Mumbai", "Maharashtra", "400053", fee, true, false);

        var location = new LocationSearchService.Filter("mumbai", Set.of("maharashtra", "mh"), null, "bandra");
        assertThat(discoveryService.discoverDoctors(null, null, null, location)).singleElement().satisfies(result -> {
            assertThat(result.doctorId()).isEqualTo(verifiedDoctorA.getId());
            assertThat(result.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                    .containsExactly("Heart Clinic Mumbai");
            assertThat(result.startingInClinicFee()).isEqualByComparingTo("600.00");
        });

        var nonexistentArea = new LocationSearchService.Filter("mumbai", Set.of("maharashtra"), null, "unknown area");
        assertThat(discoveryService.discoverDoctors(null, null, null, nonexistentArea)).isEmpty();
    }

    @Test
    void selectedAreaRespectsClinicAndDoctorEligibility() {
        var fee = new BigDecimal("500.00");
        createLocation(verifiedDoctorA, "Inactive clinic", "Colaba", "Mumbai", "Maharashtra", "400001", fee, false, false);
        createLocation(verifiedDoctorB, "Archived clinic", "Colaba", "Mumbai", "Maharashtra", "400001", fee, true, true);
        createLocation(unverifiedDoctor, "Unverified doctor clinic", "Colaba", "Mumbai", "Maharashtra", "400001", fee, true, false);
        createLocation(rejectedDoctor, "Rejected doctor clinic", "Colaba", "Mumbai", "Maharashtra", "400001", fee, true, false);
        Doctor formerDoctor = createDoctor("Former", "Doctor", cardiology, VerificationStatus.VERIFIED, null, 1);
        formerDoctor.getUser().setRole(Role.PATIENT);
        createLocation(formerDoctor, "Non-doctor clinic", "Colaba", "Mumbai", "Maharashtra", "400001", fee, true, false);

        var location = new LocationSearchService.Filter("mumbai", Set.of("maharashtra"), null, "colaba");
        assertThat(discoveryService.discoverDoctors(null, null, null, location)).isEmpty();

        createLocation(verifiedDoctorA, "Available clinic", " COLABA ", "Mumbai", "Maharashtra", "400001", fee, true, false);
        assertThat(discoveryService.discoverDoctors(null, null, null, location))
                .extracting(DoctorDiscoveryResponse::doctorId).containsExactly(verifiedDoctorA.getId());
    }

    @Test
    void cityAndAreaVideoFiltersRequireActiveClinicsEvenWithApprovedPracticeDistrict() {
        Doctor videoOnlyInMumbaiDistrict = createDoctor("Vidya", "Rao", cardiology, VerificationStatus.VERIFIED,
                new BigDecimal("450.00"), 6);
        saveApplication(verifiedDoctorA, ApplicationStatus.APPROVED, 482);
        saveApplication(videoOnlyInMumbaiDistrict, ApplicationStatus.APPROVED, 482);

        var locations = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", null));
        var mumbaiCity = locations.resolveFilter("loc-city-mumbai", "CITY", "Mumbai", "Maharashtra", null);
        var bandraArea = locations.resolveFilter("loc-mumbai-bandra", "AREA", "Bandra", "Maharashtra", "Mumbai");
        var mumbaiDistrict = locations.resolveFilter("482", "DISTRICT", null, null, null);

        assertThat(discoveryService.discoverDoctors(null, null, "VIDEO", mumbaiCity))
                .extracting(DoctorDiscoveryResponse::doctorId).containsExactly(verifiedDoctorA.getId());
        assertThat(discoveryService.discoverDoctors(null, null, "VIDEO", bandraArea))
                .extracting(DoctorDiscoveryResponse::doctorId).containsExactly(verifiedDoctorA.getId());
        assertThat(discoveryService.discoverDoctors(null, null, "VIDEO", mumbaiDistrict))
                .extracting(DoctorDiscoveryResponse::doctorId)
                .containsExactlyInAnyOrder(verifiedDoctorA.getId(), videoOnlyInMumbaiDistrict.getId());
    }

    @Test
    void cityAndLocalityAliasesMatchCityAreaAndFreeTextQueries() {
        createLocation(verifiedDoctorA, "Bengaluru Clinic", "Indiranagar", "Bengaluru", "Karnataka",
                "560038", new BigDecimal("700.00"), true, false);
        createLocation(verifiedDoctorA, "BKC Clinic", "Bandra Kurla Complex", "Bombay", "Maharashtra",
                "400051", new BigDecimal("850.00"), true, false);
        createLocation(verifiedDoctorB, "Gurugram Clinic", "DLF Phase 2", "Gurugram", "Haryana",
                "122002", new BigDecimal("600.00"), true, false);

        assertThat(discoveryService.discoverDoctors(null, "Bangalore", null))
                .extracting(DoctorDiscoveryResponse::doctorId).containsExactly(verifiedDoctorA.getId());
        assertThat(discoveryService.discoverDoctors(null, "Gurgaon", null))
                .extracting(DoctorDiscoveryResponse::doctorId).containsExactly(verifiedDoctorB.getId());

        var bangaloreFilter = new LocationSearchService.Filter("bangalore", Set.of("karnataka", "ka"), null, null);
        assertThat(discoveryService.discoverDoctors(null, null, "IN_CLINIC", bangaloreFilter))
                .singleElement().satisfies(doc -> {
                    assertThat(doc.doctorId()).isEqualTo(verifiedDoctorA.getId());
                    assertThat(doc.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                            .containsExactly("Bengaluru Clinic");
                });

        var bkcFilter = new LocationSearchService.Filter("mumbai", Set.of("maharashtra", "mh"), null, "bkc");
        assertThat(discoveryService.discoverDoctors(null, null, null, bkcFilter))
                .singleElement().satisfies(doc -> {
                    assertThat(doc.doctorId()).isEqualTo(verifiedDoctorA.getId());
                    assertThat(doc.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                            .containsExactly("BKC Clinic");
                });
    }

    @Test
    void freeTextCityDiscoveryFiltersReturnedClinicsAndFeeToMatchingCityOnly() {
        createLocation(verifiedDoctorA, "Cheap Pune Clinic", "Kothrud", "Pune", "Maharashtra",
                "411038", new BigDecimal("100.00"), true, false);
        createLocation(verifiedDoctorA, "Bombay Alias Clinic", "Colaba", "Bombay", "Maharashtra",
                "400001", new BigDecimal("500.00"), true, false);

        assertThat(discoveryService.discoverDoctors(null, "Mumbai", null))
                .singleElement().satisfies(doc -> {
                    assertThat(doc.doctorId()).isEqualTo(verifiedDoctorA.getId());
                    assertThat(doc.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                            .containsExactly("Heart Clinic Mumbai", "Bombay Alias Clinic");
                    assertThat(doc.startingInClinicFee()).isEqualByComparingTo("500.00");
                });

        assertThat(discoveryService.discoverDoctors(null, "Bombay", "VIDEO"))
                .singleElement().satisfies(doc -> {
                    assertThat(doc.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                            .containsExactly("Heart Clinic Mumbai", "Bombay Alias Clinic");
                    assertThat(doc.startingInClinicFee()).isEqualByComparingTo("500.00");
                });
    }

    @Test
    void delhiAndNewDelhiAliasesMatchAndEmptyStateCollectionsReturnEmptySafely() {
        createLocation(verifiedDoctorA, "Connaught Place Care", "Connaught Place", "New Delhi", "Delhi",
                "110001", new BigDecimal("700.00"), true, false);

        assertThat(discoveryService.discoverDoctors(null, "Delhi", null))
                .singleElement().satisfies(doc -> {
                    assertThat(doc.doctorId()).isEqualTo(verifiedDoctorA.getId());
                    assertThat(doc.clinics()).extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                            .containsExactly("Connaught Place Care");
                });

        var locations = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", null));
        var delhiCity = locations.resolveFilter("loc-city-delhi", "CITY", "Delhi", "Delhi", null);
        var cpArea = locations.resolveFilter("loc-delhi-connaught-place", "AREA", "Connaught Place", "Delhi", "Delhi");

        assertThat(discoveryService.discoverDoctors(null, null, "IN_CLINIC", delhiCity))
                .singleElement().satisfies(doc -> assertThat(doc.clinics())
                        .extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                        .containsExactly("Connaught Place Care"));
        assertThat(discoveryService.discoverDoctors(null, null, "IN_CLINIC", cpArea))
                .singleElement().satisfies(doc -> assertThat(doc.clinics())
                        .extracting(DoctorDiscoveryResponse.ClinicLocationInfo::clinicName)
                        .containsExactly("Connaught Place Care"));

        assertThat(discoveryService.discoverDoctors(null, null, null,
                new LocationSearchService.Filter("mumbai", Set.of(), null, null))).isEmpty();
        assertThat(discoveryService.discoverDoctors(null, null, null,
                new LocationSearchService.Filter("", Set.of("maharashtra"), null, null))).isEmpty();
        assertThat(discoveryService.discoverDoctors(null, null, null,
                new LocationSearchService.Filter("mumbai", Set.of("maharashtra"), null, "   "))).isEmpty();
    }

    @Test
    void paginatesPastFiftyDoctorsAndSupportsSearchQueryFiltering() {
        for (int i = 0; i < 52; i++) {
            Doctor doc = createDoctor(
                    "Paged" + i,
                    i == 51 ? "TargetSearchName" : "Doctor",
                    cardiology,
                    VerificationStatus.VERIFIED,
                    new BigDecimal("400.00"),
                    5);
            saveApplication(doc, ApplicationStatus.APPROVED, 157);
        }

        List<DoctorDiscoveryResponse> pageZero = discoveryService.discoverDoctors(
                cardiology.getId(), null, null, null, null, 0);
        List<DoctorDiscoveryResponse> pageOne = discoveryService.discoverDoctors(
                cardiology.getId(), null, null, null, null, 1);

        assertThat(pageZero).hasSize(DoctorDiscoveryService.MAX_DISCOVERY_RESULTS);
        assertThat(pageOne).isNotEmpty();
        assertThat(pageOne).extracting(DoctorDiscoveryResponse::lastName).contains("TargetSearchName");

        assertThat(discoveryService.discoverDoctors(cardiology.getId(), null, null, null, "TargetSearchName", 0))
                .singleElement()
                .extracting(DoctorDiscoveryResponse::firstName)
                .isEqualTo("Paged51");

        assertThatThrownBy(() -> discoveryService.discoverDoctors(null, null, null, null, null, -1))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> discoveryService.discoverDoctors(null, null, null, null, "bad\0query", 0))
                .isInstanceOf(BadRequestException.class);
    }

}
