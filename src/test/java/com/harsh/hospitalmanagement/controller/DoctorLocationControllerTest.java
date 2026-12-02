package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.dto.DoctorAvailabilityRequest;
import com.harsh.hospitalmanagement.entity.AppointmentSlot;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.DoctorLocation;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.AppointmentSlotOutcome;
import com.harsh.hospitalmanagement.enums.AppointmentStatus;
import com.harsh.hospitalmanagement.enums.AuditEventType;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.SlotStatus;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.AppointmentRepository;
import com.harsh.hospitalmanagement.repository.AppointmentSlotRepository;
import com.harsh.hospitalmanagement.repository.AuditLogRepository;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorLocationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.PatientRepository;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.service.AppointmentService;
import com.harsh.hospitalmanagement.service.AppointmentSlotService;
import com.harsh.hospitalmanagement.service.DoctorAvailabilityService;
import com.harsh.hospitalmanagement.service.DoctorLocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:doctor_location_api;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.open-in-view=false",
        "spring.sql.init.mode=never"
})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DoctorLocationControllerTest {

    private static final String LOCATIONS = "/api/doctors/{doctorId}/locations";
    private static final String CLINIC = LOCATIONS + "/{locationId}";
    private static final String VIDEO_FEE = "/api/doctors/{doctorId}/video-fee";
    private static final String PRACTICE_DISTRICT = "/api/doctors/{doctorId}/practice-district";
    private static final BigDecimal INITIAL_VIDEO_FEE = new BigDecimal("45.00");

    @Autowired private MockMvc mvc;
    @Autowired private UserRepository users;
    @Autowired private DoctorRepository doctors;
    @Autowired private DoctorApplicationRepository applications;
    @Autowired private SpecializationRepository specializations;
    @Autowired private DoctorLocationRepository locations;
    @Autowired private PatientRepository patients;
    @Autowired private AppointmentRepository appointments;
    @Autowired private AppointmentSlotRepository slots;
    @Autowired private AuditLogRepository auditLogs;
    @Autowired private DoctorLocationService locationService;
    @Autowired private DoctorAvailabilityService availabilityService;
    @Autowired private AppointmentSlotService slotService;
    @Autowired private AppointmentService appointmentService;
    @Autowired private PlatformTransactionManager transactionManager;

    private Doctor owner;
    private MockHttpSession ownerSession;

    @BeforeEach
    void createOwner() {
        owner = doctor();
        ownerSession = session(owner.getUser());
    }

    @Test
    void doctorCreatesClinicWithValidatedDtoAndLocationHeader() throws Exception {
        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(clinicJson("  Central Clinic  ", "25.50")))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", startsWith("/api/doctors/" + owner.getId() + "/locations/")))
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.clinicName").value("Central Clinic"))
                .andExpect(jsonPath("$.inClinicFee").value(25.50))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.doctor").doesNotExist())
                .andExpect(jsonPath("$.archived").doesNotExist());

        assertThat(locations.findAllByDoctor_IdAndActiveTrueAndArchivedFalseOrderByIdAsc(owner.getId()))
                .singleElement().satisfies(location -> assertThat(location.getClinicName()).isEqualTo("Central Clinic"));
    }

    @Test
    void clinicValidationReturnsFieldErrorsWithoutCreatingLocation() throws Exception {
        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(clinicJson(" ", "-1.00")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.errors.clinicName").exists())
                .andExpect(jsonPath("$.errors.inClinicFee").exists());

        assertThat(locations.findAllByDoctor_IdAndActiveTrueAndArchivedFalseOrderByIdAsc(owner.getId())).isEmpty();
    }

    @Test
    void persistsDistrictAcrossSameAreaEditsAndClearsItWhenClinicRelocatesWithoutDistrict() throws Exception {
        String payload = clinicJson("District Clinic", "25.50");
        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clinicJson("District Clinic", "25.50", 157)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.lgdDistrictCode").value(157));

        var clinic = locations.findAllByDoctor_IdAndActiveTrueAndArchivedFalseOrderByIdAsc(owner.getId()).getFirst();
        assertThat(clinic.getLgdDistrictCode()).isEqualTo(157);
        mvc.perform(put(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.replace("10 Main Street", "20 Main Street").replace("Uttar Pradesh", "UP")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("Uttar Pradesh"))
                .andExpect(jsonPath("$.lgdDistrictCode").value(157));

        mvc.perform(put(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.replace("Kanpur", "Lucknow").replace("208001", "226001")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lgdDistrictCode").doesNotExist());
        assertThat(locations.findById(clinic.getId()).orElseThrow().getLgdDistrictCode()).isNull();
    }

    @Test
    void rejectsUnknownAndMismatchedDistrictCodes() throws Exception {
        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clinicJson("District Clinic", "25.50", 999999)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Unknown LGD district code"));

        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clinicJson("District Clinic", "25.50", 157)
                                .replace("Uttar Pradesh", "Maharashtra")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("LGD district does not belong to the clinic state"));
        assertThat(locations.findAllByDoctor_IdAndActiveTrueAndArchivedFalseOrderByIdAsc(owner.getId())).isEmpty();
    }

    @Test
    void listsOnlyActiveUnarchivedClinicsBelongingToTheDoctor() throws Exception {
        var first = clinic(owner, "First clinic", true);
        clinic(owner, "Inactive clinic", false);
        var archived = clinic(owner, "Archived clinic", true);
        locationService.archive(owner.getId(), archived.getId(), authentication(owner.getUser()));
        clinic(doctor(), "Another doctor's clinic", true);
        var last = clinic(owner, "Second clinic", true);

        mvc.perform(get(LOCATIONS, owner.getId()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(first.getId().intValue()))
                .andExpect(jsonPath("$[1].id").value(last.getId().intValue()));
    }

    @Test
    void updatingOwnClinicCommitsDetailsAndRetiresItsOffers() throws Exception {
        var original = clinic(owner, "Original Clinic", true);
        var offer = offers(original, ConsultationMode.IN_CLINIC).getFirst();

        mvc.perform(put(CLINIC, owner.getId(), original.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(clinicJson("Updated Clinic", "50.00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clinicName").value("Updated Clinic"))
                .andExpect(jsonPath("$.inClinicFee").value(50.00));

        assertThat(locations.findById(original.getId()).orElseThrow().getClinicName()).isEqualTo("Updated Clinic");
        assertThat(slots.findById(offer.getId()).orElseThrow().isRetired()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"PENDING, VERIFIED", "REJECTED, VERIFIED", "APPROVED, UNVERIFIED"})
    void publicOffersHideDoctorsWhoLackApprovalOrVerification(ApplicationStatus status,
                                                             VerificationStatus verification) throws Exception {
        var offer = offers(null, ConsultationMode.VIDEO).getFirst();
        var v1Slot = v1Slot(13);
        saveApplication(status);
        owner.setVerificationStatus(verification);
        doctors.saveAndFlush(owner);

        assertThat(slots.findDiscoverableOffers(owner.getId(), offer.getDate())).isEmpty();
        assertThat(slots.isDiscoverableOffer(offer.getId())).isFalse();
        assertThat(slots.hasValidActiveOfferProvenance(offer.getId())).isFalse();
        assertThat(slots.isBookable(v1Slot.getId())).isFalse();
        assertThat(slotService.getDiscoverableOffers(owner.getId(), offer.getDate())).isEmpty();
        assertThat(slotService.getAvailableSlots(owner.getId(), v1Slot.getDate())).isEmpty();
        mvc.perform(get("/api/v2/discovery/doctors/{doctorId}/slots", owner.getId())
                        .param("date", offer.getDate().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/appointment-slots/available")
                        .param("doctorId", owner.getId().toString())
                        .param("date", v1Slot.getDate().toString())
                        .session(session(user(Role.PATIENT))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        var patient = new Patient();
        patient.setUser(user(Role.PATIENT));
        patients.save(patient);
        var actor = account(patient.getUser());
        assertThatThrownBy(() -> appointmentService.bookVersionedOffer(
                offer.getId(), offer.getDate(), offer.getOfferVersion(), "Unauthorized offer book", actor))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> appointmentService.bookAppointment(
                patient.getId(), owner.getId(), v1Slot.getId(), v1Slot.getDate(), "Unauthorized v1 book", actor))
                .isInstanceOf(ForbiddenException.class);
        assertThat(appointments.findByDoctor_User_IdOrderByCreatedAtDesc(owner.getUser().getId())).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"PENDING", "REJECTED"})
    void cancellationWithholdsAndRetiresOffersWhenApprovalIsNotApproved(ApplicationStatus postBookingStatus) {
        var application = saveApplication(ApplicationStatus.APPROVED);
        var v2Offer = offers(null, ConsultationMode.VIDEO).getFirst();
        var v1Slot = v1Slot(13);

        var patient = new Patient();
        patient.setUser(user(Role.PATIENT));
        patients.save(patient);
        var actor = account(patient.getUser());

        var v2Booking = appointmentService.bookVersionedOffer(
                v2Offer.getId(), v2Offer.getDate(), v2Offer.getOfferVersion(), "V2 visit", actor);
        var v1Booking = appointmentService.bookAppointment(
                patient.getId(), owner.getId(), v1Slot.getId(), v1Slot.getDate(), "V1 visit", actor);

        application.setStatus(postBookingStatus);
        applications.saveAndFlush(application);

        var cancelledV2 = appointmentService.cancelAppointment(v2Booking.getId(), actor, "ROLE_PATIENT", "Changed plan");
        var cancelledV1 = appointmentService.cancelAppointment(v1Booking.getId(), actor, "ROLE_PATIENT", "Changed plan");

        assertThat(cancelledV2.getCancellationSlotOutcome()).isEqualTo(AppointmentSlotOutcome.WITHHELD);
        assertThat(cancelledV1.getCancellationSlotOutcome()).isEqualTo(AppointmentSlotOutcome.WITHHELD);
        assertThat(slots.findById(v2Offer.getId()).orElseThrow().isRetired()).isTrue();
        assertThat(slots.findById(v1Slot.getId()).orElseThrow().isRetired()).isTrue();
        assertThat(slots.isDiscoverableOffer(v2Offer.getId())).isFalse();
        assertThat(slots.hasValidActiveOfferProvenance(v2Offer.getId())).isFalse();
        assertThat(slots.isBookable(v1Slot.getId())).isFalse();
        assertThat(slots.findDiscoverableOffers(owner.getId(), v2Offer.getDate())).isEmpty();
        assertThat(slotService.getAvailableSlots(owner.getId(), v1Slot.getDate())).isEmpty();
        assertThatThrownBy(() -> appointmentService.bookVersionedOffer(
                v2Offer.getId(), v2Offer.getDate(), v2Offer.getOfferVersion(), "Rebook unauthorized V2", actor))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> appointmentService.bookAppointment(
                patient.getId(), owner.getId(), v1Slot.getId(), v1Slot.getDate(), "Rebook unauthorized V1", actor))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void approvedVerifiedDoctorsPublishEligibleOffersAndPatientsCanBookThem() throws Exception {
        saveApplication(ApplicationStatus.APPROVED);
        var generated = offers(null, ConsultationMode.VIDEO);
        var offer = generated.getFirst();

        assertThat(slots.findDiscoverableOffers(owner.getId(), offer.getDate()))
                .extracting(AppointmentSlot::getId).containsExactlyElementsOf(generated.stream().map(AppointmentSlot::getId).toList());
        mvc.perform(get("/api/v2/discovery/doctors/{doctorId}/slots", owner.getId())
                        .param("date", offer.getDate().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(generated.size()));

        var patient = new Patient();
        patient.setUser(user(Role.PATIENT));
        patients.save(patient);
        var booking = appointmentService.bookVersionedOffer(offer.getId(), offer.getDate(),
                offer.getOfferVersion(), "Fixture booking", account(patient.getUser()));

        assertThat(appointments.findById(booking.getId()).orElseThrow().getStatus())
                .isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(slots.findDiscoverableOffers(owner.getId(), offer.getDate()))
                .extracting(AppointmentSlot::getId).doesNotContain(offer.getId());
    }

    @Test
    void archivingClinicRetiresOffersAndPreservesBookedAppointmentAndAudit() throws Exception {
        var clinic = clinic(owner, "Booked Clinic", true);
        var offers = offers(clinic, ConsultationMode.IN_CLINIC);
        var bookedOffer = offers.getFirst();
        var availableOffer = offers.getLast();
        var patient = new Patient();
        patient.setUser(user(Role.PATIENT));
        patients.save(patient);
        var actor = account(patient.getUser());
        var booking = appointmentService.bookVersionedOffer(bookedOffer.getId(), bookedOffer.getDate(),
                bookedOffer.getOfferVersion(), "Fixture booking", actor);

        mvc.perform(delete(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf()))
                .andExpect(status().isNoContent());

        var archived = locations.findById(clinic.getId()).orElseThrow();
        assertThat(archived.isArchived()).isTrue();
        assertThat(archived.isActive()).isFalse();
        assertThat(slots.findById(availableOffer.getId()).orElseThrow().isRetired()).isTrue();
        assertThat(slots.findById(bookedOffer.getId()).orElseThrow()).satisfies(slot -> {
            assertThat(slot.isRetired()).isTrue();
            assertThat(slot.getStatus()).isEqualTo(SlotStatus.BOOKED);
        });
        assertThat(appointments.findById(booking.getId()).orElseThrow()).satisfies(stored -> {
            assertThat(stored.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
            assertThat(stored.getSlot().getId()).isEqualTo(bookedOffer.getId());
            assertThat(stored.getClinicNameSnapshot()).isEqualTo("Booked Clinic");
        });
        assertThat(auditLogs.findByEntityNameAndEntityIdOrderByTimestampDesc("Appointment", booking.getId()))
                .singleElement().satisfies(log -> assertThat(log.getEventType())
                        .isEqualTo(AuditEventType.PATIENT_BOOKED_APPOINTMENT));
        assertThatThrownBy(() -> appointmentService.bookVersionedOffer(availableOffer.getId(), availableOffer.getDate(),
                availableOffer.getOfferVersion(), "Retired offer", actor))
                .isInstanceOfSatisfying(ConflictException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo("OFFER_CHANGED"));
    }

    @Test
    void clinicArchiveAndOfferRetirementRollBackTogether() {
        var clinic = clinic(owner, "Clinic in transaction", true);
        var offer = offers(clinic, ConsultationMode.IN_CLINIC).getFirst();

        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            locationService.archive(owner.getId(), clinic.getId(), authentication(owner.getUser()));
            assertThat(locations.findById(clinic.getId()).orElseThrow().isArchived()).isTrue();
            assertThat(slots.findById(offer.getId()).orElseThrow().isRetired()).isTrue();
            transaction.setRollbackOnly();
        });

        var stored = locations.findById(clinic.getId()).orElseThrow();
        assertThat(stored.isArchived()).isFalse();
        assertThat(stored.isActive()).isTrue();
        assertThat(slots.findById(offer.getId()).orElseThrow().isRetired()).isFalse();
    }

    @Test
    void archivedClinicCannotBeUpdated() throws Exception {
        var clinic = clinic(owner, "Archived Clinic", true);
        locationService.archive(owner.getId(), clinic.getId(), authentication(owner.getUser()));

        mvc.perform(put(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(clinicJson("Attempted edit", "5.00")))
                .andExpect(status().isConflict());
    }

    @Test
    void doctorCanSetVideoFeeToZeroAndOnlyVideoOffersRetire() throws Exception {
        var clinic = clinic(owner, "In-person Clinic", true);
        var clinicOffer = offers(clinic, ConsultationMode.IN_CLINIC).getFirst();
        var videoOffer = offers(null, ConsultationMode.VIDEO).getFirst();

        mvc.perform(put(VIDEO_FEE, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fee\":0}"))
                .andExpect(status().isNoContent());

        assertThat(doctors.findById(owner.getId()).orElseThrow().getVideoConsultationFee()).isEqualByComparingTo("0.00");
        assertThat(slots.findById(videoOffer.getId()).orElseThrow().isRetired()).isTrue();
        assertThat(slots.findById(clinicOffer.getId()).orElseThrow().isRetired()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"fee\":-0.01}", "{\"fee\":12.345}", "{\"fee\":10000000000.00}", "{}"})
    void rejectsInvalidVideoFeesWithoutChangingTheStoredFee(String payload) throws Exception {
        mvc.perform(put(VIDEO_FEE, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.fee").exists());

        assertThat(doctors.findById(owner.getId()).orElseThrow().getVideoConsultationFee())
                .isEqualByComparingTo(INITIAL_VIDEO_FEE);
    }

    @Test
    void rejectsNonNumericVideoFee() throws Exception {
        mvc.perform(put(VIDEO_FEE, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fee\":\"invalid\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void doctorCannotReadOrModifyAnotherDoctorsManagementResources() throws Exception {
        var clinic = clinic(owner, "Private management resource", true);
        var otherSession = session(doctor().getUser());

        mvc.perform(get(LOCATIONS, owner.getId()).session(otherSession)).andExpect(status().isForbidden());
        mvc.perform(put(CLINIC, owner.getId(), clinic.getId()).session(otherSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(clinicJson("Unauthorized edit", "5.00")))
                .andExpect(status().isForbidden());
        mvc.perform(put(VIDEO_FEE, owner.getId()).session(otherSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fee\":0}"))
                .andExpect(status().isForbidden());

        assertThat(locations.findById(clinic.getId()).orElseThrow().getClinicName())
                .isEqualTo("Private management resource");
    }

    @Test
    void adminCanListAndUpdateAnotherDoctorsClinic() throws Exception {
        var clinic = clinic(owner, "Clinic managed by admin", true);
        var adminSession = session(user(Role.ADMIN));

        mvc.perform(get(LOCATIONS, owner.getId()).session(adminSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(clinic.getId().intValue()));
        mvc.perform(put(CLINIC, owner.getId(), clinic.getId()).session(adminSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(clinicJson("Admin edit", "30.00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clinicName").value("Admin edit"));
    }

    @Test
    void patientCannotAccessAnyLocationOrFeeManagementRoute() throws Exception {
        var clinic = clinic(owner, "Existing Clinic", true);
        var patientSession = session(user(Role.PATIENT));
        var payload = clinicJson("Forbidden Clinic", "10.00");
        for (var request : List.of(
                get(LOCATIONS, owner.getId()),
                post(LOCATIONS, owner.getId()).contentType(MediaType.APPLICATION_JSON).content(payload),
                put(CLINIC, owner.getId(), clinic.getId()).contentType(MediaType.APPLICATION_JSON).content(payload),
                delete(CLINIC, owner.getId(), clinic.getId()),
                put(VIDEO_FEE, owner.getId()).contentType(MediaType.APPLICATION_JSON).content("{\"fee\":0}"))) {
            mvc.perform(request.session(patientSession).with(csrf())).andExpect(status().isForbidden());
        }
    }

    @Test
    void authenticationAndCsrfAreRequired() throws Exception {
        mvc.perform(get(LOCATIONS, owner.getId())).andExpect(status().isUnauthorized());
        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession)
                        .contentType(MediaType.APPLICATION_JSON).content(clinicJson("No CSRF", "10.00")))
                .andExpect(status().isForbidden());
        mvc.perform(put(VIDEO_FEE, owner.getId()).session(ownerSession).with(csrf().useInvalidToken())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fee\":0}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void missingClinicAndClinicFromAnotherDoctorReturnNotFound() throws Exception {
        var otherClinic = clinic(doctor(), "Other Clinic", true);

        mvc.perform(delete(CLINIC, owner.getId(), Long.MAX_VALUE).session(ownerSession).with(csrf()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Clinic not found for this doctor"));
        mvc.perform(delete(CLINIC, owner.getId(), otherClinic.getId()).session(ownerSession).with(csrf()))
                .andExpect(status().isNotFound());
        assertThat(locations.findById(otherClinic.getId()).orElseThrow().isArchived()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "not-a-number"})
    void rejectsInvalidClinicIds(String clinicId) throws Exception {
        mvc.perform(delete(CLINIC, owner.getId(), clinicId).session(ownerSession).with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void archiveRequiresClinicIdInPath() throws Exception {
        mvc.perform(delete(LOCATIONS, owner.getId()).session(ownerSession).with(csrf()))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    void includeInactiveListsInactiveNonArchivedClinicsWithoutLeakingArchivedOrForeignClinics() throws Exception {
        var first = clinic(owner, "First clinic", true);
        var inactive = clinic(owner, "Draft inactive clinic", false);
        var archived = clinic(owner, "Archived clinic", true);
        locationService.archive(owner.getId(), archived.getId(), authentication(owner.getUser()));
        clinic(doctor(), "Another doctor's clinic", false);

        mvc.perform(get(LOCATIONS, owner.getId()).param("includeInactive", "true").session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(first.getId().intValue()))
                .andExpect(jsonPath("$[1].id").value(inactive.getId().intValue()))
                .andExpect(jsonPath("$[1].active").value(false));

        mvc.perform(get(LOCATIONS, owner.getId()).param("includeInactive", "invalid").session(ownerSession))
                .andExpect(status().isBadRequest());
    }

    @Test
    void getSingleClinicReturnsOwnedNonArchivedClinicAndEnforcesOwnership() throws Exception {
        var inactive = clinic(owner, "Inactive clinic", false);
        var archived = clinic(owner, "Archived clinic", true);
        locationService.archive(owner.getId(), archived.getId(), authentication(owner.getUser()));
        var foreignClinic = clinic(doctor(), "Foreign clinic", true);
        var otherDoctorSession = session(doctor().getUser());
        var adminSession = session(user(Role.ADMIN));
        var patientSession = session(user(Role.PATIENT));

        mvc.perform(get(CLINIC, owner.getId(), inactive.getId()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(inactive.getId().intValue()))
                .andExpect(jsonPath("$.active").value(false));

        mvc.perform(get(CLINIC, owner.getId(), inactive.getId()).session(adminSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(inactive.getId().intValue()));

        mvc.perform(get(CLINIC, owner.getId(), archived.getId()).session(ownerSession))
                .andExpect(status().isNotFound());
        mvc.perform(get(CLINIC, owner.getId(), foreignClinic.getId()).session(ownerSession))
                .andExpect(status().isNotFound());
        mvc.perform(get(CLINIC, owner.getId(), inactive.getId()).session(otherDoctorSession))
                .andExpect(status().isForbidden());
        mvc.perform(get(CLINIC, owner.getId(), inactive.getId()).session(patientSession))
                .andExpect(status().isForbidden());
        mvc.perform(get(CLINIC, owner.getId(), inactive.getId()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(CLINIC, owner.getId(), 0).session(ownerSession))
                .andExpect(status().isBadRequest());
    }

    @Test
    void patchClinicPreservesDistrictAndValidatesPartialUpdatesAndOwnership() throws Exception {
        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clinicJson("Patch Clinic", "30.00", 157)))
                .andExpect(status().isCreated());
        var clinic = locations.findAllByDoctor_IdAndActiveTrueAndArchivedFalseOrderByIdAsc(owner.getId()).getFirst();
        var offer = offers(clinic, ConsultationMode.IN_CLINIC).getFirst();

        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicName": "  Patched Clinic  ",
                                  "addressLine1": "25 Main Street",
                                  "state": "UP",
                                  "contactPhone": "+91 98765-43210",
                                  "inClinicFee": 45.00,
                                  "active": false
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clinicName").value("Patched Clinic"))
                .andExpect(jsonPath("$.addressLine1").value("25 Main Street"))
                .andExpect(jsonPath("$.state").value("Uttar Pradesh"))
                .andExpect(jsonPath("$.contactPhone").value("+919876543210"))
                .andExpect(jsonPath("$.inClinicFee").value(45.00))
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.lgdDistrictCode").value(157));
        assertThat(slots.findById(offer.getId()).orElseThrow().isRetired()).isTrue();

        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "state": "Maharashtra"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("LGD district does not belong to the clinic state"));

        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "city": "Lucknow",
                                  "postalCode": "226001"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.city").value("Lucknow"))
                .andExpect(jsonPath("$.postalCode").value("226001"))
                .andExpect(jsonPath("$.lgdDistrictCode").doesNotExist());

        var otherSession = session(doctor().getUser());
        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(otherSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":true}"))
                .andExpect(status().isForbidden());
        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":true}"))
                .andExpect(status().isForbidden());

        locationService.archive(owner.getId(), clinic.getId(), authentication(owner.getUser()));
        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":true}"))
                .andExpect(status().isConflict());
    }

    @Test
    void validatesCanonicalStateSixDigitIndianPinAndNormalizedPhoneNumbers() throws Exception {
        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clinicJson("Alias State Clinic", "25.00")
                                .replace("\"Uttar Pradesh\"", "\"UP\"")
                                .replace("\"208001\"", "\" 208001 \"")
                                .replace("\"5550100\"", "\"(020) 2555-0100\"")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("Uttar Pradesh"))
                .andExpect(jsonPath("$.postalCode").value("208001"))
                .andExpect(jsonPath("$.contactPhone").value("02025550100"));

        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clinicJson("Bad State Clinic", "25.00").replace("Uttar Pradesh", "Atlantis")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Select a valid Indian state or union territory"));

        for (String badPin : List.of("000001", "20800", "2080012", "20800A")) {
            mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(clinicJson("Bad Pin Clinic", "25.00").replace("208001", badPin)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors.postalCode").exists());
        }

        for (String badPhone : List.of("12345", "abc-123456", "-------")) {
            mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(clinicJson("Bad Phone Clinic", "25.00").replace("5550100", badPhone)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors.contactPhone").exists());
        }

        for (String malformedNormalizedPhone : List.of("00000000", "+91 12345")) {
            mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(clinicJson("Malformed Normalized Phone Clinic", "25.00")
                                    .replace("5550100", malformedNormalizedPhone)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors.contactPhone").exists());
        }

        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clinicJson("Parenthesized India Phone Clinic", "25.00")
                                .replace("\"5550100\"", "\"(+91) 9876543210\"")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.contactPhone").value("+919876543210"));
    }

    @Test
    void doctorMeAndPracticeDistrictUpdateEnforceOwnershipApprovalAndSecurity() throws Exception {
        mvc.perform(get("/api/doctors/me").session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.id").value(owner.getId().intValue()))
                .andExpect(jsonPath("$.verificationStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.videoConsultationFee").value(45.00))
                .andExpect(jsonPath("$.practiceDistrictCode").doesNotExist())
                .andExpect(jsonPath("$.idProofDocumentPath").doesNotExist())
                .andExpect(jsonPath("$.qualificationDocumentPath").doesNotExist());

        mvc.perform(put(PRACTICE_DISTRICT, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"practiceStateCode\":9,\"practiceDistrictCode\":157}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PRACTICE_DISTRICT_UNSUPPORTED"));

        var app = saveApplication(ApplicationStatus.APPROVED);
        app.setPracticeLgdDistrictCode(157);
        applications.saveAndFlush(app);

        mvc.perform(get("/api/doctors/me").session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.practiceStateCode").value(9))
                .andExpect(jsonPath("$.practiceStateName").value("Uttar Pradesh"))
                .andExpect(jsonPath("$.practiceDistrictCode").value(157))
                .andExpect(jsonPath("$.practiceDistrictName").value("Kanpur Nagar"))
                .andExpect(jsonPath("$.applicationStatus").value("APPROVED"));

        mvc.perform(put(PRACTICE_DISTRICT, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"practiceStateCode\":27,\"practiceDistrictCode\":157}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Practice district does not belong to the selected state"));

        mvc.perform(put(PRACTICE_DISTRICT, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"practiceStateCode\":9,\"practiceDistrictCode\":156}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.practiceStateCode").value(9))
                .andExpect(jsonPath("$.practiceDistrictCode").value(156));

        mvc.perform(get("/api/doctors/me").session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.practiceDistrictCode").value(156));

        var adminSession = session(user(Role.ADMIN));
        var otherDoctorSession = session(doctor().getUser());
        var patientSession = session(user(Role.PATIENT));

        mvc.perform(put(PRACTICE_DISTRICT, owner.getId()).session(adminSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"practiceStateCode\":9,\"practiceDistrictCode\":157}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.practiceDistrictCode").value(157));

        mvc.perform(put(PRACTICE_DISTRICT, owner.getId()).session(otherDoctorSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"practiceStateCode\":9,\"practiceDistrictCode\":156}"))
                .andExpect(status().isForbidden());
        mvc.perform(put(PRACTICE_DISTRICT, owner.getId()).session(patientSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"practiceStateCode\":9,\"practiceDistrictCode\":156}"))
                .andExpect(status().isForbidden());
        mvc.perform(put(PRACTICE_DISTRICT, owner.getId()).session(ownerSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"practiceStateCode\":9,\"practiceDistrictCode\":156}"))
                .andExpect(status().isForbidden());
        mvc.perform(put(PRACTICE_DISTRICT, owner.getId()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"practiceStateCode\":9,\"practiceDistrictCode\":156}"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/api/doctors/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/doctors/me").session(patientSession)).andExpect(status().isForbidden());
        mvc.perform(get("/api/doctors/me").session(adminSession)).andExpect(status().isForbidden());

        var clinic = clinic(owner, "Rejected Check Clinic", true);
        app.setStatus(ApplicationStatus.REJECTED);
        applications.saveAndFlush(app);

        mvc.perform(put(PRACTICE_DISTRICT, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"practiceStateCode\":9,\"practiceDistrictCode\":156}"))
                .andExpect(status().isForbidden());
        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clinicName\":\"Blocked Update\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void appliesSensitiveHeadersConsistentlyAndReturnsJsonForTypeMismatchErrors() throws Exception {
        var createdClinic = clinic(owner, "Headers Clinic", true);

        mvc.perform(get(LOCATIONS, owner.getId()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

        mvc.perform(get(CLINIC, owner.getId(), createdClinic.getId()).session(ownerSession))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

        mvc.perform(patch(CLINIC, owner.getId(), createdClinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clinicName\":\"Headers Patched\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

        mvc.perform(put(VIDEO_FEE, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fee\":100}"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"));

        mvc.perform(delete(CLINIC, owner.getId(), createdClinic.getId()).session(ownerSession).with(csrf()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"));

        for (var badRequest : List.of(
                get(LOCATIONS, "not-a-number").session(ownerSession),
                get(CLINIC, owner.getId(), "not-a-number").session(ownerSession),
                get(LOCATIONS, owner.getId()).param("includeInactive", "invalid").session(ownerSession),
                put(PRACTICE_DISTRICT, "not-a-number").session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"practiceStateCode\":9,\"practiceDistrictCode\":157}"))) {
            mvc.perform(badRequest)
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(header().string("Pragma", "no-cache"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(jsonPath("$.status").value(400))
                    .andExpect(jsonPath("$.message").value(startsWith("Invalid value for parameter '")));
        }
    }

    @Test
    void putAndPatchEnforceConsistentStateAndBlankValidation() throws Exception {
        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clinicJson("Consistent State Clinic", "30.00", 157)))
                .andExpect(status().isCreated());
        var clinic = locations.findAllByDoctor_IdAndActiveTrueAndArchivedFalseOrderByIdAsc(owner.getId()).getFirst();

        // Same locality/city/PIN with only state changed to Maharashtra must reject on PUT just like PATCH.
        mvc.perform(put(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clinicJson("Consistent State Clinic", "30.00")
                                .replace("Uttar Pradesh", "Maharashtra")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("LGD district does not belong to the clinic state"));

        // Blank PATCH strings fail bean validation with field errors matching POST/PUT.
        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clinicName\":\"   \",\"locality\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.errors.clinicName").exists())
                .andExpect(jsonPath("$.errors.locality").exists());
    }

    @Test
    void legacyClinicCanBeDeactivatedSafelyWithoutBlockingOnUncanonicalState() throws Exception {
        DoctorLocation legacyClinic = new DoctorLocation();
        legacyClinic.setDoctor(owner);
        legacyClinic.setClinicName("Legacy Clinic");
        legacyClinic.setAddressLine1("1 Old Road");
        legacyClinic.setLocality("Central");
        legacyClinic.setCity("Kanpur");
        legacyClinic.setState("Legacy-Uncanonical-State");
        legacyClinic.setPostalCode("208001");
        legacyClinic.setContactPhone("5550100");
        legacyClinic.setInClinicFee(new BigDecimal("40.00"));
        legacyClinic.setActive(true);
        legacyClinic.setArchived(false);
        legacyClinic = locations.saveAndFlush(legacyClinic);
        var offer = offers(legacyClinic, ConsultationMode.IN_CLINIC).getFirst();

        mvc.perform(patch(CLINIC, owner.getId(), legacyClinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.state").value("Legacy-Uncanonical-State"));
        assertThat(slots.findById(offer.getId()).orElseThrow().isRetired()).isTrue();

        mvc.perform(patch(CLINIC, owner.getId(), legacyClinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Select a valid Indian state or union territory"));
    }

    @Test
    void emptyAndNoOpPatchRequestsDoNotRetireClinicOffers() throws Exception {
        var clinic = clinic(owner, "No-Op Clinic", true);
        var offer = offers(clinic, ConsultationMode.IN_CLINIC).getFirst();

        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clinicName").value("No-Op Clinic"));
        assertThat(slots.findById(offer.getId()).orElseThrow().isRetired()).isFalse();

        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicName": "  No-Op Clinic ",
                                  "state": "UP",
                                  "inClinicFee": 25.0,
                                  "active": true
                                }
                                """))
                .andExpect(status().isOk());
        assertThat(slots.findById(offer.getId()).orElseThrow().isRetired()).isFalse();

        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"inClinicFee\": 30.00}"))
                .andExpect(status().isOk());
        assertThat(slots.findById(offer.getId()).orElseThrow().isRetired()).isTrue();
    }

    @Test
    void rejectsFractionalOrNonIntegerDistrictCodesAndNulCharacters() throws Exception {
        saveApplication(ApplicationStatus.APPROVED);
        var clinic = clinic(owner, "Strict Payload Clinic", true);

        mvc.perform(put(PRACTICE_DISTRICT, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "practiceStateCode": 9.5,
                                  "practiceDistrictCode": 157
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid request body"));

        mvc.perform(patch(CLINIC, owner.getId(), clinic.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "lgdDistrictCode": "157"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid request body"));

        mvc.perform(post(LOCATIONS, owner.getId()).session(ownerSession).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicName": "Clinic\\u0000One",
                                  "addressLine1": "10 Main Street",
                                  "locality": "Central",
                                  "city": "Kanpur",
                                  "state": "Uttar Pradesh",
                                  "postalCode": "208001",
                                  "contactPhone": "5550100",
                                  "inClinicFee": 25.00,
                                  "active": true
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Clinic name cannot contain NUL characters"));
    }

    private DoctorApplication saveApplication(ApplicationStatus status) {
        var application = new DoctorApplication();
        application.setUser(owner.getUser());
        application.setSpecialization(owner.getSpecialization());
        application.setFirstName("Practice");
        application.setLastName("Fixture");
        application.setQualification("MBBS");
        application.setExperience(5);
        application.setStatus(status);
        return applications.saveAndFlush(application);
    }

    private Doctor doctor() {
        var specialization = new Specialization();
        specialization.setName("location-test-" + UUID.randomUUID());
        var doctor = new Doctor();
        doctor.setUser(user(Role.DOCTOR));
        doctor.setSpecialization(specializations.save(specialization));
        doctor.setVerificationStatus(VerificationStatus.VERIFIED);
        doctor.setVideoConsultationFee(INITIAL_VIDEO_FEE);
        return doctors.save(doctor);
    }

    private User user(Role role) {
        var user = new User();
        user.setEmail("location-test-" + UUID.randomUUID() + "@example.invalid");
        user.setRole(role);
        return users.save(user);
    }

    private DoctorLocation clinic(Doctor doctor, String name, boolean active) {
        var details = new DoctorLocationService.ClinicDetails(name, "10 Main Street", null, "Central",
                "Kanpur", "Uttar Pradesh", "208001", "5550100", new BigDecimal("25.00"), active);
        return locationService.create(doctor.getId(), details, authentication(doctor.getUser()));
    }

    private List<AppointmentSlot> offers(DoctorLocation clinic, ConsultationMode mode) {
        var request = new DoctorAvailabilityRequest();
        request.setDoctorId(owner.getId());
        request.setDate(LocalDate.now().plusDays(2));
        request.setStartTime(mode == ConsultationMode.VIDEO ? LocalTime.of(11, 0) : LocalTime.of(9, 0));
        request.setEndTime(request.getStartTime().plusHours(1));
        request.setLocationId(clinic == null ? null : clinic.getId());
        request.setConsultationMode(mode);
        var actor = account(owner.getUser());
        var availability = availabilityService.createAvailability(request, actor, false);
        return slotService.generateSlots(availability.getId(), actor, false);
    }

    private AppointmentSlot v1Slot(int startHour) {
        var request = new DoctorAvailabilityRequest();
        request.setDoctorId(owner.getId());
        request.setDate(LocalDate.now().plusDays(2));
        request.setStartTime(LocalTime.of(startHour, 0));
        request.setEndTime(LocalTime.of(startHour + 1, 0));
        var actor = account(owner.getUser());
        var availability = availabilityService.createAvailability(request, actor, false);
        return slotService.generateSlots(availability.getId(), actor, false).getFirst();
    }

    private static String clinicJson(String name, String fee) {
        return clinicJson(name, fee, null);
    }

    private static String clinicJson(String name, String fee, Integer districtCode) {
        return """
                {
                  "clinicName": "%s",
                  "addressLine1": "10 Main Street",
                  "locality": "Central",
                  "city": "Kanpur",
                  "state": "Uttar Pradesh",
                  "postalCode": "208001",
                  "contactPhone": "5550100",
                  "inClinicFee": %s,
                  "active": true%s
                }
                """.formatted(name, fee, districtCode == null ? "" : ",\n  \"lgdDistrictCode\": " + districtCode);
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
