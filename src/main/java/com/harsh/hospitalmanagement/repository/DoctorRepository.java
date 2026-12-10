package com.harsh.hospitalmanagement.repository;

import com.harsh.hospitalmanagement.dto.DoctorDirectoryResponse;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface DoctorRepository extends JpaRepository<Doctor, Long> {

    String DIRECTORY_PROJECTION = """
            SELECT new com.harsh.hospitalmanagement.dto.DoctorDirectoryResponse(
                d.id, d.firstName, d.lastName, d.qualification, d.experience, s.id, s.name)
            FROM Doctor d JOIN d.user u JOIN d.specialization s
            WHERE d.verificationStatus = com.harsh.hospitalmanagement.enums.VerificationStatus.VERIFIED
              AND u.role = com.harsh.hospitalmanagement.enums.Role.DOCTOR
              AND
            """ + DoctorApplicationRepository.PUBLIC_DISCOVERY_APPROVAL;

    @Query(DIRECTORY_PROJECTION + " ORDER BY d.id")
    List<DoctorDirectoryResponse> findDirectoryDoctors(Pageable pageable);

    @Query(DIRECTORY_PROJECTION + " AND d.id = :id")
    Optional<DoctorDirectoryResponse> findDirectoryDoctorById(@Param("id") Long id);

    String ADMIN_DIRECTORY_QUERY = """
            SELECT d FROM Doctor d JOIN FETCH d.user JOIN FETCH d.specialization
            WHERE EXISTS (SELECT actor.id FROM User actor WHERE actor.id = :actorId
                          AND actor.role = com.harsh.hospitalmanagement.enums.Role.ADMIN)
            """;

    @Query(ADMIN_DIRECTORY_QUERY)
    List<Doctor> findAdminDoctors(@Param("actorId") long actorId);

    @Query(ADMIN_DIRECTORY_QUERY + " AND d.id = :id")
    Optional<Doctor> findAdminDoctorById(@Param("id") Long id, @Param("actorId") long actorId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT d FROM Doctor d WHERE d.id = :id")
    Optional<Doctor> findByIdForUpdate(@Param("id") Long id);

    @Query("SELECT d.id FROM Doctor d WHERE d.user.id = :userId")
    Optional<Long> findIdByUserId(@Param("userId") Long userId);

    @Query("SELECT d.user.id FROM Doctor d WHERE d.id = :id")
    Optional<Long> findUserIdById(@Param("id") Long id);

    @Query(
            value = """
                    SELECT d FROM Doctor d
                    LEFT JOIN FETCH d.specialization
                    LEFT JOIN FETCH d.user
                    WHERE d.verificationStatus IN :statuses
                    ORDER BY CASE d.verificationStatus
                        WHEN com.harsh.hospitalmanagement.enums.VerificationStatus.SUBMITTED THEN 0
                        WHEN com.harsh.hospitalmanagement.enums.VerificationStatus.UNDER_REVIEW THEN 1
                        WHEN com.harsh.hospitalmanagement.enums.VerificationStatus.UNVERIFIED THEN 2
                        WHEN com.harsh.hospitalmanagement.enums.VerificationStatus.REJECTED THEN 3
                        WHEN com.harsh.hospitalmanagement.enums.VerificationStatus.VERIFIED THEN 4
                        ELSE 5
                    END ASC,
                    COALESCE((SELECT MAX(h.id) FROM DoctorVerificationHistory h WHERE h.doctor.id = d.id), 0L) DESC,
                    d.id DESC
                    """,
            countQuery = "SELECT COUNT(d) FROM Doctor d WHERE d.verificationStatus IN :statuses"
    )
    Page<Doctor> findVerificationQueue(@Param("statuses") Collection<VerificationStatus> statuses, Pageable pageable);

    Optional<Doctor> findByUser_Email(String email);

    Optional<Doctor> findByUser_Id(Long userId);

    boolean existsByUser_Id(Long userId);
}
