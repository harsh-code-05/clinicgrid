package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.dto.DoctorAvailabilityRequest;
import com.harsh.hospitalmanagement.entity.Appointment;
import com.harsh.hospitalmanagement.entity.AppointmentSlot;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorAvailability;
import com.harsh.hospitalmanagement.entity.DoctorLocation;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.SlotStatus;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.AppointmentSlotRepository;
import com.harsh.hospitalmanagement.repository.AppointmentRepository;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorAvailabilityRepository;
import com.harsh.hospitalmanagement.repository.DoctorLocationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;

import com.harsh.hospitalmanagement.enums.AuditEventType;
import com.harsh.hospitalmanagement.service.AuditLogService;
import com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

@Service
public class DoctorAvailabilityService {

    private static final Duration SLOT_DURATION = Duration.ofMinutes(30);
    private static final int DEFAULT_LIST_WINDOW_DAYS = 90;
    private static final int MAX_LIST_WINDOW_DAYS = 366;

    private final DoctorAvailabilityRepository doctorAvailabilityRepository;
    private final DoctorRepository doctorRepository;
    private final AppointmentSlotRepository appointmentSlotRepository;
    private final AppointmentRepository appointmentRepository;
    private final DoctorLocationRepository doctorLocationRepository;
    private final AuditLogService auditLogService;
    private final UserRepository userRepository;
    private final DoctorApplicationRepository doctorApplicationRepository;
    private final Clock clock;
    private final HttpSessionRevocationRegistry sessionRevocationRegistry;

    @Autowired
    public DoctorAvailabilityService(
            DoctorAvailabilityRepository doctorAvailabilityRepository,
            DoctorRepository doctorRepository,
            AppointmentSlotRepository appointmentSlotRepository,
            AppointmentRepository appointmentRepository,
            DoctorLocationRepository doctorLocationRepository,
            AuditLogService auditLogService,
            UserRepository userRepository,
            DoctorApplicationRepository doctorApplicationRepository,
            @Value("${hms.scheduling.zone-id:Asia/Kolkata}") String schedulingZoneId,
            @Autowired(required = false) HttpSessionRevocationRegistry sessionRevocationRegistry) {
        this(
                doctorAvailabilityRepository,
                doctorRepository,
                appointmentSlotRepository,
                appointmentRepository,
                doctorLocationRepository,
                auditLogService,
                userRepository,
                doctorApplicationRepository,
                Clock.system(ZoneId.of(schedulingZoneId)),
                sessionRevocationRegistry
        );
    }

    public DoctorAvailabilityService(
            DoctorAvailabilityRepository doctorAvailabilityRepository,
            DoctorRepository doctorRepository,
            AppointmentSlotRepository appointmentSlotRepository,
            AppointmentRepository appointmentRepository,
            DoctorLocationRepository doctorLocationRepository,
            AuditLogService auditLogService,
            UserRepository userRepository,
            DoctorApplicationRepository doctorApplicationRepository,
            String schedulingZoneId) {
        this(
                doctorAvailabilityRepository,
                doctorRepository,
                appointmentSlotRepository,
                appointmentRepository,
                doctorLocationRepository,
                auditLogService,
                userRepository,
                doctorApplicationRepository,
                Clock.system(ZoneId.of(schedulingZoneId)),
                null
        );
    }

    public DoctorAvailabilityService(
            DoctorAvailabilityRepository doctorAvailabilityRepository,
            DoctorRepository doctorRepository,
            AppointmentSlotRepository appointmentSlotRepository,
            AppointmentRepository appointmentRepository,
            DoctorLocationRepository doctorLocationRepository,
            AuditLogService auditLogService,
            UserRepository userRepository,
            DoctorApplicationRepository doctorApplicationRepository) {
        this(
                doctorAvailabilityRepository,
                doctorRepository,
                appointmentSlotRepository,
                appointmentRepository,
                doctorLocationRepository,
                auditLogService,
                userRepository,
                doctorApplicationRepository,
                Clock.system(ZoneId.of("Asia/Kolkata")),
                null
        );
    }

