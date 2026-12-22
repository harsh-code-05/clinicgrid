package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.controller.AppointmentController;
import com.harsh.hospitalmanagement.dto.DoctorAvailabilityRequest;
import com.harsh.hospitalmanagement.entity.Appointment;
import com.harsh.hospitalmanagement.entity.AppointmentSlot;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorAvailability;
import com.harsh.hospitalmanagement.entity.DoctorVerificationDocument;
import com.harsh.hospitalmanagement.entity.DoctorVerificationHistory;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.AppointmentStatus;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.AuditEventType;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.SlotStatus;
import com.harsh.hospitalmanagement.enums.VerificationActorRole;
import com.harsh.hospitalmanagement.enums.VerificationDocumentKind;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.AppointmentRepository;
import com.harsh.hospitalmanagement.repository.AppointmentSlotRepository;
import com.harsh.hospitalmanagement.repository.DoctorVerificationDocumentRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.storage.DocumentKey;
import com.harsh.hospitalmanagement.storage.DocumentStorage;
import com.harsh.hospitalmanagement.storage.VerificationImageValidator;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.EmbeddedDatabaseConnection;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop", showSql = false)
@AutoConfigureTestDatabase(connection = EmbeddedDatabaseConnection.H2,
        replace = AutoConfigureTestDatabase.Replace.ANY)
