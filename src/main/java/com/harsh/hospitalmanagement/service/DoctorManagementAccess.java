package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.util.function.BooleanSupplier;

@Component
class DoctorManagementAccess {

    private final DoctorRepository doctors;
    private final UserRepository users;
    private final HttpSessionRevocationRegistry revocationRegistry;
    @Autowired(required = false)
    private DatabaseIdentityWrites identityWrites;

    DoctorManagementAccess(DoctorRepository doctors, UserRepository users) {
        this(doctors, users, null);
    }

    @Autowired
    DoctorManagementAccess(
            DoctorRepository doctors,
            UserRepository users,
            @Autowired(required = false) HttpSessionRevocationRegistry revocationRegistry) {
        this.doctors = doctors;
        this.users = users;
        this.revocationRegistry = revocationRegistry;
    }

    Access requireManager(Long doctorId, Authentication authentication) {
        return requireManager(doctorId, authentication, true);
    }

    Access requireManagerForRead(Long doctorId, Authentication authentication) {
        return requireManager(doctorId, authentication, false);
    }

    User requireAdmin(Authentication authentication) {
        User actor = users.findById(LocalAccount.require(authentication).id())
                .orElseThrow(() -> new ForbiddenException("Admin access is required"));
        if (actor.getRole() != Role.ADMIN || authentication.getAuthorities().stream()
                .noneMatch(authority -> authority.getAuthority().equals("ROLE_ADMIN"))) {
            throw new ForbiddenException("Admin access is required");
        }
        return actor;
    }

    Access requireAdminForUpdate(Long doctorId, Authentication authentication) {
        LocalAccount actorAccount = LocalAccount.require(authentication);
        BooleanSupplier activeSessionCheck = ActorRoleGuard.resolveRequestSessionGuard(actorAccount, revocationRegistry);
        ActorRoleGuard.requireActiveSession(activeSessionCheck);
        requireAdminAuthorityAndRole(actorAccount.id(), authentication);

        Doctor doctor = doctors.findByIdForUpdate(doctorId)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));
        ActorRoleGuard.requireActiveSession(activeSessionCheck);
        User actor = requireAdminAuthorityAndRole(actorAccount.id(), authentication);
        return new Access(doctor, actor);
    }

    long requireAuthorizedDoctorUserId(Long doctorId, Authentication authentication) {
        long actorId = LocalAccount.require(authentication).id();
        Role role = requireDoctorOrAdminRole(actorId, authentication);
        Long doctorUserId = doctors.findUserIdById(doctorId)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));
        requireDoctorOwnership(role, actorId, doctorUserId);
        return doctorUserId;
    }

    long requireAdminAndDoctorUserId(long doctorId, Authentication authentication) {
        requireDecisionAdmin(LocalAccount.require(authentication), authentication);
        return doctors.findUserIdById(doctorId)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));
    }

    void requireLockedApprovalRoles(long doctorUserId, Authentication authentication) {
        LocalAccount actorAccount = LocalAccount.require(authentication);
        long firstUserId = Math.min(actorAccount.id(), doctorUserId);
        long secondUserId = Math.max(actorAccount.id(), doctorUserId);

        // The application and doctor are already locked. Acquire user locks by ID.
        // Shared row locks block role writes while allowing foreign-key key-share locks.
        if (!lockUserForShare(firstUserId)
                || (firstUserId != secondUserId && !lockUserForShare(secondUserId))) {
            throw new ForbiddenException("Administrator and doctor accounts are required for verification approval");
        }

        // Scalar queries read the live roles even when a User entity is already managed.
        requireDecisionAdmin(actorAccount, authentication);
        if (users.findRoleById(doctorUserId).orElse(null) != Role.DOCTOR) {
            throw new ForbiddenException("Doctor role is required before verification approval");
        }
    }

    private boolean lockUserForShare(long id) {
        return (identityWrites != null ? identityWrites.lockUser(id, false) : users.findByIdForShare(id)).isPresent();
    }

    private void requireDecisionAdmin(LocalAccount actorAccount, Authentication authentication) {
        BooleanSupplier activeSessionCheck = ActorRoleGuard.resolveRequestSessionGuard(actorAccount, revocationRegistry);
        ActorRoleGuard.requireActiveSession(activeSessionCheck);
        if (requireDoctorOrAdminRole(actorAccount.id(), authentication) != Role.ADMIN) {
            throw new ForbiddenException("This actor cannot make that verification decision");
        }
    }

    private Access requireManager(Long doctorId, Authentication authentication, boolean lockDoctor) {
        LocalAccount actorAccount = LocalAccount.require(authentication);
        long actorId = actorAccount.id();
        BooleanSupplier activeSessionCheck = ActorRoleGuard.resolveRequestSessionGuard(actorAccount, revocationRegistry);
        ActorRoleGuard.requireActiveSession(activeSessionCheck);
        requireDoctorOrAdminRole(actorId, authentication);

        Doctor doctor = (lockDoctor ? doctors.findByIdForUpdate(doctorId) : doctors.findById(doctorId))
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));
        ActorRoleGuard.requireActiveSession(activeSessionCheck);
        Role role = requireDoctorOrAdminRole(actorId, authentication);
        User actor = users.findById(actorId)
                .orElseThrow(() -> new ForbiddenException("Doctor or admin access is required"));
        requireDoctorOwnership(role, actor.getId(), doctor.getUser().getId());
        return new Access(doctor, actor);
    }

    private User requireAdminAuthorityAndRole(long actorId, Authentication authentication) {
        Role role = users.findRoleById(actorId)
                .orElseThrow(() -> new ForbiddenException("Doctor or admin access is required"));
        if ((role != Role.DOCTOR && role != Role.ADMIN) || authentication.getAuthorities().stream()
                .noneMatch(authority -> authority.getAuthority().equals("ROLE_" + role.name()))) {
            throw new ForbiddenException("Doctor or admin access is required");
        }
        if (role != Role.ADMIN) {
            throw new ForbiddenException("Only administrators may access raw verification evidence");
        }
        return users.findById(actorId)
                .orElseThrow(() -> new ForbiddenException("Doctor or admin access is required"));
    }

    private Role requireDoctorOrAdminRole(long actorId, Authentication authentication) {
        Role role = users.findRoleById(actorId)
                .orElseThrow(() -> new ForbiddenException("Doctor or admin access is required"));
        if ((role != Role.DOCTOR && role != Role.ADMIN) || authentication.getAuthorities().stream()
                .noneMatch(authority -> authority.getAuthority().equals("ROLE_" + role.name()))) {
            throw new ForbiddenException("Doctor or admin access is required");
        }
        return role;
    }

    private static void requireDoctorOwnership(Role role, long actorId, Long doctorUserId) {
        if (role == Role.DOCTOR && !Long.valueOf(actorId).equals(doctorUserId)) {
            throw new ForbiddenException("You are not allowed to manage this doctor");
        }
    }

    record Access(Doctor doctor, User actor) {
    }
}
