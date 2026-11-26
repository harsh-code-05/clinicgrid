package com.harsh.hospitalmanagement.security;

import com.harsh.hospitalmanagement.config.SensitiveResponseHeaders;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.OidcUserInfo;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.savedrequest.DefaultSavedRequest;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OAuth2AuthenticationSuccessHandlerTest {

    private static final String FRONTEND_URL = "http://localhost:5173/";
    private OAuth2AuthenticationSuccessHandler successHandler;
    private HttpSessionRequestCache requestCache;
    private MockHttpServletRequest request;
    private MockHttpServletResponse response;

    @BeforeEach
    void setUp() {
        requestCache = new HttpSessionRequestCache();
        successHandler = new OAuth2AuthenticationSuccessHandler(FRONTEND_URL, requestCache);
        request = new MockHttpServletRequest();
        response = new MockHttpServletResponse();
    }

    private Authentication createOidcAuthentication(Role role, long userId, String email) {
        Map<String, Object> claims = Map.of(
                "sub", "google-sub-" + userId,
                "email", email,
                "email_verified", true
        );
        OidcIdToken idToken = new OidcIdToken("token-" + userId, Instant.now(), Instant.now().plusSeconds(3600), claims);
        OidcUserInfo userInfo = new OidcUserInfo(claims);
        OidcUser verifiedUser = new DefaultOidcUser(
                Collections.singleton(new SimpleGrantedAuthority("SCOPE_openid")),
                idToken,
                userInfo,
                "email"
        );
        LocalAccount account = new LocalAccount(userId, email);
        LocalAccount.GooglePrincipal principal = new LocalAccount.GooglePrincipal(account, role, verifiedUser);

        return new OAuth2AuthenticationToken(
                principal,
                List.of(new SimpleGrantedAuthority("ROLE_" + role.name())),
                "google"
        );
    }

    @Nested
    @DisplayName("Role-based Landing Navigation")
    class RoleBasedNavigation {

        @Test
        @DisplayName("Authenticated PATIENT with no redirect lands on Patient Portal (/patient)")
        void patientWithoutRedirectLandsOnPatientPortal() throws Exception {
            Authentication auth = createOidcAuthentication(Role.PATIENT, 101L, "patient@example.com");

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient");
        }

        @Test
        @DisplayName("Newly registered Google PATIENT lands on Patient Portal (/patient)")
        void newlyRegisteredPatientLandsOnPatientPortal() throws Exception {
            // New Google user has role PATIENT
            User newUser = new User();
            newUser.setId(201L);
            newUser.setEmail("newuser@gmail.com");
            newUser.setRole(Role.PATIENT);

            Authentication auth = createOidcAuthentication(newUser.getRole(), newUser.getId(), newUser.getEmail());

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient");
        }

        @Test
        @DisplayName("Authenticated DOCTOR via Google lands on Doctor Portal (/doctor)")
        void doctorLandsOnDoctorPortal() throws Exception {
            Authentication auth = createOidcAuthentication(Role.DOCTOR, 301L, "doctor@clinicgrid.tech");

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/doctor");
        }

        @Test
        @DisplayName("Authenticated DOCTOR lands on /doctor even if a patient redirect was requested")
        void doctorIgnoresPatientRedirect() throws Exception {
            Authentication auth = createOidcAuthentication(Role.DOCTOR, 301L, "doctor@clinicgrid.tech");
            request.setParameter("redirect", "/patient?doctorId=42");

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/doctor");
        }

        @Test
        @DisplayName("Authenticated ADMIN via Google lands on Admin Portal (/admin)")
        void adminLandsOnAdminPortal() throws Exception {
            Authentication auth = createOidcAuthentication(Role.ADMIN, 401L, "admin@clinicgrid.tech");

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/admin");
        }

        @Test
        @DisplayName("Authenticated ADMIN lands on /admin even if a patient redirect was requested")
        void adminIgnoresPatientRedirect() throws Exception {
            Authentication auth = createOidcAuthentication(Role.ADMIN, 401L, "admin@clinicgrid.tech");
            String state = "state-admin";
            request.setParameter("state", state);
            MockHttpSession session = new MockHttpSession();
            session.setAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state,
                    new StateBoundAuthorizationRequestRepository.RedirectEntry("/patient/appointments/new", System.currentTimeMillis()));
            request.setSession(session);

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/admin");
        }
    }

    @Nested
    @DisplayName("Safe Patient Deep-Link Redirection")
    class SafePatientRedirects {

        @Test
        @DisplayName("PATIENT with valid state-bound redirect follows destination to /patient?doctorId=42")
        void patientFollowsValidSessionRedirect() throws Exception {
            Authentication auth = createOidcAuthentication(Role.PATIENT, 102L, "patient2@example.com");
            String state = "state-patient-42";
            request.setParameter("state", state);
            MockHttpSession session = new MockHttpSession();
            session.setAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state,
                    new StateBoundAuthorizationRequestRepository.RedirectEntry("/patient?doctorId=42&specialtyId=1", System.currentTimeMillis()));
            request.setSession(session);

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient?doctorId=42&specialtyId=1");
            // State redirect attribute must be consumed
            assertThat(session.getAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state)).isNull();
        }

        @Test
        @DisplayName("PATIENT with state-bound redirect older than 5 minutes discards stale destination")
        void patientDiscardsExpiredSessionRedirect() throws Exception {
            Authentication auth = createOidcAuthentication(Role.PATIENT, 102L, "patient2@example.com");
            String state = "state-expired";
            request.setParameter("state", state);
            MockHttpSession session = new MockHttpSession();
            session.setAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state,
                    new StateBoundAuthorizationRequestRepository.RedirectEntry("/patient?doctorId=42", System.currentTimeMillis() - (6 * 60 * 1000L)));
            request.setSession(session);

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient");
            assertThat(session.getAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state)).isNull();
        }

        @Test
        @DisplayName("PATIENT with raw callback query param redirect without state binding is ignored and defaults to /patient")
        void patientIgnoresUnboundCallbackParamRedirect() throws Exception {
            Authentication auth = createOidcAuthentication(Role.PATIENT, 103L, "patient3@example.com");
            request.setParameter("redirect", "/patient/appointments");

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient");
        }

        @Test
        @DisplayName("PATIENT with SavedRequest does not follow stale server request and defaults to /patient")
        void patientDoesNotFollowSavedRequest() throws Exception {
            Authentication auth = createOidcAuthentication(Role.PATIENT, 104L, "patient4@example.com");
            DefaultSavedRequest savedRequest = mock(DefaultSavedRequest.class);

            HttpSessionRequestCache mockCache = mock(HttpSessionRequestCache.class);
            when(mockCache.getRequest(request, response)).thenReturn(savedRequest);

            OAuth2AuthenticationSuccessHandler customHandler =
                    new OAuth2AuthenticationSuccessHandler(FRONTEND_URL, mockCache);

            customHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient");
            verify(mockCache).removeRequest(request, response);
        }
    }

    @Nested
    @DisplayName("Open-Redirect Prevention and Defenses")
    class OpenRedirectDefenses {

        @ParameterizedTest(name = "Malicious target {0} is blocked and falls back to /patient")
        @ValueSource(strings = {
                "https://evil.example/patient",
                "http://evil.example/patient",
                "//evil.example",
                "//patient",
                "/patient.evil.com",
                "/patients",
                "/patient-portal",
                "/patient//evil.com",
                "/patient\\evil.com",
                "/patient%5cevil.com",
                "/patient%5Cevil.com",
                "/patient/../doctor",
                "/patient/..",
                "/patient/..%2fadmin",
                "/patient/%2e%2e/doctor",
                "/patient/%2e/profile",
                "/patient/.\t./doctor",
                "/patient/.\n./admin",
                "/patient/.\r./doctor",
                "/patient/\r..\r/doctor",
                "/patient/\0../admin",
                "/patient/\u0000admin",
                "/patient/\u001Fadmin",
                "/patient/\u007Fadmin",
                "/patient%00admin",
                "/patient%0d%0aSet-Cookie:evil",
                "/patient%0D%0Atest",
                "/patient%1ftest",
                "/patient%7ftest",
                "javascript:alert(1)",
                "data:text/html,evil"
        })
        void maliciousRedirectFallsBackToPatientPortal(String maliciousTarget) throws Exception {
            Authentication auth = createOidcAuthentication(Role.PATIENT, 105L, "victim@example.com");
            String state = "state-malicious";
            request.setParameter("state", state);
            MockHttpSession session = new MockHttpSession();
            session.setAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state,
                    new StateBoundAuthorizationRequestRepository.RedirectEntry(maliciousTarget, System.currentTimeMillis()));
            request.setSession(session);

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient");
        }

        @Test
        @DisplayName("Rejected candidate redirect strictly falls back to /patient and does NOT fall through to SavedRequest")
        void rejectedCandidateDoesNotFallThroughToSavedRequest() throws Exception {
            Authentication auth = createOidcAuthentication(Role.PATIENT, 108L, "patient8@example.com");
            String state = "state-rejected";
            request.setParameter("state", state);
            MockHttpSession session = new MockHttpSession();
            session.setAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state,
                    new StateBoundAuthorizationRequestRepository.RedirectEntry("/patient.evil.com", System.currentTimeMillis()));
            request.setSession(session);

            DefaultSavedRequest savedRequest = mock(DefaultSavedRequest.class);
            when(savedRequest.getRedirectUrl()).thenReturn("http://localhost:5173/patient/appointments");

            HttpSessionRequestCache mockCache = mock(HttpSessionRequestCache.class);
            when(mockCache.getRequest(request, response)).thenReturn(savedRequest);

            OAuth2AuthenticationSuccessHandler customHandler =
                    new OAuth2AuthenticationSuccessHandler(FRONTEND_URL, mockCache);

            customHandler.onAuthenticationSuccess(request, response, auth);

            // Must fall back to /patient, NEVER fall through to the SavedRequest!
            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient");
        }

        @Test
        @DisplayName("SavedRequest pointing to external domain is blocked and falls back to /patient")
        void externalSavedRequestIsBlocked() throws Exception {
            Authentication auth = createOidcAuthentication(Role.PATIENT, 106L, "patient6@example.com");
            DefaultSavedRequest savedRequest = mock(DefaultSavedRequest.class);
            when(savedRequest.getRedirectUrl()).thenReturn("https://attacker.example/patient");

            HttpSessionRequestCache mockCache = mock(HttpSessionRequestCache.class);
            when(mockCache.getRequest(request, response)).thenReturn(savedRequest);

            OAuth2AuthenticationSuccessHandler customHandler =
                    new OAuth2AuthenticationSuccessHandler(FRONTEND_URL, mockCache);

            customHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient");
        }
    }

    @Nested
    @DisplayName("Security Headers and Response Hygiene")
    class SecurityHeaders {

        @Test
        @DisplayName("OAuth redirect response sets Cache-Control: no-store, Pragma: no-cache, X-Content-Type-Options: nosniff")
        void redirectSetsSensitiveResponseHeaders() throws Exception {
            Authentication auth = createOidcAuthentication(Role.PATIENT, 107L, "patient7@example.com");

            successHandler.onAuthenticationSuccess(request, response, auth);

            assertThat(response.getHeader("Cache-Control")).isEqualTo(SensitiveResponseHeaders.CACHE_CONTROL_NO_STORE);
            assertThat(response.getHeader("Pragma")).isEqualTo(SensitiveResponseHeaders.PRAGMA_NO_CACHE);
            assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo(SensitiveResponseHeaders.NOSNIFF);
        }

        @Test
        @DisplayName("Trailing slashes on frontend URL are normalized cleanly without double slashes")
        void frontendUrlNormalization() {
            OAuth2AuthenticationSuccessHandler handlerNoSlash =
                    new OAuth2AuthenticationSuccessHandler("http://localhost:5173", requestCache);
            assertThat(handlerNoSlash.getFrontendUrl()).isEqualTo("http://localhost:5173/");

            OAuth2AuthenticationSuccessHandler handlerMultiSlash =
                    new OAuth2AuthenticationSuccessHandler("http://localhost:5173///", requestCache);
            assertThat(handlerMultiSlash.getFrontendUrl()).isEqualTo("http://localhost:5173/");
        }
    }
}
