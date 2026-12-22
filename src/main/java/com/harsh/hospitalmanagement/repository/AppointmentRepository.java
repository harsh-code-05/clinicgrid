package com.harsh.hospitalmanagement.repository;

import com.harsh.hospitalmanagement.entity.Appointment;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

public interface AppointmentRepository extends JpaRepository<Appointment, Long> {

    @Query("SELECT a.doctor.id FROM Appointment a WHERE a.id = :id")
    Optional<Long> findDoctorIdById(@Param("id") Long id);

    @Query("""
            SELECT COUNT(a) > 0 FROM Appointment a JOIN a.slot s
            WHERE a.doctor.id = :doctorId AND s.date = :date
            AND a.status = com.harsh.hospitalmanagement.enums.AppointmentStatus.CONFIRMED
            AND s.startTime < :endTime AND s.endTime > :startTime
            """)
    boolean existsOverlappingConfirmedAppointment(
            @Param("doctorId") Long doctorId,
            @Param("date") LocalDate date,
            @Param("startTime") LocalTime startTime,
            @Param("endTime") LocalTime endTime);

    @Query("""
            SELECT COUNT(a) > 0 FROM Appointment a JOIN a.slot s
            WHERE a.doctor.id = :doctorId AND s.date = :date
            AND a.status = com.harsh.hospitalmanagement.enums.AppointmentStatus.CONFIRMED
            AND a.id <> :excludedAppointmentId
            AND s.startTime < :endTime AND s.endTime > :startTime
            """)
    boolean existsOverlappingConfirmedAppointmentExcludingId(
            @Param("doctorId") Long doctorId,
            @Param("date") LocalDate date,
            @Param("startTime") LocalTime startTime,
            @Param("endTime") LocalTime endTime,
            @Param("excludedAppointmentId") Long excludedAppointmentId);

    @Query("""
            SELECT COUNT(a) > 0 FROM Appointment a
            WHERE a.slot.id = :slotId
            AND a.id <> :excludedAppointmentId
            AND a.status = com.harsh.hospitalmanagement.enums.AppointmentStatus.CONFIRMED
            """)
    boolean existsOtherConfirmedAppointmentForSlot(
            @Param("slotId") Long slotId,
            @Param("excludedAppointmentId") Long excludedAppointmentId);

    @Query("""
            SELECT COUNT(a) > 0 FROM Appointment a
            WHERE a.slot.id = :slotId
            AND a.status = com.harsh.hospitalmanagement.enums.AppointmentStatus.CONFIRMED
            """)
    boolean existsConfirmedAppointmentForSlot(@Param("slotId") Long slotId);

    @Query("""
            SELECT a.doctor.id, s.date, s.startTime, s.endTime FROM Appointment a JOIN a.slot s
            WHERE a.doctor.id IN :doctorIds AND s.date IN :dates
            AND a.status = com.harsh.hospitalmanagement.enums.AppointmentStatus.CONFIRMED
            """)
    List<Object[]> findConfirmedIntervalsByDoctorIdsAndDates(
            @Param("doctorIds") java.util.Collection<Long> doctorIds,
            @Param("dates") java.util.Collection<LocalDate> dates);

    @Query("""
            SELECT a FROM Appointment a JOIN FETCH a.slot s
            WHERE a.doctor.id = :doctorId AND s.date = :date
            AND a.status = com.harsh.hospitalmanagement.enums.AppointmentStatus.CONFIRMED
            AND s.startTime < :endTime AND s.endTime > :startTime
            """)
    List<Appointment> findOverlappingConfirmedAppointments(
            @Param("doctorId") Long doctorId, @Param("date") LocalDate date,
            @Param("startTime") LocalTime startTime, @Param("endTime") LocalTime endTime);

    @Query("""
            SELECT a FROM Appointment a JOIN FETCH a.slot s
            WHERE s.availability.id = :availabilityId
            AND a.status = com.harsh.hospitalmanagement.enums.AppointmentStatus.CONFIRMED
            """)
    List<Appointment> findConfirmedByAvailabilityId(@Param("availabilityId") Long availabilityId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM Appointment a WHERE a.id = :id")
    Optional<Appointment> findByIdForUpdate(@Param("id") Long id);

    @EntityGraph(attributePaths = {"patient.user", "doctor.user", "doctor.specialization", "slot"})
    List<Appointment> findByPatient_User_IdOrderByCreatedAtDesc(Long userId);

    @EntityGraph(attributePaths = {"patient.user", "doctor.user", "doctor.specialization", "slot"})
    List<Appointment> findByDoctor_User_IdOrderByCreatedAtDesc(Long userId);

    @EntityGraph(attributePaths = {"patient.user", "doctor.user", "doctor.specialization", "slot"})
    List<Appointment> findAllByOrderByCreatedAtDesc();
}
