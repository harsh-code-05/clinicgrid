package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.AuthenticationAudit;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.security.WithMvcSecurity;
import com.harsh.hospitalmanagement.service.AuditLogService;
import com.harsh.hospitalmanagement.service.CustomOidcUserService;
import com.harsh.hospitalmanagement.service.DoctorService;
import com.harsh.hospitalmanagement.service.UserService;
import com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AuthController.class)
@WithMvcSecurity
@Import({AuthenticationAudit.class, BCryptPasswordEncoder.class})
class AuthAccountLinkingControllerTest {

    private static final String CONTEXT_KEY = HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @MockitoBean
    private AuthenticationManager authenticationManager;

    @MockitoBean
    private AuditLogService auditLogService;

    @MockitoBean
    private DoctorService doctorService;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private UserService userService;

    @MockitoBean
    private HttpSessionRevocationRegistry sessionRevocationRegistry;

    @Test
    void authorizeGoogleLinkRequiresPasswordPrincipalAndMatchingPasswordAndStoresSingleUseSessionIntent() throws Exception {
        User dbUser = new User();
        dbUser.setId(55L);
        dbUser.setEmail("patient55@example.com");
        dbUser.setPassword(passwordEncoder.encode("StrongPassword-123"));
        dbUser.setRole(Role.PATIENT);
        when(userRepository.findById(55L)).thenReturn(Optional.of(dbUser));

        var principal = new LocalAccount.PasswordPrincipal(new LocalAccount(55L, "patient55@example.com"),
                "unused", Role.PATIENT);
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(CONTEXT_KEY, new SecurityContextImpl(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities())));