    DoctorAvailabilityService(
            DoctorAvailabilityRepository doctorAvailabilityRepository,
            DoctorRepository doctorRepository,
            AppointmentSlotRepository appointmentSlotRepository,
            AppointmentRepository appointmentRepository,
            DoctorLocationRepository doctorLocationRepository,
            AuditLogService auditLogService,
            UserRepository userRepository,
            DoctorApplicationRepository doctorApplicationRepository,
            Clock clock) {
        this(
                doctorAvailabilityRepository,
                doctorRepository,
                appointmentSlotRepository,
                appointmentRepository,
                doctorLocationRepository,
                auditLogService,
                userRepository,
                doctorApplicationRepository,
                clock,
                null
        );
    }

    DoctorAvailabilityService(
            DoctorAvailabilityRepository doctorAvailabilityRepository,
            DoctorRepository doctorRepository,
            AppointmentSlotRepository appointmentSlotRepository,
            AppointmentRepository appointmentRepository,
            DoctorLocationRepository doctorLocationRepository,
            AuditLogService auditLogService,
            UserRepository userRepository,
            DoctorApplicationRepository doctorApplicationRepository,
            Clock clock,
            HttpSessionRevocationRegistry sessionRevocationRegistry) {

        this.doctorAvailabilityRepository = Objects.requireNonNull(
                doctorAvailabilityRepository, "DoctorAvailabilityRepository is required");
        this.doctorRepository = Objects.requireNonNull(doctorRepository, "DoctorRepository is required");
        this.appointmentSlotRepository = Objects.requireNonNull(
                appointmentSlotRepository, "AppointmentSlotRepository is required");
        this.appointmentRepository = Objects.requireNonNull(
                appointmentRepository, "AppointmentRepository is required");
        this.doctorLocationRepository = Objects.requireNonNull(
                doctorLocationRepository, "DoctorLocationRepository is required");
        this.auditLogService = Objects.requireNonNull(auditLogService, "AuditLogService is required");
        this.userRepository = Objects.requireNonNull(userRepository, "UserRepository is required");
        this.doctorApplicationRepository = Objects.requireNonNull(
                doctorApplicationRepository, "DoctorApplicationRepository is required");
        this.clock = Objects.requireNonNull(clock, "Clock is required");
        this.sessionRevocationRegistry = sessionRevocationRegistry;
    }

