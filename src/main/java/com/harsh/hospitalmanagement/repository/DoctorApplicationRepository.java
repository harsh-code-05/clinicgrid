package com.harsh.hospitalmanagement.repository;

import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface DoctorApplicationRepository extends JpaRepository<DoctorApplication, Long> {

    String PUBLIC_DISCOVERY_APPROVAL = """
            NOT EXISTS (SELECT approval.id FROM DoctorApplication approval
                        WHERE approval.user = u
                          AND approval.status <> com.harsh.hospitalmanagement.enums.ApplicationStatus.APPROVED)
            """;

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM DoctorApplication a WHERE a.id = :id")
    Optional<DoctorApplication> findByIdForUpdate(@Param("id") Long id);

    @Query("SELECT a.id FROM DoctorApplication a WHERE a.user.id = :userId")
    Optional<Long> findIdByUserId(@Param("userId") Long userId);

    List<DoctorApplication> findByStatus(ApplicationStatus status);

    Optional<DoctorApplication> findByUser_Id(Long userId);

    boolean existsByUser_IdAndStatus(Long userId, ApplicationStatus status);

    /**
     * Positive approval check that stays aligned with {@link #PUBLIC_DISCOVERY_APPROVAL}.
     * Legacy/admin-created doctor profiles have no application row (approved = true when count is 0),
     * while any {@code PENDING} or {@code REJECTED} application causes this check to return {@code false}.
     * Returning a positive boolean ensures unstubbed Mockito mocks default to {@code false} (fail-closed).
     */
    @Query("""
            SELECT (COUNT(pendingOrRejected) = 0)
            FROM DoctorApplication pendingOrRejected
            WHERE pendingOrRejected.user.id = :userId
              AND pendingOrRejected.status <> com.harsh.hospitalmanagement.enums.ApplicationStatus.APPROVED
            """)
    boolean isEligibleForDoctorOperations(@Param("userId") Long userId);

    /**
     * Positive draft-onboarding check allowing unapproved/legacy doctors whose application has not
     * been rejected to configure draft clinic metadata before verification completes.
     * Unstubbed Mockito mocks return {@code false} (fail-closed).
     */
    @Query("""
            SELECT (COUNT(rejected) = 0)
            FROM DoctorApplication rejected
            WHERE rejected.user.id = :userId
              AND rejected.status = com.harsh.hospitalmanagement.enums.ApplicationStatus.REJECTED
            """)
    boolean isNotRejectedApplication(@Param("userId") Long userId);
}
