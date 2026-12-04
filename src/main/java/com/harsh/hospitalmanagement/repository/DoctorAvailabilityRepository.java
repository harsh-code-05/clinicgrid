package com.harsh.hospitalmanagement.repository;

import com.harsh.hospitalmanagement.entity.DoctorAvailability;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

public interface DoctorAvailabilityRepository
        extends JpaRepository<DoctorAvailability, Long> {

    List<DoctorAvailability> findByDoctor_IdAndDateBetweenOrderByDateAscStartTimeAscIdAsc(
            Long doctorId, LocalDate fromDate, LocalDate toDate);

    @Query("""
            SELECT DISTINCT a FROM DoctorAvailability a
            JOIN FETCH a.doctor d
            LEFT JOIN FETCH a.location loc
            WHERE a.id IN :ids
            """)
    List<DoctorAvailability> findAllWithTermsByIdIn(@Param("ids") List<Long> ids);

    @Query("SELECT a.doctor.id FROM DoctorAvailability a WHERE a.id = :id")
    Optional<Long> findDoctorIdById(@Param("id") Long id);

    Optional<DoctorAvailability> findByIdAndDoctor_User_Id(Long id, Long ownerUserId);

    @Query("""
            SELECT COUNT(a) > 0
            FROM DoctorAvailability a
            WHERE a.doctor.id = :doctorId
            AND a.date = :date
            AND a.startTime < :endTime
            AND a.endTime > :startTime
            """)
    boolean existsOverlappingAvailability(
            @Param("doctorId") Long doctorId,
            @Param("date") LocalDate date,
            @Param("startTime") LocalTime startTime,
            @Param("endTime") LocalTime endTime
    );

    @Query("""
            SELECT COUNT(a) > 0
            FROM DoctorAvailability a
            WHERE a.doctor.id = :doctorId
            AND a.date = :date
            AND a.startTime < :endTime
            AND a.endTime > :startTime
            AND a.id <> :id
            """)
    boolean existsOverlappingAvailabilityExcludingId(
            @Param("doctorId") Long doctorId,
            @Param("date") LocalDate date,
            @Param("startTime") LocalTime startTime,
            @Param("endTime") LocalTime endTime,
            @Param("id") Long id
    );
}