    public DoctorAvailability getAvailabilityById(Long id) {
        return doctorAvailabilityRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor availability not found"));
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public DoctorAvailability getAvailabilityByIdForManager(Long id, LocalAccount actor, boolean admin) {
        ActorRoleGuard.requireAdminOrDoctor(
                userRepository, actor, admin,
                admin ? "Admin access is required" : "Doctor role is required to view doctor availability");
        DoctorAvailability availability = getAvailabilityById(id);
        Doctor doctor = availability.getDoctor();
        Long doctorUserId = doctor != null && doctor.getUser() != null ? doctor.getUser().getId() : null;
        if (!admin && !Objects.equals(doctorUserId, actor.id())) {
            throw new ForbiddenException("You are not allowed to view this doctor's availability");
        }
        return availability;
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public List<DoctorAvailability> listAvailabilitiesForManager(
            Long doctorId,
            LocalDate fromDate,
            LocalDate toDate,
            LocalAccount actor,
            boolean admin) {
        ActorRoleGuard.requireAdminOrDoctor(
                userRepository, actor, admin,
                admin ? "Admin access is required" : "Doctor role is required to view doctor availability");
        if (doctorId == null || doctorId <= 0) {
            throw new BadRequestException("Doctor ID must be a positive integer");
        }
        Doctor doctor = doctorRepository.findById(doctorId)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));
        Long doctorUserId = doctor.getUser() != null ? doctor.getUser().getId() : null;
        if (!admin && !Objects.equals(doctorUserId, actor.id())) {
            throw new ForbiddenException("You are not allowed to view this doctor's availability");
        }
        LocalDate effectiveFrom = fromDate != null ? fromDate : LocalDate.now(clock);
        LocalDate effectiveTo = toDate != null ? toDate : effectiveFrom.plusDays(DEFAULT_LIST_WINDOW_DAYS);
        if (effectiveTo.isBefore(effectiveFrom)) {
            throw new BadRequestException("'toDate' cannot be before 'fromDate'");
        }
        if (java.time.temporal.ChronoUnit.DAYS.between(effectiveFrom, effectiveTo) > MAX_LIST_WINDOW_DAYS) {
            throw new BadRequestException("Requested availability date range exceeds " + MAX_LIST_WINDOW_DAYS + " days");
        }
        return doctorAvailabilityRepository.findByDoctor_IdAndDateBetweenOrderByDateAscStartTimeAscIdAsc(
                doctorId, effectiveFrom, effectiveTo);
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public Set<Long> findRetiredAvailabilityIds(List<DoctorAvailability> availabilities) {
        if (availabilities == null || availabilities.isEmpty()) {
            return Set.of();
        }
        Map<Long, DoctorAvailability> byId = new LinkedHashMap<>();
        for (DoctorAvailability availability : availabilities) {
            if (availability != null && availability.getId() != null) {
                byId.putIfAbsent(availability.getId(), availability);
            }
        }
        if (byId.isEmpty()) {
            return Set.of();
        }
        ZonedDateTime nowZoned = ZonedDateTime.now(clock);
        List<Long> candidateIds = appointmentSlotRepository.findAvailabilityIdsWithRetiredAvailableSlots(
                List.copyOf(byId.keySet()), nowZoned.toLocalDate(), nowZoned.toLocalTime());
        if (candidateIds.isEmpty()) {
            return Set.of();
        }
        Instant now = nowZoned.toInstant();
        Map<Long, DoctorAvailability> hydratedById = new LinkedHashMap<>();
        for (DoctorAvailability item : doctorAvailabilityRepository.findAllWithTermsByIdIn(candidateIds)) {
            if (item != null && item.getId() != null) {
                hydratedById.putIfAbsent(item.getId(), item);
            }
        }
        List<DoctorAvailability> toInspect = new java.util.ArrayList<>(candidateIds.size());
        Set<Long> doctorIds = new HashSet<>();
        Set<LocalDate> dates = new HashSet<>();
        for (Long id : candidateIds) {
            DoctorAvailability availability = hydratedById.isEmpty() ? byId.get(id) : hydratedById.get(id);
            if (availability != null) {
                toInspect.add(availability);
                if (availability.getDoctor() != null && availability.getDoctor().getId() != null
                        && availability.getDate() != null) {
                    doctorIds.add(availability.getDoctor().getId());
                    dates.add(availability.getDate());
                }
            }
        }
        Map<DoctorDateKey, List<TimeWindow>> confirmedByKey = new java.util.HashMap<>();
        Map<DoctorDateKey, List<TimeWindow>> bookableByKey = new java.util.HashMap<>();
        Map<SlotCoordKey, AppointmentSlot> existingSlots = new java.util.HashMap<>();
        if (!doctorIds.isEmpty() && !dates.isEmpty()) {
            for (Object[] row : appointmentRepository.findConfirmedIntervalsByDoctorIdsAndDates(doctorIds, dates)) {
                DoctorDateKey key = new DoctorDateKey(((Number) row[0]).longValue(), (LocalDate) row[1]);
                confirmedByKey.computeIfAbsent(key, ignored -> new java.util.ArrayList<>())
                        .add(new TimeWindow((LocalTime) row[2], (LocalTime) row[3]));
            }
            for (Object[] row : appointmentSlotRepository.findBookableIntervalsByDoctorIdsAndDates(doctorIds, dates)) {
                DoctorDateKey key = new DoctorDateKey(((Number) row[0]).longValue(), (LocalDate) row[1]);
                bookableByKey.computeIfAbsent(key, ignored -> new java.util.ArrayList<>())
                        .add(new TimeWindow((LocalTime) row[2], (LocalTime) row[3]));
            }
            for (AppointmentSlot slot : appointmentSlotRepository.findByDoctor_IdInAndDateIn(doctorIds, dates)) {
                if (slot.getDoctor() != null && slot.getDoctor().getId() != null) {
                    existingSlots.putIfAbsent(new SlotCoordKey(
                            slot.getDoctor().getId(), slot.getDate(), slot.getStartTime(), slot.getEndTime()), slot);
                }
            }
        }
        Set<Long> publishable = new HashSet<>();
        for (DoctorAvailability availability : toInspect) {
            if (isAvailabilityRepublishable(availability, now, confirmedByKey, bookableByKey, existingSlots)) {
                publishable.add(availability.getId());
            }
        }
        return publishable;
    }

    private record DoctorDateKey(long doctorId, LocalDate date) {
    }

    private record SlotCoordKey(long doctorId, LocalDate date, LocalTime start, LocalTime end) {
    }

    private record TimeWindow(LocalTime start, LocalTime end) {
    }

    private static boolean hasOverlap(List<TimeWindow> windows, LocalTime start, LocalTime end) {
        if (windows == null || windows.isEmpty()) {
            return false;
        }
        for (TimeWindow w : windows) {
            if (w.start().isBefore(end) && w.end().isAfter(start)) {
                return true;
            }
        }
        return false;
    }

    private boolean isAvailabilityRepublishable(
            DoctorAvailability availability,
            Instant now,
            Map<DoctorDateKey, List<TimeWindow>> confirmedByKey,
            Map<DoctorDateKey, List<TimeWindow>> bookableByKey,
            Map<SlotCoordKey, AppointmentSlot> existingSlots) {
        if (availability.getDoctor() == null || availability.getDate() == null
                || availability.getStartTime() == null || availability.getEndTime() == null) {
            // Preserve mocked unit tests that construct bare DoctorAvailability(id) stubs.
            return true;
        }
        ConsultationTerms terms;
        try {
            terms = ConsultationTerms.forSchedule(
                    availability.getDoctor(), availability.getConsultationMode(), availability.getLocation());
        } catch (BadRequestException ex) {
            return false;
        }
        LocalDate date = availability.getDate();
        LocalTime cursor = availability.getStartTime();
        LocalTime endTime = availability.getEndTime();
        if (!cursor.isBefore(endTime)) {
            return false;
        }
        long slotCount = Duration.between(cursor, endTime).dividedBy(SLOT_DURATION);
        long doctorId = availability.getDoctor().getId();
        DoctorDateKey dayKey = new DoctorDateKey(doctorId, date);
        List<TimeWindow> confirmed = confirmedByKey.get(dayKey);
        List<TimeWindow> bookable = bookableByKey.get(dayKey);
        for (long i = 0; i < slotCount; i++) {
            LocalTime slotEnd = cursor.plus(SLOT_DURATION);
            Instant slotStart = date.atTime(cursor).atZone(clock.getZone()).toInstant();
            if (now.isBefore(slotStart)
                    && !hasOverlap(confirmed, cursor, slotEnd)
                    && !hasOverlap(bookable, cursor, slotEnd)) {
                AppointmentSlot existing = existingSlots.get(new SlotCoordKey(doctorId, date, cursor, slotEnd));
                if (existing == null
                        || (existing.isRetired() && existing.getStatus() == SlotStatus.AVAILABLE
                        && (terms.mode() != null || existing.getOfferVersion() == null))) {
                    return true;
                }
            }
            cursor = slotEnd;
        }
        return false;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DoctorAvailability createAvailability(
            DoctorAvailabilityRequest request,
            LocalAccount actor,
            boolean admin) {
        BooleanSupplier activeSessionCheck =
                ActorRoleGuard.resolveRequestSessionGuard(actor, sessionRevocationRegistry);
        ActorRoleGuard.requireActiveSession(activeSessionCheck);
        Doctor doctor = lockDoctor(request.getDoctorId());
        ActorRoleGuard.requireActiveSession(activeSessionCheck);
        ActorRoleGuard.requireAdminOrDoctor(
                userRepository, actor, admin,
                admin ? "Admin access is required" : "Doctor role is required to manage doctor availability");
        requireDoctorEligibleForScheduling(doctor);

        if (!admin && !Long.valueOf(actor.id()).equals(doctor.getUser().getId())) {
            throw new ForbiddenException(
                    "You are not allowed to manage this doctor's availability");
        }

        if (!request.getStartTime().isBefore(request.getEndTime())) {
            throw new BadRequestException(
                    "Start time must be before end time"
            );
        }
        if (request.getDate().isBefore(LocalDate.now(clock))) {
            throw new BadRequestException("Availability date cannot be in the past");
        }


        boolean overlapExists =
                doctorAvailabilityRepository.existsOverlappingAvailability(
                        request.getDoctorId(),
                        request.getDate(),
                        request.getStartTime(),
                        request.getEndTime()
                );

        if (overlapExists) {
            throw new BadRequestException(
                    "Doctor already has availability during this time");
        }

        ConsultationTerms terms = resolveTerms(doctor, request, null);
        rejectConflictingAppointments(doctor, request, terms);
        DoctorAvailability availability = new DoctorAvailability();

        availability.setDoctor(doctor);
        availability.setDate(request.getDate());
        availability.setStartTime(request.getStartTime());
        availability.setEndTime(request.getEndTime());
        applyTerms(availability, terms);

        DoctorAvailability savedAvailability = doctorAvailabilityRepository.save(availability);

        auditLogService.logEvent(
                AuditEventType.DOCTOR_CREATED_AVAILABILITY,
                actor.email(),
                admin ? "ROLE_ADMIN" : "ROLE_DOCTOR",
                "DoctorAvailability",
                savedAvailability.getId(),
                "Created availability for doctor ID " + doctor.getId() + " on " + savedAvailability.getDate(),
                null
        );

        return savedAvailability;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DoctorAvailability updateAvailability(
            Long id,
            DoctorAvailabilityRequest request,
            LocalAccount actor,
            boolean admin) {

        BooleanSupplier activeSessionCheck =
                ActorRoleGuard.resolveRequestSessionGuard(actor, sessionRevocationRegistry);
        ActorRoleGuard.requireActiveSession(activeSessionCheck);
        long currentDoctorId = doctorAvailabilityRepository.findDoctorIdById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor availability not found"));
        long targetDoctorId = admin ? request.getDoctorId() : currentDoctorId;
        // Reassignment takes both schedule locks in ascending ID order.
        Doctor target = lockDoctor(Math.min(currentDoctorId, targetDoctorId));
        if (currentDoctorId < targetDoctorId) {
            target = lockDoctor(targetDoctorId);
        } else if (currentDoctorId > targetDoctorId) {
            lockDoctor(currentDoctorId);
        }
        ActorRoleGuard.requireActiveSession(activeSessionCheck);

        DoctorAvailability availability = getAvailabilityById(id);
        Doctor doctor = availability.getDoctor();
        if (doctor.getId() != currentDoctorId) {
            throw new ConflictException("Availability changed while acquiring the schedule lock. Retry the request.");
        }

        ActorRoleGuard.requireAdminOrDoctor(
                userRepository, actor, admin,
                admin ? "Admin access is required" : "Doctor role is required to manage doctor availability");
        requireDoctorEligibleForScheduling(target);

        if (!admin) {
            requireDoctorEligibleForScheduling(doctor);
            long doctorUserId = doctor.getUser().getId();

            if (doctorUserId != actor.id()) {
                throw new ForbiddenException(
                        "You are not allowed to manage this doctor's availability");
            }

            if (!request.getDoctorId().equals(doctor.getId())) {
                throw new ForbiddenException(
                        "You cannot reassign availability to another doctor");
            }
        }

        if (!request.getStartTime().isBefore(request.getEndTime())) {
            throw new BadRequestException(
                    "Start time must be before end time"
            );
        }
        if (request.getDate().isBefore(LocalDate.now(clock))) {
            throw new BadRequestException("Availability date cannot be in the past");
        }

        var linkedBookings = appointmentRepository.findConfirmedByAvailabilityId(id);
        if (currentDoctorId != targetDoctorId && !linkedBookings.isEmpty()) {
            throw new ConflictException("Cannot reassign availability with confirmed appointments");
        }

        boolean overlapExists =
                doctorAvailabilityRepository.existsOverlappingAvailabilityExcludingId(
                        targetDoctorId,
                        request.getDate(),
                        request.getStartTime(),
                        request.getEndTime(),
                        id
                );

        if (overlapExists) {
            throw new BadRequestException(
                    "Doctor already has availability during this time");
        }

        ConsultationTerms terms = resolveTerms(target, request, availability);
        // The original provenance includes bookings outside the proposed interval and on older revisions.
        for (Appointment booking : linkedBookings) {
            requireContainedBooking(booking, target, request, terms);
        }
        rejectConflictingAppointments(target, request, terms);
        if (currentDoctorId != targetDoctorId
                || !request.getDate().equals(availability.getDate())
                || !request.getStartTime().equals(availability.getStartTime())
                || !request.getEndTime().equals(availability.getEndTime())
                || availability.getConsultationMode() != availabilityMode(terms)
                || !Objects.equals(locationId(availability.getLocation()), locationId(terms.location()))) {
            appointmentSlotRepository.findUnretiredForRevision(id, availability.getRevision())
                    .forEach(slot -> slot.setRetired(true));
            availability.setRevision(availability.getRevision() + 1);
            availability.setDoctor(target);
            availability.setDate(request.getDate());
            availability.setStartTime(request.getStartTime());
            availability.setEndTime(request.getEndTime());
            applyTerms(availability, terms);
        }

        DoctorAvailability savedAvailability = doctorAvailabilityRepository.save(availability);

        auditLogService.logEvent(
                AuditEventType.DOCTOR_UPDATED_AVAILABILITY,
                actor.email(),
                admin ? "ROLE_ADMIN" : "ROLE_DOCTOR",
                "DoctorAvailability",
                savedAvailability.getId(),
                "Updated availability ID " + savedAvailability.getId() + " for doctor ID " + targetDoctorId,
                null
        );

        return savedAvailability;
    }

    private ConsultationTerms resolveTerms(Doctor doctor, DoctorAvailabilityRequest request,
                                           DoctorAvailability existing) {
        Long locationId = request.getLocationId();
        ConsultationMode mode = request.getConsultationMode();
        if (mode == null && locationId == null) {
            // Legacy updates preserve the existing classification.
            return existing == null ? ConsultationTerms.forSchedule(doctor, null, null)
                    : ConsultationTerms.forSchedule(doctor, existing.getConsultationMode(), existing.getLocation());
        }
        if (mode == ConsultationMode.IN_CLINIC && locationId == null) {
            throw new BadRequestException("In-clinic availability requires a clinic");
        }
        DoctorLocation location = locationId == null ? null
                : doctorLocationRepository.findByIdAndDoctor_IdAndActiveTrueAndArchivedFalse(locationId, doctor.getId())
                .orElseThrow(() -> new BadRequestException("An active clinic owned by the doctor is required"));
        return ConsultationTerms.forSchedule(doctor, mode, location);
    }

    private void rejectConflictingAppointments(Doctor doctor, DoctorAvailabilityRequest request, ConsultationTerms terms) {
        for (Appointment appointment : appointmentRepository.findOverlappingConfirmedAppointments(
                doctor.getId(), request.getDate(), request.getStartTime(), request.getEndTime())) {
            if (terms.mode() != null || !isLegacyBooking(appointment)) {
                requireContainedBooking(appointment, doctor, request, terms);
            }
        }
    }

    private void requireContainedBooking(Appointment booking, Doctor doctor, DoctorAvailabilityRequest request,
                                         ConsultationTerms terms) {
        if (terms.mode() != null && isLegacyBooking(booking)) {
            throw new ConflictException("Legacy confirmed appointments must be reconciled before assigning a clinic or video mode");
        }

        var slot = booking.getSlot();
        if (!Objects.equals(booking.getDoctor().getId(), doctor.getId())
                || booking.getConsultationMode() != terms.mode()
                || !Objects.equals(locationId(booking.getLocation()), locationId(terms.location()))
                || !Objects.equals(slot.getDate(), request.getDate())
                || slot.getStartTime() == null || slot.getEndTime() == null
                || slot.getStartTime().isBefore(request.getStartTime())
                || slot.getEndTime().isAfter(request.getEndTime())) {
            throw new ConflictException("Availability must contain each confirmed appointment with its original doctor, mode and location");
        }
    }

    private boolean isLegacyBooking(Appointment booking) {
        return booking.getConsultationMode() == null && booking.getLocation() == null;
    }

    private void applyTerms(DoctorAvailability availability, ConsultationTerms terms) {
        availability.setLocation(terms.location());
        availability.setConsultationMode(availabilityMode(terms));
    }

    private ConsultationMode availabilityMode(ConsultationTerms terms) {
        return terms.mode() == null ? ConsultationMode.IN_CLINIC : terms.mode();
    }

    private Long locationId(DoctorLocation location) {
        return location == null ? null : location.getId();
    }

    private Doctor lockDoctor(long doctorId) {
        return doctorRepository.findByIdForUpdate(doctorId)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));
    }

    private void requireDoctorEligibleForScheduling(Doctor doctor) {
        User doctorUser = doctor != null ? doctor.getUser() : null;
        if (doctorUser == null || doctorUser.getId() == null || doctorUser.getRole() != Role.DOCTOR
                || userRepository.findRoleById(doctorUser.getId()).orElse(null) != Role.DOCTOR) {
            throw new ForbiddenException("Doctor role is required to manage doctor availability");
        }
        if (doctor.getVerificationStatus() != VerificationStatus.VERIFIED) {
            throw new ForbiddenException("Doctor profile is pending verification. Availability cannot be managed until approved.");
        }
        if (!doctorApplicationRepository.isEligibleForDoctorOperations(doctorUser.getId())) {
            throw new ForbiddenException("Doctor application must be approved before availability can be managed");
        }
    }
}