@Import({DoctorAvailabilityService.class, AppointmentSlotService.class, AppointmentService.class, BillService.class,
        DoctorLocationService.class, DoctorManagementAccess.class, DoctorVerificationService.class,
        LgdDistrictDirectory.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ScheduleReconciliationTest {

    @Autowired private BillService billing;
    private LocalAccount admin;
    private final LocalDate day = LocalDate.now().plusDays(2);

    @Autowired
    private DoctorAvailabilityService availabilityService;
    @Autowired
    private AppointmentSlotService slotService;
    @Autowired
    private AppointmentService appointmentService;
    @Autowired
    private DoctorLocationService locationService;
    @Autowired
    private DoctorVerificationService verificationService;
    @Autowired
    private AppointmentSlotRepository slotRepository;
    @Autowired
    private AppointmentRepository appointmentRepository;
    @Autowired
    private DoctorVerificationDocumentRepository documentRepository;
    @Autowired
    private UserRepository userRepository;

    @org.junit.jupiter.api.BeforeEach
    void ensureAdminAccount() {
        admin = transaction(() -> userRepository.findByEmail("admin@test.invalid")
                .map(user -> new LocalAccount(user.getId(), user.getEmail()))
                .orElseGet(() -> {
                    User u = new User();
                    u.setEmail("admin@test.invalid");
                    u.setRole(Role.ADMIN);
                    entityManager.persist(u);
                    return account(u);
                }));
    }
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @MockitoBean
    private AuditLogService auditLogService;
    @MockitoBean
    private DocumentStorage documentStorage;

    @Test
    void clinicEditReissuesSlotAndRejectsTheOldOfferWithoutChangingBookedSnapshots() {
        Doctor doctor = doctor();
        Patient patient = patient();
        transaction(() -> {
            entityManager.find(Doctor.class, doctor.getId()).setVerificationStatus(VerificationStatus.VERIFIED);
            return null;
        });
        var authentication = authentication(doctor.getUser());
        var clinic = locationService.create(doctor.getId(), clinic("Original clinic", "10.00"), authentication);
        var availability = request(doctor, day, "09:00", "09:30");
        availability.setConsultationMode(ConsultationMode.IN_CLINIC);
        availability.setLocationId(clinic.getId());
        var window = availabilityService.createAvailability(availability, account(doctor.getUser()), false);
        var original = generate(window).getFirst();
        assertThat(original.getOfferVersion()).isNotNull();
        assertThat(slotService.getAvailableSlots(doctor.getId(), day)).isEmpty();

        locationService.update(doctor.getId(), clinic.getId(), clinic("Repriced clinic", "20.00"), authentication);
        var replacement = generate(window).getFirst();
        assertThat(replacement.getId()).isEqualTo(original.getId());
        assertThat(replacement.getOfferVersion()).isNotEqualTo(original.getOfferVersion());
        assertThat(slotService.getDiscoverableOffers(doctor.getId(), day))
                .extracting(AppointmentSlot::getOfferVersion).containsExactly(replacement.getOfferVersion());
        assertThatThrownBy(() -> appointmentService.bookVersionedOffer(
                original.getId(), day, original.getOfferVersion(), "Test", account(patient.getUser())))
                .isInstanceOfSatisfying(ConflictException.class, error -> assertThat(error.getCode()).isEqualTo("OFFER_CHANGED"));

        var booked = appointmentService.bookVersionedOffer(
                replacement.getId(), day, replacement.getOfferVersion(), "Test", account(patient.getUser()));
        locationService.archive(doctor.getId(), clinic.getId(), authentication);
        transaction(() -> {
            var stored = entityManager.find(Appointment.class, booked.getId());
            assertThat(stored.getSlot().getStatus()).isEqualTo(SlotStatus.BOOKED);
            assertThat(stored.getClinicNameSnapshot()).isEqualTo("Repriced clinic");
            assertThat(stored.getConsultationFee()).isEqualByComparingTo("20.00");
            assertThat(stored.getOfferVersion()).isEqualTo(replacement.getOfferVersion());
            return null;
        });
    }

    private DoctorLocationService.ClinicDetails clinic(String name, String fee) {
        return new DoctorLocationService.ClinicDetails(name, "123 Main Road", null, "Central",
                "Pune", "Maharashtra", "411001", "0205550100", new BigDecimal(fee), true);
    }

    @Test
    void verificationRecordsPrincipalDerivedActorsAndRestrictsDocumentAccess() throws java.io.IOException {
        Doctor doctor = doctor();
        transaction(() -> {
            entityManager.find(Doctor.class, doctor.getId()).setVerificationStatus(VerificationStatus.UNVERIFIED);
            return null;
        });
        var owner = authentication(doctor.getUser());
        var otherDoctor = authentication(doctor().getUser());
        var admin = authentication(transaction(() -> user(Role.ADMIN)));
        UUID idUuid = UUID.randomUUID();
        UUID qualUuid = UUID.randomUUID();
        String idKey = new DocumentKey(doctor.getId(), DoctorVerificationService.DocumentKind.ID_PROOF, idUuid).toString();
        String qualificationKey = new DocumentKey(
                doctor.getId(), DoctorVerificationService.DocumentKind.QUALIFICATION, qualUuid).toString();
        var pngImage = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        pngImage.setRGB(3, 3, Color.CYAN.getRGB());
        var pngOut = new ByteArrayOutputStream();
        try (var imgStream = new MemoryCacheImageOutputStream(pngOut)) {
            ImageIO.write(pngImage, "png", imgStream);
        }
        var validatedPng = new VerificationImageValidator().validate(
                "image/png", new ByteArrayInputStream(pngOut.toByteArray()));
        org.mockito.Mockito.when(documentStorage.exists(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        org.mockito.Mockito.when(documentStorage.read(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation ->
                new DocumentStorage.ReadDocument("image/png", "evidence.png", validatedPng.copyBytes()));
        transaction(() -> {
            Doctor attached = entityManager.find(Doctor.class, doctor.getId());
            documentRepository.save(new DoctorVerificationDocument(
                    idUuid, attached, VerificationDocumentKind.ID_PROOF, idKey,
                    validatedPng.contentType(), validatedPng.size(), validatedPng.sha256Hex(), java.time.Instant.now()));
            documentRepository.save(new DoctorVerificationDocument(
                    qualUuid, attached, VerificationDocumentKind.QUALIFICATION, qualificationKey,
                    validatedPng.contentType(), validatedPng.size(), validatedPng.sha256Hex(), java.time.Instant.now()));
            return null;
        });
        verificationService.replaceCredentials(doctor.getId(),
                new DoctorVerificationService.Credentials("REG-42", "Council", 2020, idKey, qualificationKey), owner);

        assertThatThrownBy(() -> verificationService.authorizedDocumentKey(
                doctor.getId(), DoctorVerificationService.DocumentKind.ID_PROOF, otherDoctor))
                .isInstanceOf(ForbiddenException.class);
        assertThat(verificationService.authorizedDocumentKey(
                doctor.getId(), DoctorVerificationService.DocumentKind.ID_PROOF, admin)).isEqualTo(idKey);

        verificationService.transition(doctor.getId(), VerificationStatus.SUBMITTED, null, owner);
        String submittedVersion = verificationService.getVerification(doctor.getId(), admin).reviewVersion();
        verificationService.transition(doctor.getId(), VerificationStatus.UNDER_REVIEW, null, submittedVersion, admin);
        String reviewVersion = verificationService.getVerification(doctor.getId(), admin).reviewVersion();
        verificationService.transition(doctor.getId(), VerificationStatus.VERIFIED, null, reviewVersion, admin);

        transaction(() -> {
            assertThat(entityManager.find(Doctor.class, doctor.getId()).getVerificationStatus())
                    .isEqualTo(VerificationStatus.VERIFIED);
            var events = entityManager.createQuery("""
                    SELECT h FROM DoctorVerificationHistory h WHERE h.doctor.id = :doctorId ORDER BY h.id
                    """, DoctorVerificationHistory.class).setParameter("doctorId", doctor.getId()).getResultList();
            assertThat(events).extracting(DoctorVerificationHistory::getActorRole)
                    .containsExactly(VerificationActorRole.DOCTOR, VerificationActorRole.ADMIN, VerificationActorRole.ADMIN);
            assertThat(events.getFirst().getActorUser().getId()).isEqualTo(doctor.getUser().getId());
            assertThat(events.getFirst().getEvidenceMetadata()).containsKeys("idProofVersion", "qualificationVersion");
            return null;
        });
    }

    private UsernamePasswordAuthenticationToken authentication(User user) {
        var principal = new LocalAccount.PasswordPrincipal(account(user), "unused", user.getRole());
        return UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
    }

    @ParameterizedTest
    @EnumSource(ConsultationMode.class)
    void containedBookingAllowsAnEditInItsOriginalModeAndLocation(ConsultationMode mode) {
        Doctor doctor = doctor();
        Patient patient = patient();
        Long clinicId = createClinicAndSetVideoFee(doctor);
        var proposed = request(doctor, day, "09:00", "10:30");
        proposed.setConsultationMode(mode);
        proposed.setLocationId(mode == ConsultationMode.IN_CLINIC ? clinicId : null);
        var window = availabilityService.createAvailability(proposed, admin, true);
        var bookedSlot = generate(window).get(1);
        var booking = transaction(() -> {
            AppointmentSlot stored = entityManager.find(AppointmentSlot.class, bookedSlot.getId());
            stored.setStatus(SlotStatus.BOOKED);
            return storeAppointment(patient, stored, AppointmentStatus.CONFIRMED);
        });

        proposed.setStartTime(LocalTime.of(9, 30));
        proposed.setEndTime(LocalTime.of(10, 0));
        var updated = availabilityService.updateAvailability(window.getId(), proposed, admin, true);
        assertThat(updated.getRevision()).isEqualTo(1);
        assertThat(updated.getConsultationMode()).isEqualTo(mode);

        proposed.setConsultationMode(mode == ConsultationMode.IN_CLINIC ? ConsultationMode.VIDEO : ConsultationMode.IN_CLINIC);
        proposed.setLocationId(mode == ConsultationMode.VIDEO ? clinicId : null);
        assertThatThrownBy(() -> availabilityService.updateAvailability(window.getId(), proposed, admin, true))
                .isInstanceOf(ConflictException.class).hasMessageContaining("original doctor, mode and location");

        if (mode == ConsultationMode.IN_CLINIC) {
            var otherClinic = locationService.create(doctor.getId(), clinic("Other clinic", "10.00"),
                    authentication(doctor.getUser()));
            proposed.setConsultationMode(ConsultationMode.IN_CLINIC);
            proposed.setLocationId(otherClinic.getId());
            assertThatThrownBy(() -> availabilityService.updateAvailability(window.getId(), proposed, admin, true))
                    .isInstanceOf(ConflictException.class).hasMessageContaining("original doctor, mode and location");
        }

        var storedBooking = appointmentRepository.findById(booking.getId()).orElseThrow();
        assertThat(storedBooking.getSlot().getId()).isEqualTo(bookedSlot.getId());
        assertThat(storedBooking.getSlot().getStatus()).isEqualTo(SlotStatus.BOOKED);
        assertThat(storedBooking.getConsultationMode()).isEqualTo(mode);
    }

    @Test
    void truncationRejectsBookingOutsideTheProposedIntervalEvenOnAnOlderRevision() {
        Doctor doctor = doctor();
        var window = create(doctor, "09:00", "11:00");
        var booking = book(patient(), doctor, generate(window).getLast());
        var widened = edit(window, "08:30", "11:00");
        assertThat(widened.getRevision()).isEqualTo(1);

        assertThatThrownBy(() -> edit(window, "08:30", "10:00"))
                .isInstanceOf(ConflictException.class).hasMessageContaining("must contain");
        assertThat(availabilityService.getAvailabilityById(window.getId()).getEndTime()).isEqualTo(LocalTime.of(11, 0));
        var stored = appointmentRepository.findById(booking.getId()).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(stored.getSlot().getId()).isEqualTo(booking.getSlot().getId());
        assertThat(stored.getSlot().getStatus()).isEqualTo(SlotStatus.BOOKED);
        assertThat(stored.getSlot().getAvailabilityRevision()).isZero();
    }

    @ParameterizedTest
    @EnumSource(ConsultationMode.class)
    void legacyConfirmedBookingBlocksClassificationUntilReconciled(ConsultationMode mode) {
        Doctor doctor = doctor();
        Long clinicId = createClinicAndSetVideoFee(doctor);
        var window = create(doctor, "09:00", "10:00");
        var booking = book(patient(), doctor, generate(window).getFirst());
        var proposed = request(doctor, day, "09:00", "10:00");
        proposed.setConsultationMode(mode);
        proposed.setLocationId(mode == ConsultationMode.IN_CLINIC ? clinicId : null);

        assertThatThrownBy(() -> availabilityService.updateAvailability(window.getId(), proposed, admin, true))
                .isInstanceOf(ConflictException.class).hasMessageContaining("Legacy confirmed appointments must be reconciled");
        assertThat(availabilityService.getAvailabilityById(window.getId()).getRevision()).isZero();
        var stored = appointmentRepository.findById(booking.getId()).orElseThrow();
        assertThat(stored.getLocation()).isNull();
        assertThat(stored.getConsultationMode()).isNull();
        assertThat(stored.getSlot().getId()).isEqualTo(booking.getSlot().getId());
        assertThat(stored.getSlot().isRetired()).isFalse();
    }

    @Test
    void reassignmentWithOnlyTerminalSourceBookingsStillChecksTheTargetSchedule() {
        Doctor source = doctor();
        Doctor target = doctor();
        var window = create(source, "09:00", "10:00");
        Patient patient = patient();
        var booking = book(patient, source, generate(window).getFirst());
        appointmentService.cancelAppointment(booking.getId(), account(patient.getUser()), "ROLE_PATIENT");
        create(target, "09:00", "10:00");

        assertThatThrownBy(() -> availabilityService.updateAvailability(window.getId(),
                request(target, day, "09:00", "10:00"), admin, true))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("already has availability");
        var moved = availabilityService.updateAvailability(window.getId(),
                request(target, day, "10:00", "11:00"), admin, true);
        assertThat(moved.getDoctor().getId()).isEqualTo(target.getId());
        var stored = appointmentRepository.findById(booking.getId()).orElseThrow();
        assertThat(stored.getDoctor().getId()).isEqualTo(source.getId());
        assertThat(stored.getSlot().getId()).isEqualTo(booking.getSlot().getId());
    }

    @Test
    void verificationHistoryPersistsAbsentEvidenceAsNull() {
        Doctor doctor = doctor();
        Long eventId = transaction(() -> {
            var event = new DoctorVerificationHistory(doctor, null, VerificationActorRole.SYSTEM,
                    VerificationStatus.UNVERIFIED, VerificationStatus.UNDER_REVIEW, null, null);
            entityManager.persist(event);
            return event.getId();
        });
        transaction(() -> {
            assertThat(entityManager.find(DoctorVerificationHistory.class, eventId).getEvidenceMetadata()).isNull();
            return null;
        });
    }

    private Long createClinicAndSetVideoFee(Doctor doctor) {
        var actor = authentication(doctor.getUser());
        locationService.setVideoFee(doctor.getId(), new BigDecimal("20.00"), actor);
        return locationService.create(doctor.getId(), clinic("Clinic", "10.00"), actor).getId();
    }

    @ParameterizedTest
    @ValueSource(strings = {"shrink", "shift", "date", "reassign"})
    void editRetiresOldSlotsAndPreservesAppointmentViews(String edit) {
        Doctor otherDoctor = doctor();
        Doctor originalDoctor = doctor();
        Patient patient = patient();
        DoctorAvailability original = create(originalDoctor, "09:00", "10:30");
        List<AppointmentSlot> slots = generate(original);
        AppointmentSlot booked = slots.getFirst();
        AppointmentSlot unbooked = slots.getLast();
        Appointment appointment = book(patient, originalDoctor, booked);

        Doctor target = edit.equals("reassign") ? otherDoctor : originalDoctor;
        LocalDate targetDate = edit.equals("date") ? day.plusDays(1) : day;
        String start = edit.equals("shift") ? "09:15" : "09:00";
        String end = edit.equals("shrink") ? "10:00" : "10:30";
        var proposed = request(target, targetDate, start, end);
        boolean allowed = edit.equals("shrink");
        if (allowed) {
            DoctorAvailability updated = availabilityService.updateAvailability(original.getId(), proposed, admin, true);
            assertThat(updated.getRevision()).isEqualTo(1);
            assertThat(slotService.getAvailableSlots(originalDoctor.getId(), day)).isEmpty();
            assertThat(slotService.getAvailableSlots(originalDoctor.getId(), null)).isEmpty();
            assertThatThrownBy(() -> book(patient, originalDoctor, unbooked))
                    .isInstanceOf(BadRequestException.class).hasMessage("Appointment slot is not available");
        } else {
            assertThatThrownBy(() -> availabilityService.updateAvailability(original.getId(), proposed, admin, true))
                    .isInstanceOf(ConflictException.class)
                    .hasMessageContaining(edit.equals("reassign") ? "Cannot reassign" : "must contain");
            var unchanged = availabilityService.getAvailabilityById(original.getId());
            assertThat(unchanged.getDoctor().getId()).isEqualTo(originalDoctor.getId());
            assertThat(unchanged.getRevision()).isZero();
        }
        assertThat(slotService.getSlotById(booked.getId())).satisfies(stored -> {
            assertThat(stored.isRetired()).isEqualTo(allowed);
            assertThat(stored.getStatus()).isEqualTo(SlotStatus.BOOKED);
            assertThat(stored.getAvailabilityRevision()).isZero();
        });
        assertThat(slotService.getSlotById(unbooked.getId())).satisfies(stored -> {
            assertThat(stored.isRetired()).isEqualTo(allowed);
            assertThat(stored.getStatus()).isEqualTo(SlotStatus.AVAILABLE);
        });

        AppointmentController controller = new AppointmentController(appointmentService);
        for (User viewer : List.of(patient.getUser(), originalDoctor.getUser())) {
            var principal = new LocalAccount.PasswordPrincipal(account(viewer), "unused", viewer.getRole());
            var authentication = UsernamePasswordAuthenticationToken.authenticated(
                    principal, null, principal.getAuthorities());
            assertThat(controller.getAppointments(authentication).getBody()).singleElement().satisfies(response -> {
                assertThat(response.getId()).isEqualTo(appointment.getId());
                assertThat(response.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
                assertThat(response.getDoctor().getId()).isEqualTo(originalDoctor.getId());
                assertThat(response.getSlot().getId()).isEqualTo(booked.getId());
                assertThat(response.getSlot().getDate()).isEqualTo(day);
                assertThat(response.getSlot().getStartTime()).isEqualTo(LocalTime.of(9, 0));
                assertThat(response.getSlot().getEndTime()).isEqualTo(LocalTime.of(9, 30));
            });
        }
    }

    @Test
    void generationIsIdempotentAndReissuesAnExactRetiredSlotOnlyWhenEligible() {
        Doctor doctor = doctor();
        DoctorAvailability original = create(doctor, "09:00", "10:00");
        List<AppointmentSlot> first = generate(original);
        assertThat(generate(original)).isEmpty();

        DoctorAvailability noChange = edit(original, "09:00", "10:00");
        assertThat(noChange.getRevision()).isZero();
        assertThat(slotRepository.isBookable(first.getFirst().getId())).isTrue();

        DoctorAvailability shrunk = edit(original, "09:30", "10:00");
        assertThat(slotRepository.isBookable(first.getLast().getId())).isFalse();
        assertThat(generate(shrunk)).singleElement().satisfies(slot -> {
            assertThat(slot.getId()).isEqualTo(first.getLast().getId());
            assertThat(slot.getAvailabilityRevision()).isEqualTo(1);
            assertThat(slot.isRetired()).isFalse();
        });
        assertThat(generate(shrunk)).isEmpty();
        assertThat(slotRepository.isBookable(first.getFirst().getId())).isFalse();
    }

    @Test
    void shiftedGenerationSkipsOccupiedTimeAndBookingAllowsAdjacentTime() {
        Doctor doctor = doctor();
        Patient patient = patient();
        DoctorAvailability original = create(doctor, "09:00", "10:00");
        transaction(() -> {
            AppointmentSlot occupied = storeSlot(doctor, day, "09:00", "09:30", null);
            occupied.setStatus(SlotStatus.BOOKED);
            return storeAppointment(patient, occupied, AppointmentStatus.CONFIRMED);
        });
        assertThat(generate(edit(original, "09:15", "10:15")))
                .extracting(AppointmentSlot::getStartTime).containsExactly(LocalTime.of(9, 45));

        DoctorAvailability adjacent = edit(original, "09:30", "10:30");
        assertThat(book(patient, doctor, generate(adjacent).getFirst()).getStatus())
                .isEqualTo(AppointmentStatus.CONFIRMED);
    }

    @Test
    void expectedDateMismatchLeavesNoAppointmentAndKeepsTheSlotAvailable() {
        Doctor doctor = doctor();
        Patient patient = patient();
        DoctorAvailability window = create(doctor, "09:00", "09:30");
        AppointmentSlot slot = generate(window).getFirst();

        assertThatThrownBy(() -> appointmentService.bookAppointment(patient.getId(), doctor.getId(), slot.getId(),
                slot.getDate().plusDays(1), "Test", account(patient.getUser())))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Selected appointment date does not match the slot date");

        assertThat(appointmentRepository.findByDoctor_User_IdOrderByCreatedAtDesc(doctor.getUser().getId())).isEmpty();
        assertThat(slotService.getSlotById(slot.getId()).getStatus()).isEqualTo(SlotStatus.AVAILABLE);
        assertThat(slotRepository.isBookable(slot.getId())).isTrue();
        assertThat(book(patient, doctor, slot).getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
    }

    @Test
    void generationSkipsIntervalsOverlappingAnExistingBookableSlot() {
        Doctor doctor = doctor();
        DoctorAvailability window = create(doctor, "09:00", "10:00");
        storeOffer(window, "09:15", "09:45");
        assertThat(generate(window)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "revision", "doctor", "date", "bounds"})
    void inconsistentProvenanceCannotBeListedOrBookedById(String mismatch) {
        Doctor doctor = doctor();
        DoctorAvailability window = create(doctor, "09:00", "10:00");
        Doctor slotDoctor = mismatch.equals("doctor") ? doctor() : doctor;
        LocalDate slotDate = mismatch.equals("date") ? day.plusDays(1) : day;
        String start = mismatch.equals("bounds") ? "08:45" : "09:00";
        String end = mismatch.equals("bounds") ? "09:15" : "09:30";
        AppointmentSlot slot = transaction(() -> {
            AppointmentSlot invalid = storeSlot(slotDoctor, slotDate, start, end,
                    mismatch.equals("missing") ? null : window);
            invalid.setRetired(false);
            if (mismatch.equals("revision")) {
                invalid.setAvailabilityRevision(window.getRevision() + 1);
            }
            return invalid;
        });
        Patient patient = patient();

        assertThat(slotService.getAvailableSlots(slotDoctor.getId(), slotDate)).isEmpty();
        assertThatThrownBy(() -> book(patient, slotDoctor, slot))
                .isInstanceOf(BadRequestException.class).hasMessage("Appointment slot is not available");
    }

    @Test
    void legacyCancellationPreservesHistoryAndGenerationCanExplicitlyPublishTheInterval() {
        Doctor doctor = doctor();
        Patient patient = patient();
        DoctorAvailability window = create(doctor, "09:00", "09:30");
        Appointment legacy = transaction(() -> {
            AppointmentSlot slot = storeSlot(doctor, day, "09:00", "09:30", null);
            slot.setStatus(SlotStatus.BOOKED);
            return storeAppointment(patient, slot, AppointmentStatus.CONFIRMED);
        });
        Long slotId = legacy.getSlot().getId();
        assertThat(generate(window)).isEmpty();
        appointmentService.cancelAppointment(legacy.getId(), account(patient.getUser()), "ROLE_PATIENT");
        assertThatThrownBy(() -> book(patient, doctor, legacy.getSlot()))
                .isInstanceOf(BadRequestException.class).hasMessage("Appointment slot is not available");
        assertThat(generate(window)).extracting(AppointmentSlot::getId).containsExactly(slotId);
        assertThat(book(patient, doctor, legacy.getSlot()).getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(appointmentRepository.findById(legacy.getId()).orElseThrow().getStatus())
                .isEqualTo(AppointmentStatus.CANCELLED);
    }

    private Long billedVisit(Patient patient) {
        Doctor doctor = doctor();
        var clinic = locationService.create(doctor.getId(), clinic("Billing", "350.00"), authentication(doctor.getUser()));
        var window = request(doctor, day, "09:00", "09:30");
        window.setConsultationMode(ConsultationMode.IN_CLINIC);
        window.setLocationId(clinic.getId());
        var slot = generate(availabilityService.createAvailability(window, account(doctor.getUser()), false)).getFirst();
        var visit = appointmentService.bookVersionedOffer(slot.getId(), day, slot.getOfferVersion(),
                "Checkup", account(patient.getUser()));
        billing.generateBillForAppointment(visit.getId(), admin, "ROLE_ADMIN");
        return visit.getId();
    }

    @Test
    void cancellationVoidsUnpaidInvoiceExactlyOnce() {
        var patient = patient();
        var id = billedVisit(patient);
        var actor = account(patient.getUser());
        appointmentService.cancelAppointment(id, actor, "ROLE_PATIENT");
        appointmentService.cancelAppointment(id, actor, "ROLE_PATIENT");
        var bills = billing.getPatientBills(actor, "ROLE_PATIENT");
        assertThat(bills).hasSize(1);
        assertThat(bills.getFirst().getStatus().name()).isEqualTo("VOID");
        assertThat(bills.getFirst().getAppointmentStatus()).isEqualTo("CANCELLED");
        org.mockito.Mockito.verify(auditLogService).logEvent(eq(AuditEventType.BILL_VOIDED),
                eq(actor.email()), eq("ROLE_PATIENT"), eq("Bill"), eq(bills.getFirst().getId()), any(), any());
    }

    @Test
    void paidVisitCannotBeCancelledOrReleaseItsSlot() {
        var patient = patient();
        var id = billedVisit(patient);
        var actor = account(patient.getUser());
        var bill = billing.getPatientBills(actor, "ROLE_PATIENT").getFirst();
        billing.markBillAsPaid(bill.getId(), new com.harsh.hospitalmanagement.dto.RecordPaymentRequest(),
                admin, "ROLE_ADMIN");
        assertThatThrownBy(() -> appointmentService.cancelAppointment(id, actor, "ROLE_PATIENT"))
                .isInstanceOf(ConflictException.class).hasMessageContaining("paid invoice");
        var saved = appointmentRepository.findById(id).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(saved.getSlot().getStatus()).isEqualTo(SlotStatus.BOOKED);
        assertThat(billing.getPatientBills(actor, "ROLE_PATIENT").getFirst().getStatus().name()).isEqualTo("PAID");
    }

    private Appointment pricedVisit(Patient patient, Doctor doctor) {
        return transaction(() -> {
            AppointmentSlot slot = storeSlot(doctor, LocalDate.now().minusDays(2), "09:00", "09:30", null);
            slot.setStatus(SlotStatus.BOOKED);
            slot.setOfferVersion(UUID.randomUUID());
            slot.setConsultationMode(ConsultationMode.VIDEO);
            slot.setFee(new BigDecimal("425.00"));
            return storeAppointment(patient, slot, AppointmentStatus.CONFIRMED);
        });
    }

    @Test
    void doctorCompletionCreatesOneUnpaidInvoiceVisibleInMyBills() {
        Doctor doctor = doctor();
        Patient patient = patient();
        Long id = pricedVisit(patient, doctor).getId();
        var patientAccount = account(patient.getUser());
        assertThat(billing.getPatientBills(patientAccount, "ROLE_PATIENT")).isEmpty();
        appointmentService.completeAppointment(id, account(doctor.getUser()), "ROLE_DOCTOR");
        var invoices = billing.getPatientBills(patientAccount, "ROLE_PATIENT");
        assertThat(invoices).hasSize(1);
        var invoice = invoices.getFirst();
        assertThat(invoice.getAppointmentId()).isEqualTo(id);
        assertThat(invoice.getAmount()).isEqualByComparingTo("425.00");
        assertThat(invoice.getStatus().name()).isEqualTo("UNPAID");
        assertThat(invoice.getItems()).hasSize(1);
        assertThat(billing.generateBillForAppointment(id, admin, "ROLE_ADMIN").getId()).isEqualTo(invoice.getId());
        assertThatThrownBy(() -> appointmentService.completeAppointment(id, account(doctor.getUser()), "ROLE_DOCTOR"))
                .isInstanceOf(BadRequestException.class);
        assertThat(billing.getPatientBills(patientAccount, "ROLE_PATIENT")).hasSize(1);
    }

    @Test
    void failedBillingAuditRollsBackBothInvoiceAndCompletion() {
        Doctor doctor = doctor();
        Patient patient = patient();
        Long id = pricedVisit(patient, doctor).getId();
        doThrow(new IllegalStateException("Billing audit unavailable")).when(auditLogService)
                .logEvent(eq(AuditEventType.BILL_GENERATED), any(), any(), any(), any(), any(), any());
        assertThatThrownBy(() -> appointmentService.completeAppointment(id, account(doctor.getUser()), "ROLE_DOCTOR"))
                .isInstanceOf(IllegalStateException.class).hasMessage("Billing audit unavailable");
        assertThat(appointmentRepository.findById(id).orElseThrow().getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(billing.getPatientBills(account(patient.getUser()), "ROLE_PATIENT")).isEmpty();
    }

    @Test
    void doctorCompletionPreservesPreexistingAdminInvoice() {
        Doctor doctor = doctor();
        Patient patient = patient();
        Long id = pricedVisit(patient, doctor).getId();
        var existing = billing.generateBillForAppointment(id, admin, "ROLE_ADMIN");
        appointmentService.completeAppointment(id, account(doctor.getUser()), "ROLE_DOCTOR");
        var invoices = billing.getPatientBills(account(patient.getUser()), "ROLE_PATIENT");
        assertThat(invoices).hasSize(1);
        assertThat(invoices.getFirst().getId()).isEqualTo(existing.getId());
    }

    @Test
    void completionKeepsOriginalSlotWhenAvailabilityMovesAfterCompletion() {
        Doctor doctor = doctor();
        Patient patient = patient();
        LocalDate yesterday = day.minusDays(3);
        Appointment appointment = transaction(() -> {
            DoctorAvailability original = new DoctorAvailability();
            original.setDoctor(doctor);
            original.setDate(yesterday);
            original.setStartTime(LocalTime.of(9, 0));
            original.setEndTime(LocalTime.of(10, 0));
            entityManager.persist(original);
            AppointmentSlot slot = storeSlot(doctor, yesterday, "09:00", "09:30", original);
            slot.setStatus(SlotStatus.BOOKED);
            return storeAppointment(patient, slot, AppointmentStatus.CONFIRMED);
        });
        Long availabilityId = transaction(() ->
                slotRepository.findById(appointment.getSlot().getId()).orElseThrow().getAvailability().getId());
        var future = request(doctor, day, "11:00", "12:00");
        assertThatThrownBy(() -> availabilityService.updateAvailability(availabilityId, future, admin, true))
                .isInstanceOf(ConflictException.class).hasMessageContaining("must contain");
        Appointment completed = appointmentService.completeAppointment(appointment.getId(),
                account(doctor.getUser()), "ROLE_DOCTOR");
        assertThat(completed.getStatus()).isEqualTo(AppointmentStatus.COMPLETED);
        assertThat(billing.getPatientBills(account(patient.getUser()), "ROLE_PATIENT")).isEmpty();
        availabilityService.updateAvailability(availabilityId, future, admin, true);
        assertThat(slotService.getSlotById(completed.getSlot().getId())).satisfies(slot -> {
            assertThat(slot.isRetired()).isTrue();
            assertThat(slot.getDate()).isEqualTo(yesterday);
            assertThat(slot.getEndTime()).isEqualTo(LocalTime.of(9, 30));
            assertThat(slot.getStatus()).isEqualTo(SlotStatus.BOOKED);
        });
    }

    @ParameterizedTest
    @EnumSource(value = AppointmentStatus.class, names = {"CONFIRMED"}, mode = EnumSource.Mode.EXCLUDE)
    void terminalAppointmentsDoNotCountAsActiveOverlaps(AppointmentStatus terminalStatus) {
        Doctor doctor = doctor();
        Patient patient = patient();
        DoctorAvailability window = create(doctor, "09:00", "10:00");
        transaction(() -> {
            AppointmentSlot historical = storeSlot(doctor, day.minusDays(3), "09:00", "09:30", null);
            historical.setStatus(SlotStatus.BOOKED);
            return storeAppointment(patient, historical, terminalStatus);
        });
        assertThat(appointmentRepository.existsOverlappingConfirmedAppointment(doctor.getId(), day.minusDays(3),
                LocalTime.of(9, 15), LocalTime.of(9, 45))).isFalse();
        assertThat(generate(window)).hasSize(2);
    }

    @Test
    void concurrentOverlappingBookingsOnDifferentSlotIdsLeaveOneConfirmedAppointment() throws Exception {
        Doctor doctor = doctor();
        Patient firstPatient = patient();
        Patient secondPatient = patient();
        DoctorAvailability window = create(doctor, "09:00", "10:00");
        AppointmentSlot first = storeOffer(window, "09:00", "09:30");
        AppointmentSlot second = storeOffer(window, "09:15", "09:45");
        assertThat(first.getId()).isNotEqualTo(second.getId());

        assertThatThrownBy(() -> race(() -> book(firstPatient, doctor, first), () -> book(secondPatient, doctor, second)))
                .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(BadRequestException.class)
                .hasRootCauseMessage("Doctor already has an appointment during this time");
        assertThat(appointmentRepository.findByDoctor_User_IdOrderByCreatedAtDesc(doctor.getUser().getId()))
                .extracting(Appointment::getStatus).containsExactly(AppointmentStatus.CONFIRMED);
    }

    @Test
    void bookingWaitsForAnEditAndRejectsTheOldSlot() {
        Doctor doctor = doctor();
        Patient patient = patient();
        DoctorAvailability original = create(doctor, "09:00", "10:00");
        AppointmentSlot slot = generate(original).getFirst();

        assertThatThrownBy(() -> race(() -> edit(original, "11:00", "12:00"), () -> book(patient, doctor, slot)))
                .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(BadRequestException.class)
                .hasRootCauseMessage("Appointment slot is not available");
        assertThat(slotRepository.isBookable(slot.getId())).isFalse();
        assertThat(appointmentRepository.findByDoctor_User_IdOrderByCreatedAtDesc(doctor.getUser().getId())).isEmpty();
    }

    @Test
    void generationWaitsForAnEditAndUsesTheNewRevision() throws Exception {
        Doctor doctor = doctor();
        DoctorAvailability original = create(doctor, "09:00", "10:00");
        AppointmentSlot old = generate(original).getFirst();

        List<AppointmentSlot> generated = race(() -> edit(original, "11:00", "12:00"), () -> generate(original));

        assertThat(generated).extracting(AppointmentSlot::getStartTime)
                .containsExactly(LocalTime.of(11, 0), LocalTime.of(11, 30));
        assertThat(generated).allSatisfy(slot -> assertThat(slot.getAvailabilityRevision()).isEqualTo(1));
        assertThat(slotRepository.isBookable(old.getId())).isFalse();
    }

    @Test
    void editWaitsForGenerationAndRetiresTheSlotsJustPublished() throws Exception {
        Doctor doctor = doctor();
        DoctorAvailability original = create(doctor, "09:00", "10:00");

        DoctorAvailability updated = race(() -> assertThat(generate(original)).hasSize(2),
                () -> edit(original, "11:00", "12:00"));

        assertThat(updated.getRevision()).isEqualTo(1);
        assertThat(slotService.getAvailableSlots(doctor.getId(), day)).isEmpty();
        assertThat(slotRepository.findUnretiredForRevision(original.getId(), 0)).isEmpty();
    }

    @Test
    void cancellationWaitsForAnEditAndDoesNotReopenARetiredSlot() throws Exception {
        Doctor doctor = doctor();
        Patient patient = patient();
        DoctorAvailability original = create(doctor, "09:00", "10:00");
        AppointmentSlot slot = generate(original).getFirst();
        Appointment appointment = book(patient, doctor, slot);

        Appointment cancelled = race(() -> edit(original, "09:00", "10:30"), () ->
                appointmentService.cancelAppointment(appointment.getId(), account(patient.getUser()), "ROLE_PATIENT"));

        assertThat(cancelled.getStatus()).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(cancelled.getSlot().isRetired()).isTrue();
        assertThat(slotRepository.isBookable(slot.getId())).isFalse();
    }

    @Test
    void concurrentAvailabilityCreationChecksForOverlapsAfterTakingTheDoctorLock() {
        Doctor doctor = doctor();
        assertThatThrownBy(() -> race(() -> create(doctor, "09:00", "10:00"),
                () -> create(doctor, "09:30", "10:30")))
                .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(BadRequestException.class)
                .hasRootCauseMessage("Doctor already has availability during this time");
        assertThat(create(doctor, "10:00", "10:30").getId()).isNotNull();
    }

    private <T> T race(Supplier<?> first, Supplier<T> second) throws Exception {
        var firstRan = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var winner = executor.submit(() -> transaction(() -> {
                first.get();
                firstRan.countDown();
                await(releaseFirst);
                return null;
            }));
            await(firstRan);
            var contender = executor.submit(() -> {
                secondStarted.countDown();
                return second.get();
            });
            await(secondStarted);
            assertThrows(TimeoutException.class, () -> contender.get(250, TimeUnit.MILLISECONDS));
            releaseFirst.countDown();
            winner.get(10, TimeUnit.SECONDS);
            return contender.get(10, TimeUnit.SECONDS);
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the concurrent transaction", exception);
        }
    }

    private <T> T transaction(Supplier<T> operation) {
        return new TransactionTemplate(transactionManager).execute(ignored -> operation.get());
    }

    private DoctorAvailability create(Doctor doctor, String start, String end) {
        return availabilityService.createAvailability(request(doctor, day, start, end), account(doctor.getUser()), false);
    }

    private DoctorAvailability edit(DoctorAvailability availability, String start, String end) {
        return availabilityService.updateAvailability(availability.getId(),
                request(availability.getDoctor(), day, start, end), admin, true);
    }

    private DoctorAvailabilityRequest request(Doctor doctor, LocalDate date, String start, String end) {
        DoctorAvailabilityRequest request = new DoctorAvailabilityRequest();
        request.setDoctorId(doctor.getId());
        request.setDate(date);
        request.setStartTime(LocalTime.parse(start));
        request.setEndTime(LocalTime.parse(end));
        return request;
    }

    private List<AppointmentSlot> generate(DoctorAvailability window) {
        return slotService.generateSlots(window.getId(), admin, true);
    }

    private Appointment book(Patient patient, Doctor doctor, AppointmentSlot slot) {
        return appointmentService.bookAppointment(patient.getId(), doctor.getId(), slot.getId(), slot.getDate(), "Test",
                account(patient.getUser()));
    }

    private AppointmentSlot storeOffer(DoctorAvailability window, String start, String end) {
        return transaction(() -> storeSlot(window.getDoctor(), day, start, end, window));
    }

    private AppointmentSlot storeSlot(
            Doctor doctor, LocalDate date, String start, String end, DoctorAvailability availability) {
        AppointmentSlot slot = new AppointmentSlot();
        slot.setDoctor(doctor);
        slot.setDate(date);
        slot.setStartTime(LocalTime.parse(start));
        slot.setEndTime(LocalTime.parse(end));
        slot.setStatus(SlotStatus.AVAILABLE);
        if (availability != null) {
            slot.setAvailability(availability);
            slot.setAvailabilityRevision(availability.getRevision());
            slot.setRetired(false);
        }
        entityManager.persist(slot);
        return slot;
    }

    private Appointment storeAppointment(Patient patient, AppointmentSlot slot, AppointmentStatus status) {
        Appointment appointment = new Appointment();
        appointment.setPatient(patient);
        appointment.setDoctor(slot.getDoctor());
        appointment.setSlot(slot);
        appointment.setStatus(status);
        if (slot.getOfferVersion() != null) {
            appointment.captureOffer(slot);
        }
        entityManager.persist(appointment);
        return appointment;
    }

    private Doctor doctor() {
        return transaction(() -> {
            Specialization specialization = new Specialization();
            specialization.setName(UUID.randomUUID().toString());
            entityManager.persist(specialization);
            Doctor doctor = new Doctor();
            doctor.setUser(user(Role.DOCTOR));
            doctor.setSpecialization(specialization);
            doctor.setVerificationStatus(VerificationStatus.VERIFIED);
            entityManager.persist(doctor);
            return doctor;
        });
    }

    private Patient patient() {
        return transaction(() -> {
            Patient patient = new Patient();
            patient.setFirstName("Test");
            patient.setLastName("Patient");
            patient.setUser(user(Role.PATIENT));
            entityManager.persist(patient);
            return patient;
        });
    }

    private User user(Role role) {
        User user = new User();
        user.setEmail(UUID.randomUUID() + "@test.invalid");
        user.setRole(role);
        entityManager.persist(user);
        return user;
    }

    private static LocalAccount account(User user) {
        return new LocalAccount(user.getId(), user.getEmail());
    }
}
