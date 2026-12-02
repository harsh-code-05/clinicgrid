package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.controller.DiscoveryAppointmentController.BookingRequest;
import com.harsh.hospitalmanagement.controller.DiscoveryAppointmentController.SlotOffer;
import com.harsh.hospitalmanagement.dto.DoctorAvailabilityRequest;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.DoctorLocation;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.repository.AppointmentRepository;
import com.harsh.hospitalmanagement.repository.AppointmentSlotRepository;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorAvailabilityRepository;
import com.harsh.hospitalmanagement.repository.DoctorLocationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.PatientRepository;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.service.DoctorLocationService;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static com.harsh.hospitalmanagement.enums.ConsultationMode.IN_CLINIC;
import static com.harsh.hospitalmanagement.enums.ConsultationMode.VIDEO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:availability_clinic_lifecycle;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.open-in-view=false",
        "spring.sql.init.mode=never"
})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AvailabilityClinicLifecycleTest {

    private static final String AVAILABILITY = "/api/doctor-availability";
    private static final String CLINIC = "/api/doctors/{doctorId}/locations/{locationId}";
    private static final String GENERATE = "/api/appointment-slots/{availabilityId}/generate";
    private static final String DISCOVERY = "/api/v2/discovery/doctors/{doctorId}/slots";
    private static final String BOOKING = "/api/v2/appointments";
    private static final BigDecimal CLINIC_FEE = new BigDecimal("25.50");
    private static final BigDecimal VIDEO_FEE = new BigDecimal("45.25");
    private static final LocalTime CLINIC_START = LocalTime.of(9, 0);
    private static final LocalTime VIDEO_START = LocalTime.of(11, 0);

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private UserRepository users;
    @Autowired private DoctorRepository doctors;
    @Autowired private DoctorApplicationRepository applications;
    @Autowired private SpecializationRepository specializations;
    @Autowired private DoctorLocationRepository locations;
    @Autowired private DoctorAvailabilityRepository availabilities;
    @Autowired private AppointmentSlotRepository slots;
    @Autowired private PatientRepository patients;
    @Autowired private AppointmentRepository appointments;
    @Autowired private DoctorLocationService locationService;

    private final LocalDate date = LocalDate.now().plusDays(2);
    private Doctor owner;
    private DoctorApplication ownerApplication;
    private MockHttpSession ownerSession;

    @BeforeEach
    void createOwner() {
        owner = doctor();
        ownerApplication = application(owner);
        ownerSession = session(owner.getUser());
    }

    @Test
    void rejectsInactiveClinic() throws Exception {
        var inactive = clinic(owner, "Inactive Clinic", CLINIC_FEE, false);
        assertClinicRejected(inactive.getId());
    }

    @Test
    void rejectsArchivedClinic() throws Exception {
        var archived = clinic(owner, "Archived Clinic", CLINIC_FEE, true);
        // Keep the fixture active so the archived flag alone must exclude it.
        archived.setArchived(true);
        locations.saveAndFlush(archived);

        assertClinicRejected(archived.getId());
    }

    @Test
    void rejectsClinicOwnedByAnotherDoctor() throws Exception {
        var foreign = clinic(doctor(), "Other Doctor's Clinic", CLINIC_FEE, true);
        assertClinicRejected(foreign.getId());
    }

    @Test
    void rejectsInClinicAvailabilityWithoutLocation() throws Exception {
        assertClinicRejected(null);
    }

    @Test
    void createsAndPersistsInClinicAvailabilityForAnActiveOwnedClinic() throws Exception {
        var clinic = clinic(owner, "Primary Clinic", CLINIC_FEE, true);
        long id = createAvailability(IN_CLINIC, clinic.getId(), CLINIC_START, 30);

        var stored = availabilities.findById(id).orElseThrow();
        assertThat(stored.getConsultationMode()).isEqualTo(IN_CLINIC);
        assertThat(stored.getLocation().getId()).isEqualTo(clinic.getId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.00", "45.25"})
    void createsAndPersistsVideoAvailabilityWithoutPhysicalClinics(String fee) throws Exception {
        owner.setVideoConsultationFee(new BigDecimal(fee));
        doctors.saveAndFlush(owner);
        assertThat(locations.findAllByDoctor_IdAndArchivedFalseOrderByIdAsc(owner.getId())).isEmpty();

        long id = createAvailability(VIDEO, null, VIDEO_START, 30);

        var stored = availabilities.findById(id).orElseThrow();
        assertThat(stored.getConsultationMode()).isEqualTo(VIDEO);
        assertThat(stored.getLocation()).isNull();
    }

    @Test
    void rejectsVideoAvailabilityWithALocation() throws Exception {
        var clinic = clinic(owner, "Primary Clinic", CLINIC_FEE, true);

        mvc.perform(createRequest(VIDEO, clinic.getId(), VIDEO_START, 30).session(ownerSession))
                .andExpect(status().isBadRequest());
        assertNoAvailability(VIDEO_START);
    }

    @Test
    void rejectsVideoAvailabilityWithoutADoctorFee() throws Exception {
        owner.setVideoConsultationFee(null);
        doctors.saveAndFlush(owner);

        mvc.perform(createRequest(VIDEO, null, VIDEO_START, 30).session(ownerSession))
                .andExpect(status().isBadRequest());
        assertNoAvailability(VIDEO_START);
    }

    @Test
    void publishesGeneratedOffersWithTheFeeAndLocationForEachMode() throws Exception {
        var clinic = clinic(owner, "Primary Clinic", CLINIC_FEE, true);
        var clinicSlots = generate(createAvailability(IN_CLINIC, clinic.getId(), CLINIC_START, 30), 1);
        var videoSlots = generate(createAvailability(VIDEO, null, VIDEO_START, 30), 1);

        var offers = discover();
        assertThat(offers).extracting(SlotOffer::slotId).containsExactly(clinicSlots.getFirst(), videoSlots.getFirst());
        assertOfferTerms(offers.getFirst(), IN_CLINIC, clinic.getId(), CLINIC_FEE);
        assertOfferTerms(offers.getLast(), VIDEO, null, VIDEO_FEE);
    }

    @Test
    void deactivationRetiresClinicOffersAndReactivationLeavesThemRetired() throws Exception {
        var clinic = clinic(owner, "Primary Clinic", CLINIC_FEE, true);
        var clinicSlots = generate(createAvailability(IN_CLINIC, clinic.getId(), CLINIC_START, 60), 2);
        long videoSlot = generate(createAvailability(VIDEO, null, VIDEO_START, 30), 1).getFirst();
        var originalOffers = discover();
        assertThat(originalOffers).extracting(SlotOffer::slotId)
                .containsExactly(clinicSlots.getFirst(), clinicSlots.getLast(), videoSlot);
        var clinicOffers = originalOffers.subList(0, 2);
        var videoOffer = originalOffers.getLast();
        var patient = patientSession();

        setClinicActive(clinic.getId(), false);

        for (var offer : clinicOffers) {
            assertThat(slots.findById(offer.slotId()).orElseThrow().isRetired()).isTrue();
            assertStaleBooking(offer, patient);
        }
        assertThat(slots.findById(videoSlot).orElseThrow().isRetired()).isFalse();
        assertThat(discover()).containsExactly(videoOffer);
        book(videoOffer, patient)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.appointmentId").isNumber())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.slotId").value(is(videoSlot), Long.class))
                .andExpect(jsonPath("$.consultationMode").value(VIDEO.name()))
                .andExpect(jsonPath("$.offerVersion").value(videoOffer.offerVersion().toString()));

        setClinicActive(clinic.getId(), true);

        assertThat(discover()).isEmpty();
        for (var offer : clinicOffers) {
            assertThat(slots.findById(offer.slotId()).orElseThrow().isRetired()).isTrue();
            assertStaleBooking(offer, patient);
        }
        assertThat(appointments.findByDoctor_User_IdOrderByCreatedAtDesc(owner.getUser().getId()))
                .singleElement().satisfies(appointment -> assertThat(appointment.getSlot().getId()).isEqualTo(videoSlot));
    }

    @ParameterizedTest
    @EnumSource(ConsultationMode.class)
    void scheduleRevisionRequiresNewGenerationAndOfferVersion(ConsultationMode revisedMode) throws Exception {
        var originalClinic = clinic(owner, "Original Clinic", CLINIC_FEE, true);
        var revisedFee = revisedMode == IN_CLINIC ? new BigDecimal("72.00") : VIDEO_FEE;
        Long revisedLocationId = revisedMode == IN_CLINIC
                ? clinic(owner, "Replacement Clinic", revisedFee, true).getId() : null;
        long availabilityId = createAvailability(IN_CLINIC, originalClinic.getId(), CLINIC_START, 30);
        long originalSlot = generate(availabilityId, 1).getFirst();
        var originalOffers = discover();
        assertThat(originalOffers).extracting(SlotOffer::slotId).containsExactly(originalSlot);
        var originalOffer = originalOffers.getFirst();
        var originalRevision = availabilities.findById(availabilityId).orElseThrow().getRevision();
        var patient = patientSession();

        expectAvailability(mvc.perform(put(AVAILABILITY + "/{id}", availabilityId).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(availabilityJson(revisedMode, revisedLocationId, CLINIC_START, 30))),
                revisedMode, revisedLocationId)
                .andExpect(jsonPath("$.id").value(is(availabilityId), Long.class));

        assertThat(availabilities.findById(availabilityId).orElseThrow().getRevision()).isEqualTo(originalRevision + 1);
        assertThat(slots.findById(originalSlot).orElseThrow().isRetired()).isTrue();
        assertThat(discover()).isEmpty();
        assertStaleBooking(originalOffer, patient);

        long revisedSlot = generate(availabilityId, 1).getFirst();
        var revisedOffers = discover();
        assertThat(revisedOffers).extracting(SlotOffer::slotId).containsExactly(revisedSlot);
        var revisedOffer = revisedOffers.getFirst();
        assertOfferTerms(revisedOffer, revisedMode, revisedLocationId, revisedFee);
        assertThat(revisedOffer.offerVersion()).isNotEqualTo(originalOffer.offerVersion());
        assertStaleBooking(originalOffer, patient);
    }

    @Test
    void blocksAnonymousPatientsAndNonOwnerDoctorsFromCreatingAvailability() throws Exception {
        var otherDoctor = doctor();
        application(otherDoctor);

        mvc.perform(createRequest(VIDEO, null, VIDEO_START, 30))
                .andExpect(status().isUnauthorized());
        mvc.perform(createRequest(VIDEO, null, VIDEO_START, 30).session(patientSession()))
                .andExpect(status().isForbidden());
        mvc.perform(createRequest(VIDEO, null, VIDEO_START, 30).session(session(otherDoctor.getUser())))
                .andExpect(status().isForbidden());
        assertNoAvailability(VIDEO_START);
    }

    @ParameterizedTest
    @CsvSource({"UNVERIFIED, APPROVED", "VERIFIED, PENDING", "VERIFIED, REJECTED"})
    void blocksOwnersWithoutVerificationOrApplicationApproval(VerificationStatus verification,
                                                               ApplicationStatus approval) throws Exception {
        owner.setVerificationStatus(verification);
        doctors.saveAndFlush(owner);
        ownerApplication.setStatus(approval);
        applications.saveAndFlush(ownerApplication);

        mvc.perform(createRequest(VIDEO, null, VIDEO_START, 30).session(ownerSession))
                .andExpect(status().isForbidden());
        assertNoAvailability(VIDEO_START);
    }

    @Test
    void listsPersistedAvailabilityWindowsReportsRetiredOffersAndBlocksUnauthorizedReaders() throws Exception {
        var clinic = clinic(owner, "Main Clinic", CLINIC_FEE, true);
        long availabilityId = createAvailability(IN_CLINIC, clinic.getId(), CLINIC_START, 30);
        long slotId = generate(availabilityId, 1).getFirst();

        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(is(availabilityId), Long.class))
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(false));

        // Deactivate then reactivate clinic -> retired offers are flagged so UI offers republishing
        setClinicActive(clinic.getId(), false);
        setClinicActive(clinic.getId(), true);

        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(is(availabilityId), Long.class))
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(true));

        // Owner/admin authorization is enforced across management list & detail endpoints
        var otherDoctor = doctor();
        application(otherDoctor);
        var patient = patientSession();
        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(patient))
                .andExpect(status().isForbidden());
        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(session(otherDoctor.getUser())))
                .andExpect(status().isForbidden());
        mvc.perform(get(AVAILABILITY + "/{id}", availabilityId).session(patient))
                .andExpect(status().isForbidden());
        mvc.perform(get(AVAILABILITY + "/{id}", availabilityId).session(session(otherDoctor.getUser())))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/appointment-slots/{id}", slotId).session(patient))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/appointment-slots/{id}", slotId).session(session(otherDoctor.getUser())))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/appointment-slots/{id}", slotId).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(is(slotId), Long.class));
    }

    @Test
    void unchangedClinicPutPreservesOfferVersionAndExplicitClearLgdDistrictClearsDistrictAssociation() throws Exception {
        var clinic = locationService.create(owner.getId(), new DoctorLocationService.ClinicDetails(
                "Pune Clinic", "10 MG Road", null, "Camp", "Pune", "Maharashtra", "411001", "+919876543210",
                CLINIC_FEE, true, 490), authentication(owner.getUser()));
        long availabilityId = createAvailability(IN_CLINIC, clinic.getId(), CLINIC_START, 30);
        generate(availabilityId, 1);
        var originalOffer = discover().getFirst();

        String unchangedPutPayload = """
                {
                  "clinicName": "Pune Clinic",
                  "addressLine1": "10 MG Road",
                  "addressLine2": null,
                  "locality": "Camp",
                  "city": "Pune",
                  "state": "Maharashtra",
                  "postalCode": "411001",
                  "contactPhone": "+919876543210",
                  "inClinicFee": 25.50,
                  "active": true,
                  "lgdDistrictCode": 490
                }
                """;
        mvc.perform(put(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unchangedPutPayload))
                .andExpect(status().isOk());

        var afterPutOffers = discover();
        assertThat(afterPutOffers).singleElement()
                .satisfies(offer -> assertThat(offer.offerVersion()).isEqualTo(originalOffer.offerVersion()));

        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lgdDistrictCode\":490,\"clearLgdDistrict\":true}"))
                .andExpect(status().isBadRequest());

        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clearLgdDistrict\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lgdDistrictCode").value(nullValue()));
        assertThat(locations.findById(clinic.getId()).orElseThrow().getLgdDistrictCode()).isNull();
    }

    @Test
    void putAvailabilityRejectsInactiveArchivedAndForeignClinics() throws Exception {
        var active = clinic(owner, "Active Clinic", CLINIC_FEE, true);
        var inactive = clinic(owner, "Inactive Clinic", CLINIC_FEE, false);
        var archived = clinic(owner, "Archived Clinic", CLINIC_FEE, true);
        archived.setArchived(true);
        locations.saveAndFlush(archived);
        var foreign = clinic(doctor(), "Foreign Clinic", CLINIC_FEE, true);

        long availabilityId = createAvailability(IN_CLINIC, active.getId(), CLINIC_START, 30);

        for (Long badClinicId : List.of(inactive.getId(), archived.getId(), foreign.getId())) {
            mvc.perform(put(AVAILABILITY + "/{id}", availabilityId).session(ownerSession).with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(availabilityJson(IN_CLINIC, badClinicId, CLINIC_START, 30)))
                    .andExpect(status().isBadRequest());
        }
        assertThat(availabilities.findById(availabilityId).orElseThrow().getLocation().getId())
                .isEqualTo(active.getId());
    }

    @Test
    void discoveryLookupByIdAndExpectedPatientAccountMismatchFailClosed() throws Exception {
        long availabilityId = createAvailability(VIDEO, null, VIDEO_START, 30);
        generate(availabilityId, 1);
        var offer = discover().getFirst();
        var patient = patientSession();

        mvc.perform(get("/api/v2/discovery/doctors/{id}", owner.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.doctorId").value(is(owner.getId()), Long.class))
                .andExpect(jsonPath("$.consultationModes[0]").value("VIDEO"));
        mvc.perform(get("/api/v2/discovery/doctors/{id}", 999999L))
                .andExpect(status().isNotFound());

        var mismatchRequest = new BookingRequest(offer.slotId(), offer.date(), offer.offerVersion(), "Consultation",
                owner.getUser().getId());
        mvc.perform(post(BOOKING).session(patient).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(mismatchRequest)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ACCOUNT_SWITCHED"));
        assertThat(appointments.findByDoctor_User_IdOrderByCreatedAtDesc(owner.getUser().getId())).isEmpty();
    }

    @Test
    void shrinkingWindowAndRegeneratingClearsRetiredOffersFlagAndLegacyFeePatchSucceeds() throws Exception {
        var clinic = clinic(owner, "Shrink Window Clinic", CLINIC_FEE, true);
        long availabilityId = createAvailability(IN_CLINIC, clinic.getId(), CLINIC_START, 60);
        generate(availabilityId, 2);

        mvc.perform(put(AVAILABILITY + "/{id}", availabilityId).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(availabilityJson(IN_CLINIC, clinic.getId(), CLINIC_START, 30)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasRetiredOffers").value(true));

        generate(availabilityId, 1);

        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(is(availabilityId), Long.class))
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(false));

        // Legacy clinic with uncanonical state still permits fee-only PATCH while preventing active=true
        var legacyClinic = new com.harsh.hospitalmanagement.entity.DoctorLocation();
        legacyClinic.setDoctor(owner);
        legacyClinic.setClinicName("Legacy Fee Clinic");
        legacyClinic.setAddressLine1("10 Old Rd");
        legacyClinic.setLocality("Central");
        legacyClinic.setCity("Kanpur");
        legacyClinic.setState("Uncanonical-Legacy");
        legacyClinic.setPostalCode("208001");
        legacyClinic.setContactPhone("5550100");
        legacyClinic.setInClinicFee(CLINIC_FEE);
        legacyClinic.setActive(true);
        legacyClinic.setArchived(false);
        legacyClinic = locations.saveAndFlush(legacyClinic);

        mvc.perform(patch(CLINIC, owner.getId(), legacyClinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"inClinicFee\":45.00}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inClinicFee").value(45.00));
    }

    @Test
    void cancellingBookedPriorRevisionSlotAlongsideCurrentRevisionSlotFlagsRetiredOffers() throws Exception {
        var clinic = clinic(owner, "Cancel Revision Clinic", CLINIC_FEE, true);
        long availabilityId = createAvailability(IN_CLINIC, clinic.getId(), CLINIC_START, 60);
        generate(availabilityId, 2);

        List<SlotOffer> initialOffers = discover();
        SlotOffer firstSlot = initialOffers.stream()
                .filter(o -> o.startTime().equals(CLINIC_START))
                .findFirst()
                .orElseThrow();

        var patient = patientSession();
        String bookingBody = book(firstSlot, patient)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        Number appointmentId = JsonPath.read(bookingBody, "$.appointmentId");

        // Expand the availability window (keeping confirmed appointment's doctor/mode/location -> increments revision)
        // and regenerate unbooked slots while 09:00 stays BOOKED at prior revision
        mvc.perform(put(AVAILABILITY + "/{id}", availabilityId).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(availabilityJson(IN_CLINIC, clinic.getId(), CLINIC_START, 90)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasRetiredOffers").value(true));

        generate(availabilityId, 2);
        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(false));

        // Patient cancels booked prior-revision 09:00 slot -> slot frees up as retired AVAILABLE inside window
        mvc.perform(patch("/api/appointments/{id}/cancel", appointmentId.longValue()).session(patient).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Schedule changed\"}"))
                .andExpect(status().isOk());

        // Presence of current-revision 09:30 slot must NOT suppress hasRetiredOffers=true for 09:00
        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(true));

        // Republishing replaces freed 09:00 slot at current revision and clears hasRetiredOffers
        generate(availabilityId, 1);
        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(false));
    }

    @Test
    void shiftingWindowByNon30MinuteOffsetClearsRetiredOffersAfterRegenerate() throws Exception {
        var clinic = clinic(owner, "Offset Shift Clinic", CLINIC_FEE, true);
        long availabilityId = createAvailability(IN_CLINIC, clinic.getId(), CLINIC_START, 60);
        generate(availabilityId, 2);

        // Shift window by +15 minutes (09:00-10:00 -> 09:15-10:15): old 09:30-10:00 stays inside new interval
        LocalTime shiftedStart = CLINIC_START.plusMinutes(15);
        mvc.perform(put(AVAILABILITY + "/{id}", availabilityId).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(availabilityJson(IN_CLINIC, clinic.getId(), shiftedStart, 60)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasRetiredOffers").value(true));

        // Regenerate full new grid (09:15-09:45, 09:45-10:15); superseded 09:30-10:00 must not keep hasRetiredOffers stuck true
        generate(availabilityId, 2);
        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(is(availabilityId), Long.class))
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(false));
    }

    @Test
    void inactiveClinicDoesNotReportRepublishableRetiredOffersUntilReactivated() throws Exception {
        var clinic = clinic(owner, "Paused Clinic", CLINIC_FEE, true);
        long availabilityId = createAvailability(IN_CLINIC, clinic.getId(), CLINIC_START, 30);
        generate(availabilityId, 1);

        // Deactivate clinic -> retired slot cannot be republished while clinic is inactive
        setClinicActive(clinic.getId(), false);

        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(is(availabilityId), Long.class))
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(false));

        // Reactivate clinic -> now republish is actually actionable
        setClinicActive(clinic.getId(), true);

        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(is(availabilityId), Long.class))
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(true));
    }

    @Test
    void shiftingWindowCompletelyPastOldSlotGridStillReportsRepublishableAndGeneratesNewSlot() throws Exception {
        var clinic = clinic(owner, "Disjoint Shift Clinic", CLINIC_FEE, true);
        long availabilityId = createAvailability(IN_CLINIC, clinic.getId(), CLINIC_START, 30);
        generate(availabilityId, 1);

        // Move window completely outside old 09:00-09:30 slot grid (11:00-11:30)
        LocalTime movedStart = CLINIC_START.plusHours(2);
        mvc.perform(put(AVAILABILITY + "/{id}", availabilityId).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(availabilityJson(IN_CLINIC, clinic.getId(), movedStart, 30)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasRetiredOffers").value(true));

        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(is(availabilityId), Long.class))
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(true));

        generate(availabilityId, 1);
        mvc.perform(get(AVAILABILITY).param("doctorId", owner.getId().toString()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].hasRetiredOffers").value(false));
    }

    private void assertClinicRejected(Long locationId) throws Exception {
        mvc.perform(createRequest(IN_CLINIC, locationId, CLINIC_START, 30).session(ownerSession))
                .andExpect(status().isBadRequest());
        assertNoAvailability(CLINIC_START);
    }

    private void assertNoAvailability(LocalTime start) {
        assertThat(availabilities.existsOverlappingAvailability(owner.getId(), date, start, start.plusMinutes(30)))
                .isFalse();
    }

    private long createAvailability(ConsultationMode mode, Long locationId, LocalTime start, int minutes) throws Exception {
        var created = expectAvailability(mvc.perform(createRequest(mode, locationId, start, minutes).session(ownerSession)),
                mode, locationId);
        Number id = JsonPath.read(created.andReturn().getResponse().getContentAsString(), "$.id");
        return id.longValue();
    }

    private ResultActions expectAvailability(ResultActions result, ConsultationMode mode, Long locationId) throws Exception {
        return result.andExpect(status().isOk())
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.doctor.id").value(is(owner.getId()), Long.class))
                .andExpect(jsonPath("$.date").value(date.toString()))
                .andExpect(jsonPath("$.consultationMode").value(mode.name()))
                .andExpect(locationId == null ? jsonPath("$.locationId").value(nullValue())
                        : jsonPath("$.locationId").value(is(locationId), Long.class));
    }

    private MockHttpServletRequestBuilder createRequest(ConsultationMode mode, Long locationId, LocalTime start, int minutes) {
        return post(AVAILABILITY).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(availabilityJson(mode, locationId, start, minutes));
    }

    private String availabilityJson(ConsultationMode mode, Long locationId, LocalTime start, int minutes) {
        var request = new DoctorAvailabilityRequest();
        request.setDoctorId(owner.getId());
        request.setDate(date);
        request.setStartTime(start);
        request.setEndTime(start.plusMinutes(minutes));
        request.setConsultationMode(mode);
        request.setLocationId(locationId);
        return mapper.writeValueAsString(request);
    }

    private List<Long> generate(long availabilityId, int expectedCount) throws Exception {
        var response = mvc.perform(post(GENERATE, availabilityId).session(ownerSession).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(expectedCount))
                .andReturn().getResponse().getContentAsString();
        List<Number> ids = JsonPath.read(response, "$[*].id");
        return ids.stream().map(Number::longValue).toList();
    }

    private List<SlotOffer> discover() throws Exception {
        var response = mvc.perform(get(DISCOVERY, owner.getId()).param("date", date.toString()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return List.of(mapper.readValue(response, SlotOffer[].class));
    }

    private void assertOfferTerms(SlotOffer offer, ConsultationMode mode, Long locationId, BigDecimal fee) {
        assertThat(offer.date()).isEqualTo(date);
        assertThat(offer.consultationMode()).isEqualTo(mode);
        assertThat(offer.locationId()).isEqualTo(locationId);
        assertThat(offer.fee()).isEqualTo(fee.toPlainString());
        assertThat(offer.offerVersion()).isNotNull();

        var stored = slots.findById(offer.slotId()).orElseThrow();
        assertThat(stored.getConsultationMode()).isEqualTo(mode);
        assertThat(stored.getLocation() == null ? null : stored.getLocation().getId()).isEqualTo(locationId);
        assertThat(stored.getFee()).isEqualByComparingTo(fee);
        assertThat(stored.getOfferVersion()).isEqualTo(offer.offerVersion());
    }

    private void setClinicActive(long clinicId, boolean active) throws Exception {
        mvc.perform(patch(CLINIC, owner.getId(), clinicId).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":%b}".formatted(active)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(active));
    }

    private ResultActions book(SlotOffer offer, MockHttpSession patient) throws Exception {
        var request = new BookingRequest(offer.slotId(), offer.date(), offer.offerVersion(), "Consultation");
        return mvc.perform(post(BOOKING).session(patient).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(request)));
    }

    private void assertStaleBooking(SlotOffer offer, MockHttpSession patient) throws Exception {
        book(offer, patient)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_CHANGED"));
    }

    private Doctor doctor() {
        var specialization = new Specialization();
        specialization.setName("availability-lifecycle-" + UUID.randomUUID());
        var doctor = new Doctor();
        doctor.setUser(user(Role.DOCTOR));
        doctor.setSpecialization(specializations.save(specialization));
        doctor.setVerificationStatus(VerificationStatus.VERIFIED);
        doctor.setVideoConsultationFee(VIDEO_FEE);
        return doctors.save(doctor);
    }

    private DoctorApplication application(Doctor doctor) {
        var application = new DoctorApplication();
        application.setUser(doctor.getUser());
        application.setSpecialization(doctor.getSpecialization());
        application.setFirstName("Availability");
        application.setLastName("Fixture");
        application.setQualification("MBBS");
        application.setExperience(5);
        application.setStatus(ApplicationStatus.APPROVED);
        return applications.saveAndFlush(application);
    }

    private DoctorLocation clinic(Doctor doctor, String name, BigDecimal fee, boolean active) {
        var details = new DoctorLocationService.ClinicDetails(name, "10 Main Street", null, "Central",
                "Kanpur", "Uttar Pradesh", "208001", "5550100", fee, active);
        return locationService.create(doctor.getId(), details, authentication(doctor.getUser()));
    }

    private MockHttpSession patientSession() {
        var patient = new Patient();
        patient.setUser(user(Role.PATIENT));
        patients.save(patient);
        return session(patient.getUser());
    }

    private User user(Role role) {
        var user = new User();
        user.setEmail("availability-lifecycle-" + UUID.randomUUID() + "@example.invalid");
        user.setRole(role);
        return users.save(user);
    }

    private static LocalAccount account(User user) {
        return new LocalAccount(user.getId(), user.getEmail());
    }

    private static Authentication authentication(User user) {
        var principal = new LocalAccount.PasswordPrincipal(account(user), "unused", user.getRole());
        return UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
    }

    private static MockHttpSession session(User user) {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication(user));
        var session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        return session;
    }
}