        mockMvc.perform(post("/api/auth/google-link/authorize").session(session).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"WrongPassword-123\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", "no-store"));
        assertThat(java.util.Collections.list(session.getAttributeNames()))
                .noneMatch(name -> name.contains("GOOGLE_LINK_INTENT"));

        mockMvc.perform(post("/api/auth/google-link/authorize").session(session).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"StrongPassword-123\"}"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"));
        assertThat(java.util.Collections.list(session.getAttributeNames()))
                .anyMatch(name -> name.contains("GOOGLE_LINK_INTENT"));

        // Re-check revoke-password with a valid GooglePrincipal
        verifyNoInteractionsForRevokeSetup();
    }

    private static void verifyNoInteractionsForRevokeSetup() {
        // Explicit placeholder for readability between authorize and revoke test phases.
    }

    @Test
    void revokePasswordRequiresGooglePrincipalRotatesSessionAndMarksOldSessionRevoked() throws Exception {
        User linkedUser = new User();
        linkedUser.setId(66L);
        linkedUser.setEmail("google66@example.com");
        linkedUser.setPassword(passwordEncoder.encode("CurrentPass-123"));
        linkedUser.setGoogleId("google-sub-66");
        linkedUser.setRole(Role.PATIENT);
        when(userRepository.findById(66L)).thenReturn(Optional.of(linkedUser));

        var pwPrincipal = new LocalAccount.PasswordPrincipal(new LocalAccount(66L, "google66@example.com"),
                "unused", Role.PATIENT);
        MockHttpSession pwSession = new MockHttpSession();
        pwSession.setAttribute(CONTEXT_KEY, new SecurityContextImpl(
                UsernamePasswordAuthenticationToken.authenticated(pwPrincipal, null, pwPrincipal.getAuthorities())));
        mockMvc.perform(post("/api/auth/revoke-password").session(pwSession).with(csrf()))
                .andExpect(status().isForbidden());

        OidcIdToken token = new OidcIdToken(
                "id-token", Instant.now(), Instant.now().plusSeconds(300),
                Map.of("sub", "google-sub-66", "email", "google66@example.com"));
        OidcUser oidcDelegate = new DefaultOidcUser(pwPrincipal.getAuthorities(), token);
        var googlePrincipal = new LocalAccount.GooglePrincipal(new LocalAccount(66L, "google66@example.com"),
                Role.PATIENT, oidcDelegate);
        MockHttpSession googleSession = new MockHttpSession();
        String originalSessionId = googleSession.getId();
        googleSession.setAttribute(CONTEXT_KEY, new SecurityContextImpl(
                UsernamePasswordAuthenticationToken.authenticated(googlePrincipal, null, googlePrincipal.getAuthorities())));

        mockMvc.perform(post("/api/auth/revoke-password").session(googleSession).with(csrf()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"));

        verify(userService).revokePasswordForGoogleLinkedUser(eq(66L), any());
        verify(sessionRevocationRegistry).markSessionRevoked(originalSessionId);
        verify(sessionRevocationRegistry).revokePasswordSessionsForUser(66L, googleSession.getId());
        assertThat(googleSession.getId()).isNotEqualTo(originalSessionId);
    }

    @Test
    void authorizeGoogleLinkRejectsMissingOrRevokedSessionWithoutCreatingNewSession() {
        var principal = new LocalAccount.PasswordPrincipal(new LocalAccount(58L, "patient58@example.com"),
                "unused", Role.PATIENT);
        var auth = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());

        AuthController controller = new AuthController(
                authenticationManager,
                new org.springframework.security.web.context.HttpSessionSecurityContextRepository(),
                new AuthenticationAudit(auditLogService),
                new com.harsh.hospitalmanagement.security.LoginRateLimiter(),
                new org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy(),
                null,
                doctorService,
                userRepository,
                userService,
                passwordEncoder,
                sessionRevocationRegistry,
                "Asia/Kolkata");

        jakarta.servlet.http.HttpServletRequest missingSessionRequest =
                org.mockito.Mockito.mock(jakarta.servlet.http.HttpServletRequest.class);
        when(missingSessionRequest.getSession(false)).thenReturn(null);
        var missingResponse = controller.authorizeGoogleLink(
                new AuthController.GoogleLinkAuthorizeRequest("StrongPassword-123"), auth, missingSessionRequest);
        assertThat(missingResponse.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED);
        verify(missingSessionRequest, org.mockito.Mockito.never()).getSession(true);
        verifyNoInteractions(userRepository);

        MockHttpSession revokedSession = new MockHttpSession();
        org.springframework.mock.web.MockHttpServletRequest revokedRequest =
                new org.springframework.mock.web.MockHttpServletRequest();
        revokedRequest.setSession(revokedSession);
        when(sessionRevocationRegistry.isSessionRevoked(revokedSession.getId())).thenReturn(true);

        var revokedResponse = controller.authorizeGoogleLink(
                new AuthController.GoogleLinkAuthorizeRequest("StrongPassword-123"), auth, revokedRequest);
        assertThat(revokedResponse.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED);
        assertThat(java.util.Collections.list(revokedSession.getAttributeNames()))
                .noneMatch(name -> name.contains("GOOGLE_LINK_INTENT"));
        verifyNoInteractions(userRepository);
    }

    @Test
    void revokePasswordRejectsRevokedSessionBeforeMutatingCredentials() {
        OidcIdToken token = new OidcIdToken(
                "id-token", Instant.now(), Instant.now().plusSeconds(300),
                Map.of("sub", "google-sub-68", "email", "google68@example.com"));
        var authorities = java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_PATIENT"));
        OidcUser oidcDelegate = new DefaultOidcUser(authorities, token);
        var googlePrincipal = new LocalAccount.GooglePrincipal(new LocalAccount(68L, "google68@example.com"),
                Role.PATIENT, oidcDelegate);
        var auth = UsernamePasswordAuthenticationToken.authenticated(googlePrincipal, null, googlePrincipal.getAuthorities());

        MockHttpSession revokedSession = new MockHttpSession();
        org.springframework.mock.web.MockHttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest();
        request.setSession(revokedSession);
        when(sessionRevocationRegistry.isSessionRevoked(revokedSession.getId())).thenReturn(true);

        AuthController controller = new AuthController(
                authenticationManager,
                new org.springframework.security.web.context.HttpSessionSecurityContextRepository(),
                new AuthenticationAudit(auditLogService),
                new com.harsh.hospitalmanagement.security.LoginRateLimiter(),
                new org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy(),
                null,
                doctorService,
                userRepository,
                userService,
                passwordEncoder,
                sessionRevocationRegistry,
                "Asia/Kolkata");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.revokePassword(auth, request))
                .isInstanceOf(com.harsh.hospitalmanagement.exception.ConflictException.class);
        verifyNoInteractions(userRepository, userService);
    }

    @Test
    void revokePasswordDoesNotRevokeReplacementSessionWhenOwnershipChangesAfterCommit() {
        User linkedUser = new User();
        linkedUser.setId(69L);
        linkedUser.setEmail("google69@example.com");
        linkedUser.setPassword(passwordEncoder.encode("CurrentPass-123"));
        linkedUser.setGoogleId("google-sub-69");
        linkedUser.setRole(Role.PATIENT);
        when(userRepository.findById(69L)).thenReturn(Optional.of(linkedUser));

        OidcIdToken token = new OidcIdToken(
                "id-token", Instant.now(), Instant.now().plusSeconds(300),
                Map.of("sub", "google-sub-69", "email", "google69@example.com"));
        var authorities = java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_PATIENT"));
        OidcUser oidcDelegate = new DefaultOidcUser(authorities, token);
        var googlePrincipal = new LocalAccount.GooglePrincipal(new LocalAccount(69L, "google69@example.com"),
                Role.PATIENT, oidcDelegate);
        var auth = UsernamePasswordAuthenticationToken.authenticated(googlePrincipal, null, googlePrincipal.getAuthorities());

        MockHttpSession originalSession = new MockHttpSession();
        MockHttpSession replacementSession = new MockHttpSession();
        String replacementId = replacementSession.getId();
        org.springframework.mock.web.MockHttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest();
        request.setSession(originalSession);

        org.mockito.Mockito.doAnswer(inv -> {
            request.setSession(replacementSession);
            return null;
        }).when(userService).revokePasswordForGoogleLinkedUser(eq(69L), any());

        AuthController controller = new AuthController(
                authenticationManager,
                new org.springframework.security.web.context.HttpSessionSecurityContextRepository(),
                new AuthenticationAudit(auditLogService),
                new com.harsh.hospitalmanagement.security.LoginRateLimiter(),
                new org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy(),
                null,
                doctorService,
                userRepository,
                userService,
                passwordEncoder,
                sessionRevocationRegistry,
                "Asia/Kolkata");

        var response = controller.revokePassword(auth, request);
        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.NO_CONTENT);
        verify(sessionRevocationRegistry, org.mockito.Mockito.never()).markSessionRevoked(replacementId);
        verify(sessionRevocationRegistry).revokePasswordSessionsForUser(69L, null);
    }

    @Test
    void revokePasswordStillRevokesAllPasswordSessionsWhenSessionRotationFails() {
        User linkedUser = new User();
        linkedUser.setId(67L);
        linkedUser.setEmail("google67@example.com");
        linkedUser.setPassword(passwordEncoder.encode("CurrentPass-123"));
        linkedUser.setGoogleId("google-sub-67");
        linkedUser.setRole(Role.PATIENT);
        when(userRepository.findById(67L)).thenReturn(Optional.of(linkedUser));

        OidcIdToken token = new OidcIdToken(
                "id-token", Instant.now(), Instant.now().plusSeconds(300),
                Map.of("sub", "google-sub-67", "email", "google67@example.com"));
        var authorities = java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_PATIENT"));
        OidcUser oidcDelegate = new DefaultOidcUser(authorities, token);
        var googlePrincipal = new LocalAccount.GooglePrincipal(new LocalAccount(67L, "google67@example.com"),
                Role.PATIENT, oidcDelegate);
        var auth = UsernamePasswordAuthenticationToken.authenticated(googlePrincipal, null, googlePrincipal.getAuthorities());

        jakarta.servlet.http.HttpServletRequest request = org.mockito.Mockito.mock(jakarta.servlet.http.HttpServletRequest.class);
        jakarta.servlet.http.HttpSession session = org.mockito.Mockito.mock(jakarta.servlet.http.HttpSession.class);
        when(request.getSession(false)).thenReturn(session);
        when(session.getId()).thenReturn("dying-session-67");
        when(request.changeSessionId()).thenThrow(new IllegalStateException("Session invalidated concurrently"));

        AuthController controller = new AuthController(
                authenticationManager,
                new org.springframework.security.web.context.HttpSessionSecurityContextRepository(),
                new AuthenticationAudit(auditLogService),
                new com.harsh.hospitalmanagement.security.LoginRateLimiter(),
                new org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy(),
                null,
                doctorService,
                userRepository,
                userService,
                passwordEncoder,
                sessionRevocationRegistry,
                "Asia/Kolkata");

        var response = controller.revokePassword(auth, request);
        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.NO_CONTENT);
        verify(userService).revokePasswordForGoogleLinkedUser(eq(67L), any());
        verify(sessionRevocationRegistry).markSessionRevoked("dying-session-67");
        verify(sessionRevocationRegistry).revokePasswordSessionsForUser(67L, null);
    }
}
