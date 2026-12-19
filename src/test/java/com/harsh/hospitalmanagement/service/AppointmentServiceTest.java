package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.entity.*;
import com.harsh.hospitalmanagement.enums.AppointmentSlotOutcome;
import com.harsh.hospitalmanagement.enums.AppointmentStatus;
import com.harsh.hospitalmanagement.enums.AuditEventType;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.SlotStatus;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;
import com.harsh.hospitalmanagement.repository.AppointmentRepository;
import com.harsh.hospitalmanagement.repository.AppointmentSlotRepository;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.PatientRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.harsh.hospitalmanagement.security.WithLocalUser.Factory.account;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AppointmentServiceTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Mock
    private AppointmentRepository appointmentRepository;

    @Mock
    private AppointmentSlotRepository appointmentSlotRepository;

    @Mock
    private PatientRepository patientRepository;

    @Mock
    private DoctorRepository doctorRepository;

    @Mock
    private AuditLogService auditLogService;

    @Mock
    private DoctorApplicationRepository doctorApplicationRepository;

    @Mock
    private UserRepository userRepository;

    @Mock private BillService billService;
    private AppointmentService appointmentService;

    @BeforeEach
    void setUp() {
        appointmentService = new AppointmentService(
                appointmentRepository,
                appointmentSlotRepository,
                patientRepository,
                doctorRepository,
                auditLogService,
                doctorApplicationRepository,
                userRepository,
                billService, Clock.system(IST)
        );
        stubUserRole("patient@test.com", Role.PATIENT);
        stubUserRole("doctor@test.com", Role.DOCTOR);
        stubUserRole("admin@test.com", Role.ADMIN);
        stubUserRole("other@test.com", Role.PATIENT);
        stubUserRole("stranger@test.com", Role.PATIENT);
        stubUserRole("otherdoc@test.com", Role.DOCTOR);
        stubUserRole("user@test.com", Role.PATIENT);
    }

    private void stubUserRole(String email, Role role) {
        lenient().when(userRepository.findRoleById(account(email).id())).thenReturn(Optional.of(role));
    }

    private void stubApprovedDoctor(Doctor doctor) {
        lenient().when(doctorApplicationRepository.isEligibleForDoctorOperations(doctor.getUser().getId()))
                .thenReturn(true);
    }

    private Patient createPatient(Long id, String email) {
        User user = new User();
        user.setEmail(email);
        user.setId(account(email).id());
        user.setRole(Role.PATIENT);
        stubUserRole(email, Role.PATIENT);

        Patient patient = new Patient();
        patient.setId(id);
        patient.setUser(user);
        return patient;
    }

    private Doctor createDoctor(Long id, String email) {
        User user = new User();
        user.setEmail(email);
        user.setId(account(email).id());
        user.setRole(Role.DOCTOR);
        stubUserRole(email, Role.DOCTOR);

        Doctor doctor = new Doctor();
        doctor.setId(id);
        doctor.setUser(user);
        doctor.setVerificationStatus(com.harsh.hospitalmanagement.enums.VerificationStatus.VERIFIED);
        return doctor;
    }

    private AppointmentSlot createSlot(Long id, Doctor doctor, SlotStatus status) {
        AppointmentSlot slot = new AppointmentSlot();
        slot.setId(id);
        slot.setDoctor(doctor);
        slot.setDate(LocalDate.now().plusDays(1));
        slot.setStartTime(LocalTime.of(10, 0));
        slot.setEndTime(LocalTime.of(10, 30));
        slot.setStatus(status);
        return slot;
    }

    private AppointmentSlot createPastSlot(Long id, Doctor doctor, SlotStatus status) {
        AppointmentSlot slot = new AppointmentSlot();
        slot.setId(id);
        slot.setDoctor(doctor);
        slot.setDate(LocalDate.now().minusDays(1));
        slot.setStartTime(LocalTime.of(10, 0));
        slot.setEndTime(LocalTime.of(10, 30));
        slot.setStatus(status);
        return slot;
    }

    private Appointment createAppointment(Long id, Patient patient, Doctor doctor, AppointmentSlot slot, AppointmentStatus status) {
        Appointment appointment = new Appointment();
        appointment.setId(id);
        appointment.setPatient(patient);
        appointment.setDoctor(doctor);
        appointment.setSlot(slot);
        appointment.setStatus(status);
        appointment.setReason("General Checkup");
        return appointment;
    }

    private void givenLockedAppointment(Appointment appointment) {
        Doctor doctor = appointment.getDoctor();
        when(appointmentRepository.findDoctorIdById(appointment.getId())).thenReturn(Optional.of(doctor.getId()));
        when(doctorRepository.findByIdForUpdate(doctor.getId())).thenReturn(Optional.of(doctor));
        when(appointmentRepository.findByIdForUpdate(appointment.getId())).thenReturn(Optional.of(appointment));
    }

    private void givenLockedSlot(AppointmentSlot slot) {
        when(appointmentSlotRepository.findByIdForUpdate(slot.getId())).thenReturn(Optional.of(slot));
    }

    private void givenBookingSlot(AppointmentSlot slot) {
        Doctor doctor = slot.getDoctor();
        when(appointmentSlotRepository.findDoctorIdById(slot.getId())).thenReturn(Optional.of(doctor.getId()));
        when(doctorRepository.findByIdForUpdate(doctor.getId())).thenReturn(Optional.of(doctor));
        givenLockedSlot(slot);
    }

    // -------------------------------------------------------------------------
    // getAppointments Tests
    // -------------------------------------------------------------------------

    @Test
    void getAppointments_shouldReturnAllAppointments_whenRoleIsAdmin() {
        Appointment app1 = new Appointment();
        Appointment app2 = new Appointment();
        when(appointmentRepository.findAllByOrderByCreatedAtDesc()).thenReturn(List.of(app1, app2));

        List<Appointment> result = appointmentService.getAppointments(account("admin@test.com"), "ROLE_ADMIN");

        assertThat(result).containsExactly(app1, app2);
        verify(appointmentRepository).findAllByOrderByCreatedAtDesc();
    }

    @Test
    void getAppointments_shouldReturnPatientAppointments_whenRoleIsPatient() {
        Appointment app = new Appointment();
        when(appointmentRepository.findByPatient_User_IdOrderByCreatedAtDesc(account("patient@test.com").id()))
                .thenReturn(List.of(app));

        List<Appointment> result = appointmentService.getAppointments(account("patient@test.com"), "ROLE_PATIENT");

        assertThat(result).containsExactly(app);
        verify(appointmentRepository).findByPatient_User_IdOrderByCreatedAtDesc(account("patient@test.com").id());
    }

    @Test
    void getAppointments_shouldReturnDoctorAppointments_whenRoleIsDoctor() {
        Appointment app = new Appointment();
        when(appointmentRepository.findByDoctor_User_IdOrderByCreatedAtDesc(account("doctor@test.com").id()))
                .thenReturn(List.of(app));

        List<Appointment> result = appointmentService.getAppointments(account("doctor@test.com"), "ROLE_DOCTOR");

        assertThat(result).containsExactly(app);
        verify(appointmentRepository).findByDoctor_User_IdOrderByCreatedAtDesc(account("doctor@test.com").id());
    }

    @Test
    void getAppointments_shouldThrowForbiddenException_whenRoleIsUnknown() {
        assertThatThrownBy(() -> appointmentService.getAppointments(account("user@test.com"), "ROLE_GUEST"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("You are not allowed to access appointments");
    }

    // -------------------------------------------------------------------------
    // getAppointmentById Tests
    // -------------------------------------------------------------------------

    @Test
    void getAppointmentById_shouldReturnAppointment_whenCallerIsAdmin() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(10L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        when(appointmentRepository.findById(10L)).thenReturn(Optional.of(appointment));

        Appointment result = appointmentService.getAppointmentById(10L, account("admin@test.com"), "ROLE_ADMIN");

        assertThat(result).isEqualTo(appointment);
    }

    @Test
    void getAppointmentById_shouldReturnAppointment_whenCallerIsPatientOwner() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(10L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        when(appointmentRepository.findById(10L)).thenReturn(Optional.of(appointment));

        Appointment result = appointmentService.getAppointmentById(10L, account("patient@test.com"), "ROLE_PATIENT");

        assertThat(result).isEqualTo(appointment);
    }

    @Test
    void getAppointmentById_shouldReturnAppointment_whenCallerIsDoctorOwner() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(10L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        when(appointmentRepository.findById(10L)).thenReturn(Optional.of(appointment));

        Appointment result = appointmentService.getAppointmentById(10L, account("doctor@test.com"), "ROLE_DOCTOR");

        assertThat(result).isEqualTo(appointment);
    }

    @Test
    void getAppointmentById_shouldThrowForbiddenException_whenCallerIsUnauthorized() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(10L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        when(appointmentRepository.findById(10L)).thenReturn(Optional.of(appointment));

        assertThatThrownBy(() -> appointmentService.getAppointmentById(10L, account("other@test.com"), "ROLE_PATIENT"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("You are not allowed to access this appointment");
    }

    @Test
    void getAppointmentById_shouldThrowResourceNotFoundException_whenNotFound() {
        when(appointmentRepository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> appointmentService.getAppointmentById(999L, account("admin@test.com"), "ROLE_ADMIN"))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessage("Appointment not found");
    }

    // -------------------------------------------------------------------------
    // bookAppointment Tests
    // -------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(value = com.harsh.hospitalmanagement.enums.VerificationStatus.class, names = {"UNVERIFIED", "SUBMITTED", "UNDER_REVIEW", "REJECTED"})
    void bookAppointment_shouldThrowForbidden_whenDoctorNotVerified(com.harsh.hospitalmanagement.enums.VerificationStatus status) {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        doctor.setVerificationStatus(status);
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.AVAILABLE);

        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        when(doctorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(doctor));

        assertThatThrownBy(() -> appointmentService.bookAppointment(1L, 2L, 3L, slot.getDate(), "Checkup", account("patient@test.com")))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor is not verified for patient appointments");

        verify(appointmentRepository, never()).save(any());
        verify(auditLogService, never()).logEvent(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void bookAppointment_shouldSaveAndLogAuditEvent_whenValid() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        stubApprovedDoctor(doctor);
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.AVAILABLE);

        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        givenBookingSlot(slot);
        when(appointmentSlotRepository.isBookable(3L)).thenReturn(true);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> {
            Appointment app = inv.getArgument(0);
            app.setId(10L);
            return app;
        });

        Appointment booked = appointmentService.bookAppointment(1L, 2L, 3L, slot.getDate(), "Checkup", account("patient@test.com"));

        assertThat(booked.getId()).isEqualTo(10L);
        assertThat(booked.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.BOOKED);

        verify(doctorRepository, never()).findById(anyLong());
        verify(doctorRepository).findByIdForUpdate(2L);
        verify(appointmentSlotRepository).findByIdForUpdate(3L);
        verify(auditLogService).logEvent(
                eq(AuditEventType.PATIENT_BOOKED_APPOINTMENT),
                eq("patient@test.com"),
                eq("ROLE_PATIENT"),
                eq("Appointment"),
                eq(10L),
                contains("Booked appointment"),
                isNull()
        );
    }

    @Test
    void bookAppointment_shouldNotLogAuditEvent_whenSlotNotAvailable() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        stubApprovedDoctor(doctor);
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);

        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        givenBookingSlot(slot);

        assertThatThrownBy(() -> appointmentService.bookAppointment(1L, 2L, 3L, slot.getDate(), "Checkup", account("patient@test.com")))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Appointment slot is not available");

        verify(appointmentRepository, never()).save(any());
        verify(auditLogService, never()).logEvent(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void bookAppointment_shouldNotLogAuditEvent_whenPatientMismatch() {
        Patient patient = createPatient(1L, "other@test.com");
        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));

        assertThatThrownBy(() -> appointmentService.bookAppointment(1L, 2L, 3L, LocalDate.now().plusDays(1), "Checkup", account("patient@test.com")))
                .isInstanceOf(ForbiddenException.class);

        verify(auditLogService, never()).logEvent(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void bookAppointment_shouldThrowBadRequest_whenSlotIsInThePast() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        stubApprovedDoctor(doctor);
        AppointmentSlot pastSlot = createPastSlot(3L, doctor, SlotStatus.AVAILABLE);

        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        givenBookingSlot(pastSlot);

        assertThatThrownBy(() -> appointmentService.bookAppointment(1L, 2L, 3L, pastSlot.getDate(), "Checkup", account("patient@test.com")))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Cannot book an appointment slot in the past");

        verify(appointmentRepository, never()).save(any());
        verify(auditLogService, never()).logEvent(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void bookAppointment_shouldThrowBadRequest_whenSlotDoctorDoesNotMatch() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctorRequested = createDoctor(2L, "doctor2@test.com");
        stubApprovedDoctor(doctorRequested);
        Doctor slotOwner = createDoctor(99L, "doctor99@test.com");
        AppointmentSlot slot = createSlot(3L, slotOwner, SlotStatus.AVAILABLE);

        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        when(doctorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(doctorRequested));
        when(appointmentSlotRepository.findDoctorIdById(3L)).thenReturn(Optional.of(slotOwner.getId()));

        assertThatThrownBy(() -> appointmentService.bookAppointment(1L, 2L, 3L, slot.getDate(), "Checkup", account("patient@test.com")))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Slot does not belong to this doctor");

        verify(appointmentRepository, never()).save(any());
    }

    @Test
    void bookAppointment_shouldAllowRebooking_whenSlotWasPreviouslyCancelledAndIsNowAvailable() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        stubApprovedDoctor(doctor);
        AppointmentSlot releasedSlot = createSlot(5L, doctor, SlotStatus.AVAILABLE);

        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        givenBookingSlot(releasedSlot);
        when(appointmentSlotRepository.isBookable(5L)).thenReturn(true);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> {
            Appointment app = inv.getArgument(0);
            app.setId(55L);
            return app;
        });

        Appointment rebooked = appointmentService.bookAppointment(1L, 2L, 5L, releasedSlot.getDate(), "Follow-up", account("patient@test.com"));

        assertThat(rebooked.getId()).isEqualTo(55L);
        assertThat(releasedSlot.getStatus()).isEqualTo(SlotStatus.BOOKED);
        verify(appointmentRepository).save(any(Appointment.class));
    }

    @Test
    void bookAppointment_shouldThrowNotFound_whenPatientNotFound() {
        when(patientRepository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> appointmentService.bookAppointment(99L, 2L, 3L, LocalDate.now().plusDays(1), "Checkup", account("patient@test.com")))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessage("Patient not found");
    }

    @Test
    void bookAppointment_shouldThrowNotFound_whenDoctorNotFound() {
        Patient patient = createPatient(1L, "patient@test.com");
        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        when(doctorRepository.findByIdForUpdate(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> appointmentService.bookAppointment(1L, 99L, 3L, LocalDate.now().plusDays(1), "Checkup", account("patient@test.com")))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessage("Doctor not found");
    }

    @Test
    void bookAppointment_shouldThrowNotFound_whenSlotNotFound() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        stubApprovedDoctor(doctor);
        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        when(doctorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(doctor));
        when(appointmentSlotRepository.findDoctorIdById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> appointmentService.bookAppointment(1L, 2L, 99L, LocalDate.now().plusDays(1), "Checkup", account("patient@test.com")))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessage("Appointment slot not found");
    }

    // -------------------------------------------------------------------------
    // cancelAppointment Tests
    // -------------------------------------------------------------------------

    @Test
    void cancelAppointment_shouldSaveAndLogAuditEvent_whenValidPatient() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(slot);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment cancelled = appointmentService.cancelAppointment(
                20L, account("patient@test.com"), "ROLE_PATIENT", "  Travel conflict  ");

        assertThat(cancelled.getStatus()).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(cancelled.getCancellationReason()).isEqualTo("Travel conflict");
        assertThat(cancelled.getCancelledByRole()).isEqualTo(Role.PATIENT);
        assertThat(cancelled.getCancelledByUserId()).isEqualTo(account("patient@test.com").id());
        assertThat(cancelled.getCancelledAt()).isNotNull();
        assertThat(cancelled.getCancellationSlotOutcome()).isEqualTo(AppointmentSlotOutcome.RETAINED_UNAVAILABLE);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.AVAILABLE);

        var order = inOrder(doctorRepository, appointmentRepository, appointmentSlotRepository);
        order.verify(doctorRepository).findByIdForUpdate(2L);
        order.verify(appointmentRepository).findByIdForUpdate(20L);
        order.verify(appointmentSlotRepository).findByIdForUpdate(3L);
        order.verify(appointmentRepository).save(appointment);
        verify(auditLogService).logEvent(
                eq(AuditEventType.PATIENT_CANCELLED_APPOINTMENT),
                eq("patient@test.com"),
                eq("ROLE_PATIENT"),
                eq("Appointment"),
                eq(20L),
                argThat(details -> details.contains("Cancelled appointment") && !details.contains("Travel conflict")),
                isNull()
        );
    }

    @Test
    void cancelAppointment_shouldSaveAndLogDoctorCancelled_whenCancelledByDoctor() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(slot);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment cancelled = appointmentService.cancelAppointment(20L, account("doctor@test.com"), "ROLE_DOCTOR");

        assertThat(cancelled.getStatus()).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(cancelled.getCancelledByRole()).isEqualTo(Role.DOCTOR);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.AVAILABLE);

        verify(auditLogService).logEvent(
                eq(AuditEventType.DOCTOR_CANCELLED_APPOINTMENT),
                eq("doctor@test.com"),
                eq("ROLE_DOCTOR"),
                eq("Appointment"),
                eq(20L),
                contains("Cancelled appointment"),
                isNull()
        );
    }

    @Test
    void cancelAppointment_shouldSaveAndLogAdminCancelled_whenCancelledByAdmin() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(slot);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment cancelled = appointmentService.cancelAppointment(20L, account("admin@test.com"), "ROLE_ADMIN");

        assertThat(cancelled.getStatus()).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(cancelled.getCancelledByRole()).isEqualTo(Role.ADMIN);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.AVAILABLE);

        verify(auditLogService).logEvent(
                eq(AuditEventType.ADMIN_CANCELLED_APPOINTMENT),
                eq("admin@test.com"),
                eq("ROLE_ADMIN"),
                eq("Appointment"),
                eq(20L),
                contains("Cancelled appointment"),
                isNull()
        );
    }

    @Test
    void cancelAppointment_shouldThrowForbidden_whenCallerIsUnauthorized() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);

        assertThatThrownBy(() -> appointmentService.cancelAppointment(20L, account("stranger@test.com"), "ROLE_PATIENT"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("You are not allowed to cancel this appointment");

        verify(appointmentRepository, never()).save(any());
        verify(auditLogService, never()).logEvent(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void cancelAppointment_shouldReturnExistingAppointmentIdempotentlyWithoutTouchingSlotOrAuditing_whenAlreadyCancelled() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);
        Instant originalTimestamp = Instant.parse("2026-11-12T05:00:00Z");
        appointment.markCancelled("Original reason", originalTimestamp, 77L, Role.DOCTOR, AppointmentSlotOutcome.WITHHELD);

        givenLockedAppointment(appointment);

        Appointment retry = appointmentService.cancelAppointment(
                20L, account("patient@test.com"), "ROLE_PATIENT", "Different retry reason");

        assertThat(retry).isSameAs(appointment);
        assertThat(retry.getStatus()).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(retry.getCancellationReason()).isEqualTo("Original reason");
        assertThat(retry.getCancelledAt()).isEqualTo(originalTimestamp);
        assertThat(retry.getCancelledByUserId()).isEqualTo(77L);
        assertThat(retry.getCancelledByRole()).isEqualTo(Role.DOCTOR);
        assertThat(retry.getCancellationSlotOutcome()).isEqualTo(AppointmentSlotOutcome.WITHHELD);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.BOOKED);

        verify(appointmentRepository, never()).save(any());
        verifyNoInteractions(appointmentSlotRepository, auditLogService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROLE_PATIENT", "ROLE_DOCTOR", "ROLE_ADMIN"})
    void cancelAppointment_shouldRejectAtOrAfterSlotStartForAllRoles(String role) {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = new AppointmentSlot();
        slot.setId(3L);
        slot.setDoctor(doctor);
        slot.setDate(LocalDate.of(2026, 11, 15));
        slot.setStartTime(LocalTime.of(10, 0));
        slot.setEndTime(LocalTime.of(10, 30));
        slot.setStatus(SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        // 2026-11-15 10:00 IST == 2026-11-15T04:30:00Z
        AppointmentService fixedClockService = new AppointmentService(
                appointmentRepository, appointmentSlotRepository, patientRepository, doctorRepository, auditLogService,
                doctorApplicationRepository, userRepository, billService, Clock.fixed(Instant.parse("2026-11-15T04:30:00Z"), IST));

        givenLockedAppointment(appointment);
        givenLockedSlot(slot);

        LocalAccount actor = switch (role) {
            case "ROLE_ADMIN" -> account("admin@test.com");
            case "ROLE_DOCTOR" -> account("doctor@test.com");
            default -> account("patient@test.com");
        };

        assertThatThrownBy(() -> fixedClockService.cancelAppointment(20L, actor, role, "Running late"))
                .isInstanceOf(ConflictException.class)
                .satisfies(ex -> assertThat(((ConflictException) ex).getCode())
                        .isEqualTo("APPOINTMENT_CANCELLATION_WINDOW_CLOSED"));

        assertThat(appointment.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.BOOKED);
        verify(appointmentRepository, never()).save(any());
        verifyNoInteractions(auditLogService);
    }

    @Test
    void cancelAppointment_shouldReleaseActiveUnretiredOfferBeforeCutoffUsingBusinessTimezone() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        DoctorAvailability availability = new DoctorAvailability();
        availability.setId(9L);
        availability.setDoctor(doctor);
        availability.setDate(LocalDate.of(2026, 11, 15));
        availability.setStartTime(LocalTime.of(9, 0));
        availability.setEndTime(LocalTime.of(12, 0));
        availability.setRevision(3L);

        UUID originalOfferVersion = UUID.randomUUID();
        AppointmentSlot slot = new AppointmentSlot();
        slot.setId(3L);
        slot.setDoctor(doctor);
        slot.setDate(LocalDate.of(2026, 11, 15));
        slot.setStartTime(LocalTime.of(10, 0));
        slot.setEndTime(LocalTime.of(10, 30));
        slot.setStatus(SlotStatus.BOOKED);
        slot.setAvailability(availability);
        slot.setAvailabilityRevision(3L);
        slot.setRetired(false);
        slot.setOfferVersion(originalOfferVersion);

        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        // One second before 10:00 IST (04:29:59Z) must succeed.
        Clock beforeStart = Clock.fixed(Instant.parse("2026-11-15T04:29:59Z"), IST);
        AppointmentService fixedClockService = new AppointmentService(
                appointmentRepository, appointmentSlotRepository, patientRepository, doctorRepository,
                auditLogService, doctorApplicationRepository, userRepository, billService, beforeStart);

        givenLockedAppointment(appointment);
        givenLockedSlot(slot);
        stubApprovedDoctor(doctor);
        when(appointmentSlotRepository.hasValidActiveOfferProvenance(3L)).thenReturn(true);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment cancelled = fixedClockService.cancelAppointment(20L, account("patient@test.com"), "ROLE_PATIENT", "   \n  ");

        assertThat(cancelled.getCancellationReason()).isNull();
        assertThat(cancelled.getCancelledAt()).isEqualTo(Instant.parse("2026-11-15T04:29:59Z"));
        assertThat(cancelled.getCancellationSlotOutcome()).isEqualTo(AppointmentSlotOutcome.RELEASED);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.AVAILABLE);
        assertThat(slot.isRetired()).isFalse();
        assertThat(slot.getOfferVersion()).isNotNull().isNotEqualTo(originalOfferVersion);
    }

    @Test
    void cancelAppointment_shouldBlockSlotWhenOverlappingConfirmedAppointmentExists() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        slot.setRetired(false);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(slot);
        when(appointmentRepository.existsOverlappingConfirmedAppointmentExcludingId(
                eq(2L), eq(slot.getDate()), eq(slot.getStartTime()), eq(slot.getEndTime()), eq(20L)))
                .thenReturn(true);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment cancelled = appointmentService.cancelAppointment(20L, account("admin@test.com"), "ROLE_ADMIN");

        assertThat(cancelled.getCancellationSlotOutcome()).isEqualTo(AppointmentSlotOutcome.OVERLAP);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.BLOCKED);
    }

    @Test
    void cancelAppointment_shouldWithholdSlotWhenAnotherConfirmedAppointmentOccupiesSameSlot() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        slot.setRetired(false);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(slot);
        when(appointmentRepository.existsOtherConfirmedAppointmentForSlot(3L, 20L)).thenReturn(true);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment cancelled = appointmentService.cancelAppointment(20L, account("admin@test.com"), "ROLE_ADMIN");

        assertThat(cancelled.getCancellationSlotOutcome()).isEqualTo(AppointmentSlotOutcome.WITHHELD);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.BOOKED);
    }

    @Test
    void cancelAppointment_shouldRetireAndWithholdSlotWhenActiveProvenanceBecameInvalid() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        DoctorAvailability availability = new DoctorAvailability();
        availability.setId(9L);
        availability.setDoctor(doctor);
        availability.setDate(LocalDate.now().plusDays(1));
        availability.setStartTime(LocalTime.of(9, 0));
        availability.setEndTime(LocalTime.of(12, 0));
        availability.setRevision(4L);

        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        slot.setAvailability(availability);
        slot.setAvailabilityRevision(3L);
        slot.setRetired(false);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(slot);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment cancelled = appointmentService.cancelAppointment(20L, account("patient@test.com"), "ROLE_PATIENT");

        assertThat(cancelled.getCancellationSlotOutcome()).isEqualTo(AppointmentSlotOutcome.WITHHELD);
        assertThat(slot.isRetired()).isTrue();
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.AVAILABLE);
    }

    @Test
    void cancelAppointment_shouldRejectReasonOver500Characters() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        String overLimit = "x".repeat(501);

        assertThatThrownBy(() -> appointmentService.cancelAppointment(
                20L, account("patient@test.com"), "ROLE_PATIENT", overLimit))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Cancellation reason cannot exceed 500 characters");

        verify(appointmentRepository, never()).save(any());
        verifyNoInteractions(appointmentSlotRepository, auditLogService);
    }

    @Test
    void cancelAppointment_shouldRejectReasonContainingNulCharacter() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);

        assertThatThrownBy(() -> appointmentService.cancelAppointment(
                20L, account("patient@test.com"), "ROLE_PATIENT", "Reschedule\u0000visit"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Cancellation reason cannot contain NUL characters");

        assertThat(appointment.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(appointment.getCancellationReason()).isNull();
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.BOOKED);
        verify(appointmentRepository, never()).save(any());
        verifyNoInteractions(appointmentSlotRepository, auditLogService);
    }

    @Test
    void cancelAppointment_shouldThrowNotFound_whenAppointmentDoesNotExist() {
        when(appointmentRepository.findDoctorIdById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> appointmentService.cancelAppointment(999L, account("patient@test.com"), "ROLE_PATIENT"))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessage("Appointment not found");
    }

    @Test
    void cancelAppointment_shouldNormalizeUnicodeWhitespaceOnlyReasonToNull() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(slot);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment cancelled = appointmentService.cancelAppointment(
                20L, account("patient@test.com"), "ROLE_PATIENT", "\u2003\u00A0\u202F\uFEFF\u0085");

        assertThat(cancelled.getCancellationReason()).isNull();
    }

    @Test
    void cancelAppointment_shouldStripLeadingAndTrailingUnicodeWhitespaceFromReason() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(slot);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment cancelled = appointmentService.cancelAppointment(
                20L, account("patient@test.com"), "ROLE_PATIENT", "\u2003Reschedule\u2003");

        assertThat(cancelled.getCancellationReason()).isEqualTo("Reschedule");
    }

    // -------------------------------------------------------------------------
    // completeAppointment Tests
    // -------------------------------------------------------------------------

    @Test
    void completeAppointment_shouldSucceedAndLogAuditEvent_whenCompletedByDoctorOwner() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot pastSlot = createPastSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(30L, patient, doctor, pastSlot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(pastSlot);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment completed = appointmentService.completeAppointment(30L, account("doctor@test.com"), "ROLE_DOCTOR");
        verify(billService).billCompletedVisit(appointment, account("doctor@test.com"), "ROLE_DOCTOR");

        assertThat(completed.getStatus()).isEqualTo(AppointmentStatus.COMPLETED);
        assertThat(pastSlot.getStatus()).isEqualTo(SlotStatus.BOOKED);
        var order = inOrder(doctorRepository, appointmentRepository, appointmentSlotRepository);
        order.verify(doctorRepository).findByIdForUpdate(2L);
        order.verify(appointmentRepository).findByIdForUpdate(30L);
        order.verify(appointmentSlotRepository).findByIdForUpdate(3L);
        order.verify(appointmentRepository).save(appointment);
        verify(auditLogService).logEvent(
                eq(AuditEventType.DOCTOR_COMPLETED_APPOINTMENT),
                eq("doctor@test.com"),
                eq("ROLE_DOCTOR"),
                eq("Appointment"),
                eq(30L),
                contains("Completed appointment"),
                isNull()
        );
    }

    @Test
    void completeAppointment_shouldSucceedAndLogAuditEvent_whenCompletedByAdmin() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot pastSlot = createPastSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(30L, patient, doctor, pastSlot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(pastSlot);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment completed = appointmentService.completeAppointment(30L, account("admin@test.com"), "ROLE_ADMIN");

        assertThat(completed.getStatus()).isEqualTo(AppointmentStatus.COMPLETED);
        assertThat(pastSlot.getStatus()).isEqualTo(SlotStatus.BOOKED);
        var order = inOrder(appointmentRepository, appointmentSlotRepository);
        order.verify(appointmentRepository).findByIdForUpdate(30L);
        order.verify(appointmentSlotRepository).findByIdForUpdate(3L);
        order.verify(appointmentRepository).save(appointment);
        verify(auditLogService).logEvent(
                eq(AuditEventType.ADMIN_COMPLETED_APPOINTMENT),
                eq("admin@test.com"),
                eq("ROLE_ADMIN"),
                eq("Appointment"),
                eq(30L),
                contains("Completed appointment"),
                isNull()
        );
    }

    @Test
    void completeAppointment_shouldThrowForbidden_whenCallerIsPatient() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot pastSlot = createPastSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(30L, patient, doctor, pastSlot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);

        assertThatThrownBy(() -> appointmentService.completeAppointment(30L, account("patient@test.com"), "ROLE_PATIENT"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Only the assigned doctor or admin can complete this appointment");

        verify(appointmentRepository, never()).save(any());
        verify(auditLogService, never()).logEvent(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void completeAppointment_shouldThrowForbidden_whenCallerIsNonOwnerDoctor() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot pastSlot = createPastSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(30L, patient, doctor, pastSlot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);

        assertThatThrownBy(() -> appointmentService.completeAppointment(30L, account("otherdoc@test.com"), "ROLE_DOCTOR"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Only the assigned doctor or admin can complete this appointment");

        verify(appointmentRepository, never()).save(any());
    }

    @Test
    void completeAppointment_shouldThrowBadRequest_whenSlotEndTimeIsInFuture() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot futureSlot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(30L, patient, doctor, futureSlot, AppointmentStatus.CONFIRMED);

        givenLockedAppointment(appointment);
        givenLockedSlot(futureSlot);

        assertThatThrownBy(() -> appointmentService.completeAppointment(30L, account("doctor@test.com"), "ROLE_DOCTOR"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Cannot complete an appointment before its scheduled end time");

        verify(appointmentRepository, never()).save(any());
        verify(auditLogService, never()).logEvent(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void completeAppointment_shouldThrowBadRequest_whenAlreadyCompleted() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createPastSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(30L, patient, doctor, slot, AppointmentStatus.COMPLETED);

        givenLockedAppointment(appointment);

        assertThatThrownBy(() -> appointmentService.completeAppointment(30L, account("doctor@test.com"), "ROLE_DOCTOR"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Only confirmed appointments can be completed");

        verify(appointmentRepository, never()).save(any());
    }

    @Test
    void completeAppointment_shouldThrowBadRequest_whenAlreadyCancelled() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createPastSlot(3L, doctor, SlotStatus.AVAILABLE);
        Appointment appointment = createAppointment(30L, patient, doctor, slot, AppointmentStatus.CANCELLED);

        givenLockedAppointment(appointment);

        assertThatThrownBy(() -> appointmentService.completeAppointment(30L, account("doctor@test.com"), "ROLE_DOCTOR"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Only confirmed appointments can be completed");

        verify(appointmentRepository, never()).save(any());
    }

    @Test
    void completeAppointment_shouldThrowNotFound_whenAppointmentDoesNotExist() {
        when(appointmentRepository.findDoctorIdById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> appointmentService.completeAppointment(999L, account("doctor@test.com"), "ROLE_DOCTOR"))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessage("Appointment not found");
    }

    @ParameterizedTest
    @EnumSource(AppointmentStatus.class)
    void cancelAppointment_shouldCheckAuthorizationBeforeStatus(AppointmentStatus status) {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, status);
        givenLockedAppointment(appointment);

        assertThatThrownBy(() -> appointmentService.cancelAppointment(20L, account("stranger@test.com"), "ROLE_PATIENT"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("You are not allowed to cancel this appointment");

        verify(appointmentRepository, never()).findById(anyLong());
        verify(appointmentRepository, never()).save(any());
        verifyNoInteractions(appointmentSlotRepository, auditLogService);
    }

    @ParameterizedTest
    @EnumSource(AppointmentStatus.class)
    void completeAppointment_shouldCheckAuthorizationBeforeStatus(AppointmentStatus status) {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createPastSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(30L, patient, doctor, slot, status);
        givenLockedAppointment(appointment);

        assertThatThrownBy(() -> appointmentService.completeAppointment(30L, account("otherdoc@test.com"), "ROLE_DOCTOR"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Only the assigned doctor or admin can complete this appointment");

        verify(appointmentRepository, never()).findById(anyLong());
        verify(appointmentRepository, never()).save(any());
        verifyNoInteractions(appointmentSlotRepository, auditLogService);
    }

    @ParameterizedTest
    @EnumSource(value = AppointmentStatus.class, names = {"COMPLETED", "NO_SHOW"})
    void cancelAppointment_shouldRejectLockedTerminalStatus(AppointmentStatus status) {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, status);
        givenLockedAppointment(appointment);

        assertThatThrownBy(() -> appointmentService.cancelAppointment(20L, account("admin@test.com"), "ROLE_ADMIN"))
                .isInstanceOf(ConflictException.class)
                .satisfies(ex -> assertThat(((ConflictException) ex).getCode()).isEqualTo("APPOINTMENT_NOT_CANCELLABLE"));

        verify(appointmentRepository, never()).findById(anyLong());
        verify(appointmentRepository, never()).save(any());
        verifyNoInteractions(appointmentSlotRepository, auditLogService);
    }

    @ParameterizedTest
    @EnumSource(value = AppointmentStatus.class, names = "CONFIRMED", mode = EnumSource.Mode.EXCLUDE)
    void completeAppointment_shouldRejectLockedTerminalStatus(AppointmentStatus status) {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createPastSlot(3L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(30L, patient, doctor, slot, status);
        givenLockedAppointment(appointment);

        assertThatThrownBy(() -> appointmentService.completeAppointment(30L, account("admin@test.com"), "ROLE_ADMIN"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Only confirmed appointments can be completed");

        verify(appointmentRepository, never()).findById(anyLong());
        verify(appointmentRepository, never()).save(any());
        verifyNoInteractions(appointmentSlotRepository, auditLogService);
    }

    @Test
    void cancelAppointment_shouldRejectUnexpectedAvailableSlotWithoutMutation() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.AVAILABLE);
        Appointment appointment = createAppointment(20L, patient, doctor, slot, AppointmentStatus.CONFIRMED);
        givenLockedAppointment(appointment);
        givenLockedSlot(slot);

        assertThatThrownBy(() -> appointmentService.cancelAppointment(20L, account("admin@test.com"), "ROLE_ADMIN"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Appointment slot is not booked");

        assertThat(appointment.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.AVAILABLE);
        verify(appointmentRepository, never()).save(any());
        verifyNoInteractions(auditLogService);
    }

    @Test
    void completeAppointment_shouldRejectUnexpectedAvailableSlotWithoutMutation() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        AppointmentSlot slot = createPastSlot(3L, doctor, SlotStatus.AVAILABLE);
        Appointment appointment = createAppointment(30L, patient, doctor, slot, AppointmentStatus.CONFIRMED);
        givenLockedAppointment(appointment);
        givenLockedSlot(slot);

        assertThatThrownBy(() -> appointmentService.completeAppointment(30L, account("admin@test.com"), "ROLE_ADMIN"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Appointment slot is not booked");

        assertThat(appointment.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.AVAILABLE);
        verify(appointmentRepository, never()).save(any());
        verifyNoInteractions(auditLogService);
    }

    @Test
    void bookAndCancelEnforcePublicApprovalAndDoctorRoleAcrossV1AndV2() {
        AppointmentService guardedService = new AppointmentService(
                appointmentRepository, appointmentSlotRepository, patientRepository, doctorRepository,
                auditLogService, doctorApplicationRepository, userRepository, billService, Clock.system(IST));

        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        UUID version = UUID.randomUUID();
        DoctorAvailability availability = new DoctorAvailability();
        availability.setId(9L);
        availability.setDoctor(doctor);
        availability.setDate(LocalDate.now().plusDays(1));
        availability.setStartTime(LocalTime.of(9, 0));
        availability.setEndTime(LocalTime.of(12, 0));
        availability.setRevision(1L);

        AppointmentSlot v1Slot = createSlot(3L, doctor, SlotStatus.AVAILABLE);
        v1Slot.setAvailability(availability);
        v1Slot.setAvailabilityRevision(1L);
        v1Slot.setRetired(false);

        AppointmentSlot v2Slot = createSlot(4L, doctor, SlotStatus.AVAILABLE);
        v2Slot.setAvailability(availability);
        v2Slot.setAvailabilityRevision(1L);
        v2Slot.setOfferVersion(version);
        v2Slot.setRetired(false);

        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        when(patientRepository.findByUser_Id(patient.getUser().getId())).thenReturn(Optional.of(patient));
        when(appointmentSlotRepository.findDoctorIdById(4L)).thenReturn(Optional.of(2L));
        when(doctorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(doctor));
        when(appointmentSlotRepository.findByIdForUpdate(4L)).thenReturn(Optional.of(v2Slot));
        // Deliberately leave doctorApplicationRepository.isEligibleForDoctorOperations unstubbed -> returns false (fail-closed)

        assertThatThrownBy(() -> guardedService.bookAppointment(
                1L, 2L, 3L, v1Slot.getDate(), "V1 unapproved", account("patient@test.com")))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor is not approved for patient appointments");
        assertThatThrownBy(() -> guardedService.bookVersionedOffer(
                4L, v2Slot.getDate(), version, "V2 unapproved", account("patient@test.com")))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor is not approved for patient appointments");

        v1Slot.setStatus(SlotStatus.BOOKED);
        UUID bookedVersion = UUID.randomUUID();
        v1Slot.setOfferVersion(bookedVersion);
        Appointment v1Booked = createAppointment(21L, patient, doctor, v1Slot, AppointmentStatus.CONFIRMED);
        when(appointmentRepository.findDoctorIdById(21L)).thenReturn(Optional.of(2L));
        when(appointmentRepository.findByIdForUpdate(21L)).thenReturn(Optional.of(v1Booked));
        when(appointmentSlotRepository.findByIdForUpdate(3L)).thenReturn(Optional.of(v1Slot));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        Appointment cancelled = guardedService.cancelAppointment(21L, account("patient@test.com"), "ROLE_PATIENT", "Cancel");
        assertThat(cancelled.getCancellationSlotOutcome()).isEqualTo(AppointmentSlotOutcome.WITHHELD);
        assertThat(v1Slot.isRetired()).isTrue();
        assertThat(v1Slot.getOfferVersion()).isNotNull().isNotEqualTo(bookedVersion);
    }

    @Test
    void staleSessionRolesAreRejectedAcrossCancelReadCompleteAndV1Booking() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        stubApprovedDoctor(doctor);
        AppointmentSlot slot = createPastSlot(3L, doctor, SlotStatus.BOOKED);
        slot.setDate(LocalDate.now().plusDays(1));
        Appointment appointment = createAppointment(30L, patient, doctor, slot, AppointmentStatus.CONFIRMED);
        givenLockedAppointment(appointment);
        when(appointmentRepository.findById(30L)).thenReturn(Optional.of(appointment));

        // Demoted doctor holding stale ROLE_DOCTOR or ROLE_PATIENT session cannot act on doctor-side appointment
        stubUserRole("doctor@test.com", Role.PATIENT);
        doctor.getUser().setRole(Role.PATIENT);
        assertThatThrownBy(() -> appointmentService.cancelAppointment(30L, account("doctor@test.com"), "ROLE_DOCTOR", "Cancel"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> appointmentService.completeAppointment(30L, account("doctor@test.com"), "ROLE_DOCTOR"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> appointmentService.getAppointments(account("doctor@test.com"), "ROLE_DOCTOR"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> appointmentService.getAppointmentById(30L, account("doctor@test.com"), "ROLE_DOCTOR"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> appointmentService.getAppointmentById(30L, account("doctor@test.com"), "ROLE_PATIENT"))
                .isInstanceOf(ForbiddenException.class);

        // Demoted admin holding stale ROLE_ADMIN claim is rejected across read/cancel/complete
        stubUserRole("admin@test.com", Role.PATIENT);
        assertThatThrownBy(() -> appointmentService.getAppointments(account("admin@test.com"), "ROLE_ADMIN"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> appointmentService.getAppointmentById(30L, account("admin@test.com"), "ROLE_ADMIN"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> appointmentService.cancelAppointment(30L, account("admin@test.com"), "ROLE_ADMIN", "Cancel"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> appointmentService.completeAppointment(30L, account("admin@test.com"), "ROLE_ADMIN"))
                .isInstanceOf(ForbiddenException.class);

        // Promoted patient holding Role.DOCTOR cannot book V1 appointments
        stubUserRole("patient@test.com", Role.DOCTOR);
        assertThatThrownBy(() -> appointmentService.bookAppointment(
                1L, 2L, 3L, slot.getDate(), "V1 stale role", account("patient@test.com")))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Only patients can book an appointment");
    }

    @Test
    void constructorRejectsNullDependenciesAndMissingUserIdFailsClosed() {
        assertThatThrownBy(() -> new AppointmentService(
                appointmentRepository, appointmentSlotRepository, patientRepository, doctorRepository,
                auditLogService, null, userRepository, billService, Clock.system(IST)))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("DoctorApplicationRepository is required");
        assertThatThrownBy(() -> new AppointmentService(
                appointmentRepository, appointmentSlotRepository, patientRepository, doctorRepository,
                auditLogService, doctorApplicationRepository, null, billService, Clock.system(IST)))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("UserRepository is required");

        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        doctor.getUser().setId(null);
        AppointmentSlot slot = createSlot(3L, doctor, SlotStatus.AVAILABLE);
        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        when(doctorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(doctor));

        assertThatThrownBy(() -> appointmentService.bookAppointment(
                1L, 2L, slot.getId(), slot.getDate(), "Transient user id", account("patient@test.com")))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Doctor is not approved for patient appointments");
    }

    @Test
    void bookingRejectsPatientPromotedToDoctorWhileWaitingForScheduleLock() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        stubApprovedDoctor(doctor);
        AppointmentSlot v1Slot = createSlot(3L, doctor, SlotStatus.AVAILABLE);
        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        when(doctorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(doctor));
        when(appointmentSlotRepository.findDoctorIdById(3L)).thenReturn(Optional.of(2L));
        when(appointmentSlotRepository.findByIdForUpdate(3L)).thenReturn(Optional.of(v1Slot));

        long patientUserId = account("patient@test.com").id();
        when(userRepository.findRoleById(patientUserId)).thenReturn(Optional.of(Role.PATIENT), Optional.of(Role.DOCTOR));
        assertThatThrownBy(() -> appointmentService.bookAppointment(
                1L, 2L, 3L, v1Slot.getDate(), "Promoted mid-wait", account("patient@test.com")))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Only patients can book an appointment");

        AppointmentSlot v2Offer = createSlot(4L, doctor, SlotStatus.AVAILABLE);
        UUID offerVersion = UUID.randomUUID();
        v2Offer.setOfferVersion(offerVersion);
        when(patientRepository.findByUser_Id(patientUserId)).thenReturn(Optional.of(patient));
        when(appointmentSlotRepository.findDoctorIdById(4L)).thenReturn(Optional.of(2L));
        when(appointmentSlotRepository.findByIdForUpdate(4L)).thenReturn(Optional.of(v2Offer));
        when(userRepository.findRoleById(patientUserId)).thenReturn(Optional.of(Role.PATIENT), Optional.of(Role.DOCTOR));

        assertThatThrownBy(() -> appointmentService.bookVersionedOffer(
                4L, v2Offer.getDate(), offerVersion, "V2 promoted mid-wait", patientUserId, account("patient@test.com")))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Only patients can book an appointment");

        verify(appointmentRepository, never()).save(any());
    }

    @Test
    void bookingRejectsSessionInvalidatedOrSwitchedWhileWaitingForScheduleLock() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        stubApprovedDoctor(doctor);
        long patientUserId = account("patient@test.com").id();
        AppointmentSlot v2Offer = createSlot(5L, doctor, SlotStatus.AVAILABLE);
        UUID offerVersion = UUID.randomUUID();
        v2Offer.setOfferVersion(offerVersion);
        when(patientRepository.findByUser_Id(patientUserId)).thenReturn(Optional.of(patient));
        when(doctorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(doctor));
        when(appointmentSlotRepository.findDoctorIdById(5L)).thenReturn(Optional.of(2L));

        java.util.concurrent.atomic.AtomicBoolean sessionValid = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(appointmentSlotRepository.findByIdForUpdate(5L)).thenAnswer(inv -> {
            sessionValid.set(false);
            return Optional.of(v2Offer);
        });

        assertThatThrownBy(() -> appointmentService.bookVersionedOffer(
                5L, v2Offer.getDate(), offerVersion, "Session switched mid-wait",
                patientUserId, sessionValid::get, account("patient@test.com")))
                .isInstanceOf(ConflictException.class)
                .satisfies(ex -> assertThat(((ConflictException) ex).getCode()).isEqualTo("ACCOUNT_SWITCHED"));

        verify(appointmentRepository, never()).save(any());
    }

    @Test
    void bookingRejectsNulAndOverlengthReasonsBeforeSaving() {
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        stubApprovedDoctor(doctor);
        AppointmentSlot slot = createSlot(6L, doctor, SlotStatus.AVAILABLE);
        when(patientRepository.findById(1L)).thenReturn(Optional.of(patient));
        when(doctorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(doctor));
        when(appointmentSlotRepository.findDoctorIdById(6L)).thenReturn(Optional.of(2L));
        when(appointmentSlotRepository.findByIdForUpdate(6L)).thenReturn(Optional.of(slot));
        when(appointmentSlotRepository.isBookable(6L)).thenReturn(true);

        assertThatThrownBy(() -> appointmentService.bookAppointment(
                1L, 2L, 6L, slot.getDate(), "Follow\0up", account("patient@test.com")))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Appointment reason cannot contain NUL characters");

        assertThatThrownBy(() -> appointmentService.bookAppointment(
                1L, 2L, 6L, slot.getDate(), "r".repeat(256), account("patient@test.com")))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Appointment reason is required and must be at most 255 characters");

        verify(appointmentRepository, never()).save(any());
    }

    @Test
    void cancellationAndCompletionAbortAfterLockWaitIfSessionWasRevoked() {
        var registry = new com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry();
        Patient patient = createPatient(1L, "patient@test.com");
        Doctor doctor = createDoctor(2L, "doctor@test.com");
        stubApprovedDoctor(doctor);
        AppointmentSlot bookedSlot = createSlot(7L, doctor, SlotStatus.BOOKED);
        Appointment appointment = createAppointment(40L, patient, doctor, bookedSlot, AppointmentStatus.CONFIRMED);

        when(appointmentRepository.findDoctorIdById(40L)).thenReturn(Optional.of(2L));
        when(doctorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(doctor));
        when(appointmentRepository.findByIdForUpdate(40L)).thenReturn(Optional.of(appointment));

        var cancelSession = new org.springframework.mock.web.MockHttpSession();
        var cancelReq = new org.springframework.mock.web.MockHttpServletRequest();
        cancelReq.setSession(cancelSession);
        cancelReq.setAttribute(
                com.harsh.hospitalmanagement.config.SecurityConfig.ACTIVE_SESSION_REVOCATION_REGISTRY_ATTR,
                registry);
        when(appointmentSlotRepository.findByIdForUpdate(7L)).thenAnswer(invocation -> {
            registry.markSessionRevoked(cancelSession.getId());
            return Optional.of(bookedSlot);
        });

        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(cancelReq));
        try {
            assertThatThrownBy(() -> appointmentService.cancelAppointment(
                    40L, account("patient@test.com"), "ROLE_PATIENT", "Revoked during lock"))
                    .isInstanceOf(ConflictException.class)
                    .satisfies(ex -> assertThat(((ConflictException) ex).getCode()).isEqualTo("ACCOUNT_SWITCHED"));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }

        var completeSession = new org.springframework.mock.web.MockHttpSession();
        var completeReq = new org.springframework.mock.web.MockHttpServletRequest();
        completeReq.setSession(completeSession);
        completeReq.setAttribute(
                com.harsh.hospitalmanagement.config.SecurityConfig.ACTIVE_SESSION_REVOCATION_REGISTRY_ATTR,
                registry);
        when(appointmentSlotRepository.findByIdForUpdate(7L)).thenAnswer(invocation -> {
            registry.markSessionRevoked(completeSession.getId());
            return Optional.of(bookedSlot);
        });

        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(completeReq));
        try {
            assertThatThrownBy(() -> appointmentService.completeAppointment(
                    40L, account("doctor@test.com"), "ROLE_DOCTOR"))
                    .isInstanceOf(ConflictException.class)
                    .satisfies(ex -> assertThat(((ConflictException) ex).getCode()).isEqualTo("ACCOUNT_SWITCHED"));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }

        verify(appointmentRepository, never()).save(any());
        verify(appointmentSlotRepository, never()).save(any());
    }
}
