package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.security.AuthenticationAudit;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.OidcUserInfo;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CustomOidcUserServiceTest {

    @Mock
    private UserService userService;

    @Mock
    private OAuth2UserService<OidcUserRequest, OidcUser> delegate;

    @Mock
    private OidcUserRequest userRequest;

    @Mock
    private AuthenticationAudit audit;

    private CustomOidcUserService customOidcUserService;

    @BeforeEach
    void setUp() {
        customOidcUserService = new CustomOidcUserService(userService, audit, delegate);
        when(userRequest.getClientRegistration()).thenReturn(CommonOAuth2Provider.GOOGLE
                .getBuilder("google").clientId("test-id").clientSecret("test-placeholder").build());
    }

    private OidcUser createMockOidcUser(String email, String sub, Boolean emailVerified) {
        Map<String, Object> claims = emailVerified == null
                ? Map.of("sub", sub, "email", email)
                : Map.of("sub", sub, "email", email, "email_verified", emailVerified);
        OidcIdToken idToken = new OidcIdToken("token-value", Instant.now(), Instant.now().plusSeconds(3600), claims);
        OidcUserInfo userInfo = new OidcUserInfo(claims);
        return new DefaultOidcUser(
                Collections.singleton(new SimpleGrantedAuthority("SCOPE_openid")),
                idToken,
                userInfo,
                "email"
        );
    }

    @Test
    void loadUser_shouldReturnOidcUserWithRole_whenEmailVerifiedAndValid() {
        OidcUser mockOidcUser = createMockOidcUser("test@hospital.com", "google-sub-1", true);
        when(delegate.loadUser(userRequest)).thenReturn(mockOidcUser);

        User user = new User();
        user.setId(42L);
        user.setEmail("local@hospital.com");
        user.setRole(Role.DOCTOR);
        user.setGoogleId("google-sub-1");
        when(userService.findOrCreateGoogleUser("test@hospital.com", "google-sub-1")).thenReturn(user);

        OidcUser result = customOidcUserService.loadUser(userRequest);

        assertThat(result).isNotNull();
        assertThat(result.getName()).isEqualTo("42");
        assertThat(((LocalAccount.Principal) result).account()).isEqualTo(new LocalAccount(42L, "local@hospital.com"));
        verify(audit).success(new LocalAccount(42L, "local@hospital.com"), "ROLE_DOCTOR", "Google", null);
        assertThat(result.getAuthorities())
                .extracting("authority")
                .contains("ROLE_DOCTOR");
    }

    @Test
    void loadUser_shouldThrowException_whenEmailIsMissing() {
        Map<String, Object> claims = Map.of("sub", "google-sub-no-email");
        OidcIdToken idToken = new OidcIdToken("token-value", Instant.now(), Instant.now().plusSeconds(3600), claims);
        OidcUser mockOidcUser = new DefaultOidcUser(
                Collections.singleton(new SimpleGrantedAuthority("SCOPE_openid")),
                idToken,
                "sub"
        );
        when(delegate.loadUser(userRequest)).thenReturn(mockOidcUser);

        assertThatThrownBy(() -> customOidcUserService.loadUser(userRequest))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(ex -> {
                    OAuth2AuthenticationException oauthEx = (OAuth2AuthenticationException) ex;
                    assertThat(oauthEx.getError().getErrorCode()).isEqualTo("missing_email");
                });

        verify(userService, never()).findOrCreateGoogleUser(anyString(), anyString());
    }

    @Test
    void loadUser_shouldThrowException_whenEmailIsNotVerified() {
        OidcUser mockOidcUser = createMockOidcUser("unverified@hospital.com", "google-sub-2", false);
        when(delegate.loadUser(userRequest)).thenReturn(mockOidcUser);

        assertThatThrownBy(() -> customOidcUserService.loadUser(userRequest))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(ex -> {
                    OAuth2AuthenticationException oauthEx = (OAuth2AuthenticationException) ex;
                    assertThat(oauthEx.getError().getErrorCode()).isEqualTo("unverified_email");
                });

        verify(userService, never()).findOrCreateGoogleUser(anyString(), anyString());
    }

    @Test
    void loadUser_shouldThrowException_whenAccountLinkConflictOccurs() {
        OidcUser mockOidcUser = createMockOidcUser("conflict@hospital.com", "google-sub-3", true);
        when(delegate.loadUser(userRequest)).thenReturn(mockOidcUser);

        when(userService.findOrCreateGoogleUser("conflict@hospital.com", "google-sub-3"))
                .thenThrow(new BadRequestException("Account is already linked to a different Google account"));

        assertThatThrownBy(() -> customOidcUserService.loadUser(userRequest))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(ex -> {
                    OAuth2AuthenticationException oauthEx = (OAuth2AuthenticationException) ex;
                    assertThat(oauthEx.getError().getErrorCode()).isEqualTo("account_link_conflict");
                });
    }
    @Test
    void missingVerificationClaimCannotProvisionAccount() {
        when(delegate.loadUser(userRequest)).thenReturn(createMockOidcUser("user@test.invalid", "sub-4", null));

        assertThatThrownBy(() -> customOidcUserService.loadUser(userRequest))
                .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                        ex -> assertThat(ex.getError().getErrorCode()).isEqualTo("unverified_email"));
        verifyNoInteractions(userService, audit);
    }

    @Test
    void auditFailurePreventsGoogleAuthentication() {
        when(delegate.loadUser(userRequest)).thenReturn(createMockOidcUser("user@test.invalid", "sub-5", true));
        User user = new User();
        user.setId(5L);
        user.setEmail("user@test.invalid");
        user.setRole(Role.PATIENT);
        when(userService.findOrCreateGoogleUser("user@test.invalid", "sub-5")).thenReturn(user);
        doThrow(new AuthenticationServiceException("audit unavailable"))
                .when(audit).success(new LocalAccount(5L, "user@test.invalid"), "ROLE_PATIENT", "Google", null);

        assertThatThrownBy(() -> customOidcUserService.loadUser(userRequest))
                .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                        ex -> assertThat(ex.getError().getErrorCode()).isEqualTo("audit_unavailable"));
    }

    @Test
    void loadUser_linksGoogleAccountWhenActiveLinkIntentMatchesSessionAndEmail() {
        var session = new org.springframework.mock.web.MockHttpSession();
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setSession(session);
        CustomOidcUserService.storeGoogleLinkIntent(session, 88L, "linked@hospital.com");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));

        var principal = new LocalAccount.PasswordPrincipal(
                new LocalAccount(88L, "linked@hospital.com"), "hash", Role.PATIENT);
        var currentAuth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                .authenticated(principal, null, principal.getAuthorities());
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(currentAuth);

        try {
            OidcUser mockOidcUser = createMockOidcUser("LINKED@hospital.com", "google-sub-88", true);
            when(delegate.loadUser(userRequest)).thenReturn(mockOidcUser);
            User linkedUser = new User();
            linkedUser.setId(88L);
            linkedUser.setEmail("linked@hospital.com");
            linkedUser.setRole(Role.PATIENT);
            linkedUser.setGoogleId("google-sub-88");
            when(userService.linkGoogleAccountAfterPasswordVerification(
                    eq(88L), eq("LINKED@hospital.com"), eq("google-sub-88"), any()))
                    .thenReturn(linkedUser);

            OidcUser result = customOidcUserService.loadUser(userRequest);

            assertThat(result).isInstanceOf(LocalAccount.GooglePrincipal.class);
            assertThat(result.getName()).isEqualTo("88");
            verify(userService, never()).findOrCreateGoogleUser(anyString(), anyString());
            verify(audit).success(new LocalAccount(88L, "linked@hospital.com"), "ROLE_PATIENT", "Google", null);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void loadUser_rejectsMismatchedGoogleLinkIntentSessionEmail() {
        var session = new org.springframework.mock.web.MockHttpSession();
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setSession(session);
        CustomOidcUserService.storeGoogleLinkIntent(session, 89L, "victim@hospital.com");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));

        var principal = new LocalAccount.PasswordPrincipal(
                new LocalAccount(89L, "victim@hospital.com"), "hash", Role.PATIENT);
        var currentAuth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                .authenticated(principal, null, principal.getAuthorities());
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(currentAuth);

        try {
            OidcUser mockOidcUser = createMockOidcUser("attacker@hospital.com", "google-sub-999", true);
            when(delegate.loadUser(userRequest)).thenReturn(mockOidcUser);

            assertThatThrownBy(() -> customOidcUserService.loadUser(userRequest))
                    .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                            ex -> assertThat(ex.getError().getErrorCode()).isEqualTo("account_link_conflict"));
            verifyNoInteractions(userService, audit);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void loadUser_rejectsRevokedSessionGoogleLinkIntent() {
        var session = new org.springframework.mock.web.MockHttpSession();
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setSession(session);
        CustomOidcUserService.storeGoogleLinkIntent(session, 90L, "revoked@hospital.com");
        var registry = new com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry();
        registry.markSessionRevoked(session.getId());
        CustomOidcUserService guardedService = new CustomOidcUserService(userService, audit, delegate, registry);

        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));

        var principal = new LocalAccount.PasswordPrincipal(
                new LocalAccount(90L, "revoked@hospital.com"), "hash", Role.PATIENT);
        var currentAuth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                .authenticated(principal, null, principal.getAuthorities());
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(currentAuth);

        try {
            OidcUser mockOidcUser = createMockOidcUser("revoked@hospital.com", "google-sub-90", true);
            when(delegate.loadUser(userRequest)).thenReturn(mockOidcUser);

            assertThatThrownBy(() -> guardedService.loadUser(userRequest))
                    .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                            ex -> assertThat(ex.getError().getErrorCode()).isEqualTo("account_link_conflict"));
            verifyNoInteractions(userService, audit);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void loadUser_pinsLinkGuardToIntentSessionIdAcrossConcurrentRotation() {
        var session = new org.springframework.mock.web.MockHttpSession();
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setSession(session);
        CustomOidcUserService.storeGoogleLinkIntent(session, 91L, "pinned@hospital.com");
        var registry = new com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry();
        CustomOidcUserService guardedService = new CustomOidcUserService(userService, audit, delegate, registry);

        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));

        var principal = new LocalAccount.PasswordPrincipal(
                new LocalAccount(91L, "pinned@hospital.com"), "hash", Role.PATIENT);
        var currentAuth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                .authenticated(principal, null, principal.getAuthorities());
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(currentAuth);

        try {
            OidcUser mockOidcUser = createMockOidcUser("pinned@hospital.com", "google-sub-91", true);
            when(delegate.loadUser(userRequest)).thenReturn(mockOidcUser);
            when(userService.linkGoogleAccountAfterPasswordVerification(
                    eq(91L), eq("pinned@hospital.com"), eq("google-sub-91"), any()))
                    .thenAnswer(invocation -> {
                        java.util.function.BooleanSupplier guard = invocation.getArgument(3);
                        assertThat(guard.getAsBoolean()).isTrue();
                        request.changeSessionId();
                        if (!guard.getAsBoolean()) {
                            throw new com.harsh.hospitalmanagement.exception.ConflictException(
                                    "ACCOUNT_SWITCHED", "Session rotated during link");
                        }
                        return null;
                    });

            assertThatThrownBy(() -> guardedService.loadUser(userRequest))
                    .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                            ex -> assertThat(ex.getError().getErrorCode()).isEqualTo("account_link_conflict"));
            verifyNoInteractions(audit);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void loadUser_rejectsRotationBetweenIntentValidationAndGuardConstruction() {
        var sessionA = new org.springframework.mock.web.MockHttpSession();
        var sessionB = new org.springframework.mock.web.MockHttpSession();
        CustomOidcUserService.storeGoogleLinkIntent(sessionA, 92L, "window@hospital.com");
        jakarta.servlet.http.HttpServletRequest rotatingRequest =
                mock(jakarta.servlet.http.HttpServletRequest.class);
        when(rotatingRequest.getSession(false))
                .thenReturn(sessionA, sessionA, sessionB);

        var registry = new com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry();
        CustomOidcUserService guardedService = new CustomOidcUserService(userService, audit, delegate, registry);

        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(rotatingRequest));

        var principal = new LocalAccount.PasswordPrincipal(
                new LocalAccount(92L, "window@hospital.com"), "hash", Role.PATIENT);
        var currentAuth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                .authenticated(principal, null, principal.getAuthorities());
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(currentAuth);

        try {
            OidcUser mockOidcUser = createMockOidcUser("window@hospital.com", "google-sub-92", true);
            when(delegate.loadUser(userRequest)).thenReturn(mockOidcUser);

            assertThatThrownBy(() -> guardedService.loadUser(userRequest))
                    .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                            ex -> assertThat(ex.getError().getErrorCode()).isEqualTo("account_link_conflict"));
            verifyNoInteractions(userService, audit);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}
