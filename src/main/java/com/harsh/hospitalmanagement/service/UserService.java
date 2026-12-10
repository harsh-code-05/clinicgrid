package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.AdminUserRequest;
import com.harsh.hospitalmanagement.dto.UserRequest;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;
import com.harsh.hospitalmanagement.repository.PatientRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Optional;
import java.util.function.BooleanSupplier;

@Service
public class UserService {

    private final UserRepository userRepository;
    private final PatientRepository patientRepository;
    private final PasswordEncoder passwordEncoder;
    @PersistenceContext
    private EntityManager entityManager;
    @Autowired(required = false)
    private DatabaseIdentityWrites identityWrites;
    @Autowired(required = false)
    private HttpSessionRevocationRegistry sessionRevocationRegistry;

    public UserService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder) {
        this(userRepository, null, passwordEncoder);
    }

    @Autowired
    public UserService(
            UserRepository userRepository,
            @Autowired(required = false) PatientRepository patientRepository,
            PasswordEncoder passwordEncoder) {

        this.userRepository = userRepository;
        this.patientRepository = patientRepository;
        this.passwordEncoder = passwordEncoder;
    }

    public User getUserByEmail(String email) {
        if (email == null || email.isBlank()) {
            throw new ResourceNotFoundException("User not found");
        }
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        return userRepository.findByEmailIgnoreCase(normalized)
                .orElseThrow(() ->
                        new ResourceNotFoundException("User not found"));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public User createUser(UserRequest request) {

        if (request.getRole() != Role.PATIENT) {
            throw new ForbiddenException(
                    "Public registration is allowed only for PATIENT role");
        }

        String trimmed = TextInputSanitizer.requireBoundedText(request.getEmail(), 255, "Email");
        TextInputSanitizer.requireValidBcryptPassword(request.getPassword());
        String normalizedEmail = trimmed.toLowerCase(Locale.ROOT);

        if (userRepository.existsByEmail(trimmed) || userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new BadRequestException("Email already exists");
        }

        User user = new User();
        user.setEmail(normalizedEmail);
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setRole(Role.PATIENT);

        return identityWrites != null ? identityWrites.registerPatient(user) : userRepository.save(user);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public User createStaffUser(AdminUserRequest request, LocalAccount actor) {

        if (request.getRole() != Role.DOCTOR) {
            throw new BadRequestException("Staff registration requires DOCTOR. Use one-shot provisioning for ADMIN.");
        }

        BooleanSupplier activeSessionGuard = ActorRoleGuard.resolveRequestSessionGuard(actor, sessionRevocationRegistry);
        ActorRoleGuard.requireActiveSession(activeSessionGuard);
        Optional<User> administrator = identityWrites != null
                ? identityWrites.lockUser(actor.id(), false)
                : userRepository.findByIdForShare(actor.id());
        if (administrator.map(User::getRole).orElse(null) != Role.ADMIN) {
            throw new ForbiddenException("Administrator access is required");
        }
        ActorRoleGuard.requireActiveSession(activeSessionGuard);

        String trimmed = TextInputSanitizer.requireBoundedText(request.getEmail(), 255, "Email");
        TextInputSanitizer.requireValidBcryptPassword(request.getPassword());
        String normalizedEmail = trimmed.toLowerCase(Locale.ROOT);

        if (userRepository.existsByEmail(trimmed) || userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new BadRequestException("Email already exists");
        }

        User user = new User();
        user.setEmail(normalizedEmail);
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setRole(Role.DOCTOR);

        return identityWrites != null
                ? identityWrites.registerDoctor(user, actor.id(), () -> ActorRoleGuard.requireActiveSession(activeSessionGuard))
                : userRepository.save(user);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public User findOrCreateGoogleUser(
            String email,
            String googleId) {

        if (email == null || email.isBlank()) {
            throw new BadRequestException("Email is required");
        }
        if (googleId == null || googleId.isBlank()) {
            throw new BadRequestException("Google ID is required");
        }

        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        String cleanGoogleId = googleId.trim();

        // 1. Check if user already exists with this googleId
        Optional<User> byGoogleId = userRepository.findByGoogleId(cleanGoogleId);
        if (byGoogleId.isPresent()) {
            return byGoogleId.get();
        }

        // 2. Refuse silent auto-linking when an existing account shares this email without this Google ID.
        // Local registration does not verify email ownership, so unattended linking enables pre-hijacking.
        Optional<User> byEmail = userRepository.findByEmailIgnoreCase(normalizedEmail);
        if (byEmail.isPresent()) {
            User existingUser = byEmail.get();
            if (existingUser.getGoogleId() != null && !existingUser.getGoogleId().equals(cleanGoogleId)) {
                throw new BadRequestException("This account is already linked to a different Google account");
            }
            throw new BadRequestException("An account with this email already exists. Sign in with your password to link Google access.");
        }

        // 3. New Google user -> default strictly to PATIENT (never DOCTOR or ADMIN)
        User newUser = new User();
        newUser.setEmail(normalizedEmail);
        newUser.setPassword(null);
        newUser.setRole(Role.PATIENT);
        newUser.setGoogleId(cleanGoogleId);
        User savedUser = identityWrites != null ? identityWrites.registerPatient(newUser) : userRepository.save(newUser);

        // Safely provision a default Patient profile if patientRepository is available
        if (patientRepository != null && patientRepository.findByUser_Id(savedUser.getId()).isEmpty()) {
            Patient patient = new Patient();
            patient.setUser(savedUser);
            patient.setFirstName("Google");
            patient.setLastName("User");
            patientRepository.save(patient);
        }

        return savedUser;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public User linkGoogleAccountAfterPasswordVerification(Long userId, String email, String googleId) {
        return linkGoogleAccountAfterPasswordVerification(userId, email, googleId, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public User linkGoogleAccountAfterPasswordVerification(
            Long userId, String email, String googleId, BooleanSupplier activeSessionGuard) {
        if (userId == null) {
            throw new BadRequestException("Authenticated user ID is required");
        }
        if (email == null || email.isBlank()) {
            throw new BadRequestException("Email is required");
        }
        if (googleId == null || googleId.isBlank()) {
            throw new BadRequestException("Google ID is required");
        }
        ActorRoleGuard.requireActiveSession(activeSessionGuard);

        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        String cleanGoogleId = googleId.trim();

        User target = lockAndRefreshUser(userId)
                .orElseThrow(() -> new BadRequestException("Authenticated user not found"));
        ActorRoleGuard.requireActiveSession(activeSessionGuard);
        if (target.getEmail() == null || !target.getEmail().trim().toLowerCase(Locale.ROOT).equals(normalizedEmail)) {
            throw new BadRequestException("Google email does not match the signed-in account");
        }

        Optional<User> byGoogleId = userRepository.findByGoogleId(cleanGoogleId);
        if (byGoogleId.isPresent() && !byGoogleId.get().getId().equals(target.getId())) {
            throw new BadRequestException("This Google account is already linked to another user");
        }
        if (target.getGoogleId() != null && !target.getGoogleId().equals(cleanGoogleId)) {
            throw new BadRequestException("This account is already linked to a different Google account");
        }

        if (identityWrites != null) {
            return identityWrites.linkGoogle(target, normalizedEmail, cleanGoogleId,
                    () -> ActorRoleGuard.requireActiveSession(activeSessionGuard));
        }
        target.setGoogleId(cleanGoogleId);
        return userRepository.save(target);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokePasswordForGoogleLinkedUser(Long userId) {
        revokePasswordForGoogleLinkedUser(userId, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokePasswordForGoogleLinkedUser(Long userId, BooleanSupplier activeSessionGuard) {
        if (userId == null) {
            throw new BadRequestException("Authenticated user ID is required");
        }
        ActorRoleGuard.requireActiveSession(activeSessionGuard);
        User target = lockAndRefreshUser(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        ActorRoleGuard.requireActiveSession(activeSessionGuard);
        if (target.getGoogleId() == null || target.getGoogleId().isBlank()) {
            throw new ForbiddenException("Password sign-in cannot be disabled without a linked Google account");
        }
        if (identityWrites != null) {
            identityWrites.revokePassword(target, () -> ActorRoleGuard.requireActiveSession(activeSessionGuard));
        } else {
            target.setPassword(null);
            userRepository.save(target);
        }
    }

    private Optional<User> lockAndRefreshUser(Long userId) {
        if (identityWrites != null) {
            return identityWrites.lockUser(userId, true);
        }
        Optional<User> locked = userRepository.findByIdForUpdate(userId);
        if (locked.isPresent() && entityManager != null && entityManager.contains(locked.get())) {
            entityManager.refresh(locked.get());
        }
        return locked;
    }
}
