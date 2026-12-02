package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.UserRequest;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock
    private UserRepository userRepository;

    private PasswordEncoder passwordEncoder;
    private UserService userService;

    @BeforeEach
    void setUp() {
        passwordEncoder = new BCryptPasswordEncoder();
        userService = new UserService(userRepository, passwordEncoder);
    }

    @Test
    void createUser_shouldEncodePasswordAndSaveUser_whenEmailDoesNotExist() {
        // Arrange
        UserRequest request = new UserRequest();
        request.setEmail("test@example.com");
        request.setPassword("plainTextPassword123");
        request.setRole(Role.PATIENT);

        when(userRepository.existsByEmail("test@example.com")).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));

        // Act
        User createdUser = userService.createUser(request);

        // Assert
        verify(userRepository).existsByEmail("test@example.com");

        ArgumentCaptor<User> userCaptor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(userCaptor.capture());

        User savedUser = userCaptor.getValue();
        assertThat(savedUser.getEmail()).isEqualTo("test@example.com");
        assertThat(savedUser.getRole()).isEqualTo(Role.PATIENT);
        // Verify password is NOT the plaintext password
        assertThat(savedUser.getPassword()).isNotEqualTo("plainTextPassword123");
        // Verify password matches BCrypt format ($2a$...)
        assertThat(savedUser.getPassword()).startsWith("$2a$");
        // Verify password can be verified with BCryptPasswordEncoder
        assertThat(passwordEncoder.matches("plainTextPassword123", savedUser.getPassword())).isTrue();
    }

    @Test
    void createUser_shouldThrowBadRequestException_whenEmailAlreadyExists() {
        // Arrange
        UserRequest request = new UserRequest();
        request.setEmail("duplicate@example.com");
        request.setPassword("password123");
        request.setRole(Role.PATIENT);

        when(userRepository.existsByEmail("duplicate@example.com")).thenReturn(true);

        // Act & Assert
        assertThatThrownBy(() -> userService.createUser(request))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Email already exists");

        verify(userRepository).existsByEmail("duplicate@example.com");
        verify(userRepository, never()).save(any(User.class));
    }
    @Test
    void createUser_shouldThrowForbiddenException_whenRoleIsNotPatient() {

        UserRequest request = new UserRequest();
        request.setEmail("admin@example.com");
        request.setPassword("password123");
        request.setRole(Role.ADMIN);

        assertThatThrownBy(() -> userService.createUser(request))
                .isInstanceOf(ForbiddenException.class)
                .hasMessage("Public registration is allowed only for PATIENT role");

        verify(userRepository, never()).existsByEmail(anyString());
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    void findOrCreateGoogleUser_shouldCreateNewPatientUser_whenUserDoesNotExist() {
        String email = "newgoogle@example.com";
        String googleId = "google-sub-123";

        when(userRepository.findByGoogleId(googleId)).thenReturn(java.util.Optional.empty());
        when(userRepository.findByEmailIgnoreCase(email)).thenReturn(java.util.Optional.empty());
        when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));

        User user = userService.findOrCreateGoogleUser(email, googleId);

        assertThat(user).isNotNull();
        assertThat(user.getEmail()).isEqualTo(email);
        assertThat(user.getGoogleId()).isEqualTo(googleId);
        assertThat(user.getRole()).isEqualTo(Role.PATIENT);
        assertThat(user.getPassword()).isNull();

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(captor.capture());
        User saved = captor.getValue();
        assertThat(saved.getEmail()).isEqualTo(email);
        assertThat(saved.getRole()).isEqualTo(Role.PATIENT);
        assertThat(saved.getGoogleId()).isEqualTo(googleId);
    }

    @Test
    void findOrCreateGoogleUser_shouldReturnExistingUserWithoutChangingRole_whenGoogleIdMatches() {
        String email = "doctor@example.com";
        String googleId = "google-sub-doctor";

        User existing = new User();
        existing.setId(5L);
        existing.setEmail(email);
        existing.setRole(Role.DOCTOR);
        existing.setGoogleId(googleId);

        when(userRepository.findByGoogleId(googleId)).thenReturn(java.util.Optional.of(existing));

        User user = userService.findOrCreateGoogleUser("changed@example.com", googleId);

        assertThat(user).isSameAs(existing);
        assertThat(user.getEmail()).isEqualTo(email);
        assertThat(user.getRole()).isEqualTo(Role.DOCTOR);
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    void findOrCreateGoogleUser_shouldRefuseUnattendedAutoLink_whenPasswordAccountExistsWithoutGoogleId() {
        String email = "existing@example.com";
        User existing = new User();
        existing.setId(10L);
        existing.setEmail(email);
        existing.setRole(Role.DOCTOR);
        existing.setPassword("existing-hash");

        when(userRepository.findByGoogleId("new-subject")).thenReturn(java.util.Optional.empty());
        when(userRepository.findByEmailIgnoreCase(email)).thenReturn(java.util.Optional.of(existing));

        assertThatThrownBy(() -> userService.findOrCreateGoogleUser(email, "new-subject"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("An account with this email already exists. Sign in with your password to link Google access.");
        assertThat(existing.getGoogleId()).isNull();
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    void linkGoogleAccountAfterPasswordVerification_shouldLinkVerifiedAccountAndRejectConflicts() {
        String email = "existing@example.com";
        User existing = new User();
        existing.setId(10L);
        existing.setEmail(email);
        existing.setRole(Role.PATIENT);
        existing.setPassword("existing-hash");

        when(userRepository.findByIdForUpdate(10L)).thenReturn(java.util.Optional.of(existing));
        when(userRepository.findByGoogleId("verified-google-sub")).thenReturn(java.util.Optional.empty());
        when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));

        User linked = userService.linkGoogleAccountAfterPasswordVerification(10L, email.toUpperCase(), "verified-google-sub");
        assertThat(linked.getId()).isEqualTo(10L);
        assertThat(linked.getGoogleId()).isEqualTo("verified-google-sub");
        assertThat(linked.getPassword()).isEqualTo("existing-hash");

        assertThatThrownBy(() -> userService.linkGoogleAccountAfterPasswordVerification(10L, email, "different-sub"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("This account is already linked to a different Google account");
    }

    @Test
    void revokePasswordForGoogleLinkedUser_shouldClearPasswordOnlyWhenGoogleIdIsLinked() {
        User googleLinked = new User();
        googleLinked.setId(12L);
        googleLinked.setEmail("linked@example.com");
        googleLinked.setPassword("hash");
        googleLinked.setGoogleId("google-sub-12");

        when(userRepository.findByIdForUpdate(12L)).thenReturn(java.util.Optional.of(googleLinked));
        when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));

        userService.revokePasswordForGoogleLinkedUser(12L);
        assertThat(googleLinked.getPassword()).isNull();
        verify(userRepository).save(googleLinked);

        User passwordOnly = new User();
        passwordOnly.setId(13L);
        passwordOnly.setEmail("pwonly@example.com");
        passwordOnly.setPassword("hash");
        when(userRepository.findByIdForUpdate(13L)).thenReturn(java.util.Optional.of(passwordOnly));

        assertThatThrownBy(() -> userService.revokePasswordForGoogleLinkedUser(13L))
                .isInstanceOf(com.harsh.hospitalmanagement.exception.ForbiddenException.class)
                .hasMessage("Password sign-in cannot be disabled without a linked Google account");
    }

    @Test
    void linkAndRevokeAbortAfterLockWaitIfAuthorizingSessionWasRevoked() {
        User target = new User();
        target.setId(14L);
        target.setEmail("lockwait@example.com");
        target.setPassword("existing-hash");
        target.setRole(Role.PATIENT);

        java.util.concurrent.atomic.AtomicBoolean linkSessionActive = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(userRepository.findByIdForUpdate(14L)).thenAnswer(invocation -> {
            linkSessionActive.set(false);
            return java.util.Optional.of(target);
        });

        assertThatThrownBy(() -> userService.linkGoogleAccountAfterPasswordVerification(
                14L, "lockwait@example.com", "google-sub-14", linkSessionActive::get))
                .isInstanceOf(com.harsh.hospitalmanagement.exception.ConflictException.class);
        assertThat(target.getGoogleId()).isNull();
        verify(userRepository, never()).save(target);

        target.setGoogleId("google-sub-14");
        java.util.concurrent.atomic.AtomicBoolean revokeSessionActive = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(userRepository.findByIdForUpdate(14L)).thenAnswer(invocation -> {
            revokeSessionActive.set(false);
            return java.util.Optional.of(target);
        });

        assertThatThrownBy(() -> userService.revokePasswordForGoogleLinkedUser(14L, revokeSessionActive::get))
                .isInstanceOf(com.harsh.hospitalmanagement.exception.ConflictException.class);
        assertThat(target.getPassword()).isEqualTo("existing-hash");
        verify(userRepository, never()).save(target);
    }

    @Test
    void createUser_shouldRejectOver72BytePasswordOrNulCharacters() {
        com.harsh.hospitalmanagement.dto.UserRequest request = new com.harsh.hospitalmanagement.dto.UserRequest();
        request.setEmail("pw@example.com");
        request.setRole(Role.PATIENT);
        request.setPassword("€".repeat(25)); // 75 UTF-8 bytes > BCrypt 72-byte limit

        assertThatThrownBy(() -> userService.createUser(request))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Password must not exceed 72 UTF-8 bytes");

        request.setPassword("validPass\0word");
        assertThatThrownBy(() -> userService.createUser(request))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Password cannot contain NUL characters");
    }

    @Test
    void findOrCreateGoogleUser_shouldReject_whenAlreadyLinkedToDifferentGoogleAccount() {
        String email = "existing@example.com";
        User existing = new User();
        existing.setId(10L);
        existing.setEmail(email);
        existing.setRole(Role.PATIENT);
        existing.setGoogleId("other-google-id");

        when(userRepository.findByGoogleId("new-subject")).thenReturn(java.util.Optional.empty());
        when(userRepository.findByEmailIgnoreCase(email)).thenReturn(java.util.Optional.of(existing));

        assertThatThrownBy(() -> userService.findOrCreateGoogleUser(email, "new-subject"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("This account is already linked to a different Google account");
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    void findOrCreateGoogleUser_shouldThrowBadRequestException_whenEmailOrGoogleIdIsBlank() {
        assertThatThrownBy(() -> userService.findOrCreateGoogleUser("", "google-id"))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Email is required");

        assertThatThrownBy(() -> userService.findOrCreateGoogleUser("test@example.com", "   "))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Google ID is required");
    }
}
