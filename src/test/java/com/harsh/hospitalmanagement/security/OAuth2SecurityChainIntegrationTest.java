package com.harsh.hospitalmanagement.security;

import com.harsh.hospitalmanagement.config.GoogleOAuthConfiguration;
import com.harsh.hospitalmanagement.config.SecurityConfig;
import com.harsh.hospitalmanagement.config.SensitiveResponseHeaders;
import com.harsh.hospitalmanagement.controller.AuthController;
import com.harsh.hospitalmanagement.dto.AuthMeResponse;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.service.CustomOidcUserService;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.builders.AuthenticationManagerBuilder;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.authentication.OAuth2LoginAuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizationRequestRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.client.web.OAuth2LoginAuthenticationFilter;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.OidcUserInfo;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.cors.CorsConfigurationSource;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OAuth2SecurityChainIntegrationTest {

    private static final String FRONTEND_URL = "http://localhost:5173/";

    @Mock
    private CustomOidcUserService customOidcUserService;

    private SecurityFilterChain productionChain;
    private FilterChainProxy filterChainProxy;
    private AuthenticationManager authManager;

    @BeforeEach
    void setUp() throws Exception {
        SecurityConfig securityConfig = new SecurityConfig();

        ClientRegistration google = CommonOAuth2Provider.GOOGLE.getBuilder("google")
                .clientId("test-client-id-12345.apps.googleusercontent.com")
                .clientSecret("test-client-secret-xyz")
                .build();
        ClientRegistrationRepository clientRegistrationRepository =
                new InMemoryClientRegistrationRepository(google);

        @SuppressWarnings("unchecked")
        ObjectProvider<ClientRegistrationRepository> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(clientRegistrationRepository);

        // Build HttpSecurity using standalone Spring Security builders
        AuthenticationManagerBuilder authBuilder = mock(AuthenticationManagerBuilder.class);
        authManager = mock(AuthenticationManager.class);
        when(authBuilder.build()).thenReturn(authManager);

        StaticApplicationContext context = new StaticApplicationContext();
        context.registerBean(PathPatternRequestMatcher.Builder.class, PathPatternRequestMatcher::withDefaults);
        context.refresh();

        Map<Class<?>, Object> sharedObjects = new java.util.HashMap<>();
        sharedObjects.put(AuthenticationManagerBuilder.class, authBuilder);
        sharedObjects.put(AuthenticationManager.class, authManager);
        sharedObjects.put(ApplicationContext.class, context);
        sharedObjects.put(PathPatternRequestMatcher.Builder.class, PathPatternRequestMatcher.withDefaults());

        org.springframework.security.config.ObjectPostProcessor<Object> objectPostProcessor =
                new org.springframework.security.config.ObjectPostProcessor<>() {
                    @Override
                    public <O> O postProcess(O object) {
                        return object;
                    }
                };

        HttpSecurity http = new HttpSecurity(objectPostProcessor, authBuilder, sharedObjects);

        CorsConfigurationSource corsSource = securityConfig.corsConfigurationSource(FRONTEND_URL, "", true);

        // Build the REAL SecurityFilterChain bean from SecurityConfig
        productionChain = securityConfig.securityFilterChain(
                http,
                new HttpSessionSecurityContextRepository(),
                new HttpSessionCsrfTokenRepository(),
                customOidcUserService,
                corsSource,
                provider,
                FRONTEND_URL
        );

        filterChainProxy = new FilterChainProxy(productionChain);
    }

    private LocalAccount.GooglePrincipal createOidcPrincipal(Role role, long userId, String email) {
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
        return new LocalAccount.GooglePrincipal(account, role, verifiedUser);
    }

    private void stubSuccessfulAuthentication(Role role, long userId, String email) {
        LocalAccount.GooglePrincipal principal = createOidcPrincipal(role, userId, email);
        doAnswer(inv -> {
            OAuth2LoginAuthenticationToken reqToken = inv.getArgument(0);
            if (reqToken == null) {
                return null;
            }
            OAuth2AccessToken accessToken = new OAuth2AccessToken(
                    OAuth2AccessToken.TokenType.BEARER,
                    "mock-token-" + userId,
                    Instant.now(),
                    Instant.now().plusSeconds(3600)
            );
            return new OAuth2LoginAuthenticationToken(
                    reqToken.getClientRegistration(),
                    reqToken.getAuthorizationExchange(),
                    principal,
                    List.of(new SimpleGrantedAuthority("ROLE_" + role.name())),
                    accessToken
            );
        }).when(authManager).authenticate(any());
    }

    @Test
    @DisplayName("SecurityConfig wires pre-filter and OAuth2AuthenticationSuccessHandler in production chain")
    void securityConfigWiresHandlersCorrectly() {
        List<Filter> filters = productionChain.getFilters();

        // 1. Verify OAuth2LoginAuthenticationFilter is present and wired with OAuth2AuthenticationSuccessHandler
        OAuth2LoginAuthenticationFilter loginFilter = filters.stream()
                .filter(f -> f instanceof OAuth2LoginAuthenticationFilter)
                .map(f -> (OAuth2LoginAuthenticationFilter) f)
                .findFirst()
                .orElse(null);

        assertThat(loginFilter).as("OAuth2LoginAuthenticationFilter must be present in chain").isNotNull();

        AuthenticationSuccessHandler successHandler =
                (AuthenticationSuccessHandler) ReflectionTestUtils.getField(loginFilter, "successHandler");
        assertThat(successHandler)
                .as("SuccessHandler on OAuth2LoginFilter must be OAuth2AuthenticationSuccessHandler")
                .isInstanceOf(OAuth2AuthenticationSuccessHandler.class);

        AuthenticationFailureHandler failureHandler =
                (AuthenticationFailureHandler) ReflectionTestUtils.getField(loginFilter, "failureHandler");
        assertThat(failureHandler)
                .as("FailureHandler must be configured on OAuth2LoginFilter")
                .isNotNull();
    }

    @Test
    @DisplayName("Production pre-filter on /oauth2/authorization/google captures valid redirect in state-bound session entry")
    void productionPreFilterCapturesValidRedirect() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        request.setParameter("redirect", "/patient?doctorId=88&specialtyId=2");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterChainProxy.doFilter(request, response, new MockFilterChain());

        HttpSession session = request.getSession(false);
        assertThat(session).isNotNull();

        // Verify that StateBoundAuthorizationRequestRepository captured the redirect bound to the generated state
        String capturedRedirect = null;
        java.util.Enumeration<String> names = session.getAttributeNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (name.startsWith(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX)) {
                Object obj = session.getAttribute(name);
                if (obj instanceof StateBoundAuthorizationRequestRepository.RedirectEntry entry) {
                    capturedRedirect = entry.redirect();
                    break;
                }
            }
        }
        assertThat(capturedRedirect)
                .as("Redirect target must be saved under state-bound prefix")
                .isEqualTo("/patient?doctorId=88&specialtyId=2");
    }

    @Test
    @DisplayName("Production pre-filter does not store redirect when redirect parameter is omitted")
    void productionPreFilterDoesNotStoreRedirectWhenOmitted() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterChainProxy.doFilter(request, response, new MockFilterChain());

        HttpSession session = request.getSession(false);
        assertThat(session).isNotNull();

        boolean hasRedirectAttr = false;
        java.util.Enumeration<String> names = session.getAttributeNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (name.startsWith(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX)) {
                hasRedirectAttr = true;
                break;
            }
        }
        assertThat(hasRedirectAttr).isFalse();
    }

    private OAuth2AuthorizationRequest createAuthorizationRequest(String state) {
        return OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("test-client-id-12345.apps.googleusercontent.com")
                .redirectUri("http://localhost:8080/login/oauth2/code/google")
                .scopes(Set.of("openid", "profile", "email"))
                .state(state)
                .attributes(attrs -> attrs.put(org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames.REGISTRATION_ID, "google"))
                .build();
    }

    @Test
    @DisplayName("Production OAuth callback success through filter chain sets all sensitive headers and role destination")
    void productionSuccessHandlerExecution() throws Exception {
        String state = "state-success-123";
        OAuth2AuthorizationRequest authReq = createAuthorizationRequest(state);

        MockHttpSession session = new MockHttpSession();
        session.setAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state,
                new StateBoundAuthorizationRequestRepository.StateSessionEntry(authReq, "/patient?doctorId=77", System.currentTimeMillis()));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        request.setParameter("code", "test-auth-code");
        request.setParameter("state", state);
        request.setSession(session);
        MockHttpServletResponse response = new MockHttpServletResponse();

        stubSuccessfulAuthentication(Role.PATIENT, 777L, "patient777@example.com");

        filterChainProxy.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient?doctorId=77");
        assertThat(response.getHeader("Cache-Control")).isEqualTo(SensitiveResponseHeaders.CACHE_CONTROL_NO_STORE);
        assertThat(response.getHeader("Pragma")).isEqualTo(SensitiveResponseHeaders.PRAGMA_NO_CACHE);
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo(SensitiveResponseHeaders.NOSNIFF);
        assertThat(session.getAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state)).isNull();
        assertThat(session.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state)).isNull();
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void directGoogleLoginUsesTheLocalRoleAndPersistsSessionForAuthMe(Role role) throws Exception {
        long userId = 777L;
        String email = "existing-user@example.com";
        String state = "direct-google-state";
        var session = new MockHttpSession();
        session.setAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state,
                new StateBoundAuthorizationRequestRepository.StateSessionEntry(
                        createAuthorizationRequest(state), null, System.currentTimeMillis()));
        var callback = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        callback.setParameter("code", "synthetic-code");
        callback.setParameter("state", state);
        callback.setSession(session);
        var callbackResponse = new MockHttpServletResponse();
        stubSuccessfulAuthentication(role, userId, email);

        filterChainProxy.doFilter(callback, callbackResponse, new MockFilterChain());

        assertThat(callbackResponse.getRedirectedUrl()).isEqualTo(FRONTEND_URL + switch (role) {
            case PATIENT -> "patient";
            case DOCTOR -> "doctor";
            case ADMIN -> "admin";
        });

        var authMeRequest = new MockHttpServletRequest("GET", "/api/auth/me");
        authMeRequest.setSession(session);
        var authMe = new AuthController(null, null, null, null, null);
        var response = new AtomicReference<ResponseEntity<?>>();
        filterChainProxy.doFilter(authMeRequest, new MockHttpServletResponse(), (request, result) ->
                response.set(authMe.getCurrentUser(SecurityContextHolder.getContext().getAuthentication())));

        assertThat(response.get()).isNotNull();
        assertThat(response.get().getStatusCode().value()).isEqualTo(200);
        assertThat(response.get().getBody()).isInstanceOfSatisfying(AuthMeResponse.class, me -> {
            assertThat(me.getId()).isEqualTo(userId);
            assertThat(me.getEmail()).isEqualTo(email);
            assertThat(me.getRole()).isEqualTo("ROLE_" + role.name());
        });
    }

    @Test
    @DisplayName("Production OAuth callback failure through filter chain clears state redirect and sets all sensitive headers")
    void productionFailureHandlerExecution() throws Exception {
        String state = "state-fail-456";
        OAuth2AuthorizationRequest authReq = createAuthorizationRequest(state);

        MockHttpSession session = new MockHttpSession();
        session.setAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state, authReq);
        session.setAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state,
                new StateBoundAuthorizationRequestRepository.RedirectEntry("/patient?doctorId=12", System.currentTimeMillis()));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        request.setParameter("code", "bad-auth-code");
        request.setParameter("state", state);
        request.setSession(session);
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(authManager.authenticate(any())).thenThrow(
                new OAuth2AuthenticationException(new OAuth2Error("invalid_credentials")));

        filterChainProxy.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/login?error=google");
        assertThat(response.getHeader("Cache-Control")).isEqualTo(SensitiveResponseHeaders.CACHE_CONTROL_NO_STORE);
        assertThat(response.getHeader("Pragma")).isEqualTo(SensitiveResponseHeaders.PRAGMA_NO_CACHE);
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo(SensitiveResponseHeaders.NOSNIFF);
        assertThat(session.getAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state)).isNull();
        assertThat(session.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state)).isNull();
    }

    @Test
    @DisplayName("Mismatched state callback is rejected with 302 to /login?error=google and preserves pending attempt")
    void mismatchedStateRejectionPreservesPendingAttempt() throws Exception {
        String pendingState = "pending-state-tab1";
        OAuth2AuthorizationRequest authReq = createAuthorizationRequest(pendingState);

        MockHttpSession session = new MockHttpSession();
        session.setAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + pendingState, authReq);
        session.setAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + pendingState,
                new StateBoundAuthorizationRequestRepository.RedirectEntry("/patient?tab=1", System.currentTimeMillis()));

        // Callback arrives with an unknown/mismatched state that has no saved authorization request
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        request.setParameter("code", "some-auth-code");
        request.setParameter("state", "unrecognized-state-tab2");
        request.setSession(session);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterChainProxy.doFilter(request, response, new MockFilterChain());

        // Spring Security rejects with authorization_request_not_found failure handler
        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:5173/login?error=google");
        assertThat(response.getHeader("Cache-Control")).isEqualTo(SensitiveResponseHeaders.CACHE_CONTROL_NO_STORE);
        assertThat(response.getHeader("Pragma")).isEqualTo(SensitiveResponseHeaders.PRAGMA_NO_CACHE);
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo(SensitiveResponseHeaders.NOSNIFF);

        // Pending state attempt in Tab 1 must remain completely intact
        assertThat(session.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + pendingState))
                .isNotNull();
        assertThat(session.getAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + pendingState))
                .isNotNull();
    }

    @Test
    @DisplayName("Concurrent OAuth attempts in same session do not overwrite each other")
    void concurrentOAuthAttemptsInSameSessionDoNotOverwriteEachOther() throws Exception {
        String state1 = "state-tab1-concurrent";
        String state2 = "state-tab2-concurrent";
        OAuth2AuthorizationRequest authReq1 = createAuthorizationRequest(state1);
        OAuth2AuthorizationRequest authReq2 = createAuthorizationRequest(state2);

        MockHttpSession sharedSession = new MockHttpSession();
        sharedSession.setAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state1,
                new StateBoundAuthorizationRequestRepository.StateSessionEntry(authReq1, "/patient?tab=1", System.currentTimeMillis()));
        sharedSession.setAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state1,
                new StateBoundAuthorizationRequestRepository.RedirectEntry("/patient?tab=1", System.currentTimeMillis()));

        sharedSession.setAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state2,
                new StateBoundAuthorizationRequestRepository.StateSessionEntry(authReq2, "/patient?tab=2", System.currentTimeMillis()));
        sharedSession.setAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state2,
                new StateBoundAuthorizationRequestRepository.RedirectEntry("/patient?tab=2", System.currentTimeMillis()));

        // Tab 1 completes first
        MockHttpServletRequest request1 = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        request1.setParameter("code", "code-1");
        request1.setParameter("state", state1);
        request1.setSession(sharedSession);
        MockHttpServletResponse response1 = new MockHttpServletResponse();

        stubSuccessfulAuthentication(Role.PATIENT, 101L, "tab1@example.com");
        filterChainProxy.doFilter(request1, response1, new MockFilterChain());

        assertThat(response1.getStatus()).isEqualTo(302);
        assertThat(response1.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient?tab=1");

        // Tab 1 state is consumed, Tab 2 state is untouched
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state1)).isNull();
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state1)).isNull();
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state2)).isNotNull();
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state2)).isNotNull();

        // Now Tab 2 completes
        MockHttpServletRequest request2 = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        request2.setParameter("code", "code-2");
        request2.setParameter("state", state2);
        request2.setSession(sharedSession);
        MockHttpServletResponse response2 = new MockHttpServletResponse();

        stubSuccessfulAuthentication(Role.PATIENT, 102L, "tab2@example.com");
        filterChainProxy.doFilter(request2, response2, new MockFilterChain());

        assertThat(response2.getStatus()).isEqualTo(302);
        assertThat(response2.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient?tab=2");

        // Both consumed
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state2)).isNull();
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.REDIRECT_ATTR_PREFIX + state2)).isNull();
    }

    @Test
    @DisplayName("Two real OAuth initiations in the same session create independent state-bound entries without overwriting")
    void twoRealInitiationsInSameSessionDoNotOverwriteEachOther() throws Exception {
        MockHttpSession sharedSession = new MockHttpSession();

        // 1. First initiation in Tab 1
        MockHttpServletRequest initReq1 = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        initReq1.setParameter("redirect", "/patient?tab=init1");
        initReq1.setSession(sharedSession);
        MockHttpServletResponse initRes1 = new MockHttpServletResponse();
        filterChainProxy.doFilter(initReq1, initRes1, new MockFilterChain());

        // Extract state1 generated by OAuth2AuthorizationRequestRedirectFilter
        String state1 = null;
        for (java.util.Enumeration<String> e = sharedSession.getAttributeNames(); e.hasMoreElements();) {
            String name = e.nextElement();
            if (name.startsWith(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX)) {
                state1 = name.substring(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX.length());
                break;
            }
        }
        assertThat(state1).isNotNull();

        // 2. Second initiation in Tab 2 on the SAME session
        MockHttpServletRequest initReq2 = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        initReq2.setParameter("redirect", "/patient?tab=init2");
        initReq2.setSession(sharedSession);
        MockHttpServletResponse initRes2 = new MockHttpServletResponse();
        filterChainProxy.doFilter(initReq2, initRes2, new MockFilterChain());

        // Extract state2
        String state2 = null;
        for (java.util.Enumeration<String> e = sharedSession.getAttributeNames(); e.hasMoreElements();) {
            String name = e.nextElement();
            if (name.startsWith(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX) && !name.endsWith(state1)) {
                state2 = name.substring(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX.length());
                break;
            }
        }
        assertThat(state2).isNotNull();
        assertThat(state2).isNotEqualTo(state1);

        // Verify BOTH states exist in the shared session
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state1)).isNotNull();
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state2)).isNotNull();

        // 3. Callback for Tab 1 arrives
        MockHttpServletRequest callback1 = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        callback1.setParameter("code", "code-init-1");
        callback1.setParameter("state", state1);
        callback1.setSession(sharedSession);
        MockHttpServletResponse cbRes1 = new MockHttpServletResponse();

        stubSuccessfulAuthentication(Role.PATIENT, 201L, "init1@example.com");
        filterChainProxy.doFilter(callback1, cbRes1, new MockFilterChain());

        assertThat(cbRes1.getStatus()).isEqualTo(302);
        assertThat(cbRes1.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient?tab=init1");

        // State 1 is consumed, State 2 is still alive in the session!
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state1)).isNull();
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state2)).isNotNull();

        // 4. Callback for Tab 2 arrives
        MockHttpServletRequest callback2 = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        callback2.setParameter("code", "code-init-2");
        callback2.setParameter("state", state2);
        callback2.setSession(sharedSession);
        MockHttpServletResponse cbRes2 = new MockHttpServletResponse();

        stubSuccessfulAuthentication(Role.PATIENT, 202L, "init2@example.com");
        filterChainProxy.doFilter(callback2, cbRes2, new MockFilterChain());

        assertThat(cbRes2.getStatus()).isEqualTo(302);
        assertThat(cbRes2.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient?tab=init2");

        // Both consumed
        assertThat(sharedSession.getAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state2)).isNull();
    }

    @Test
    @DisplayName("Duplicate overlapping callback for same state is rejected and cannot strip winning callback's redirect")
    void duplicateCallbackRejectedWithoutStrippingWinner() throws Exception {
        String state = "state-race-winner";
        OAuth2AuthorizationRequest authReq = createAuthorizationRequest(state);

        MockHttpSession session = new MockHttpSession();
        session.setAttribute(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX + state,
                new StateBoundAuthorizationRequestRepository.StateSessionEntry(authReq, "/patient?winner=true", System.currentTimeMillis()));

        // Callback 1 (Winner) initiates through filter chain
        MockHttpServletRequest cbReq1 = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        cbReq1.setParameter("code", "auth-code-winner");
        cbReq1.setParameter("state", state);
        cbReq1.setSession(session);
        MockHttpServletResponse cbRes1 = new MockHttpServletResponse();

        // Duplicate Callback 2 arrives for the exact same state while Callback 1 is in-flight
        MockHttpServletRequest cbReq2 = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        cbReq2.setParameter("code", "auth-code-duplicate");
        cbReq2.setParameter("state", state);
        cbReq2.setSession(session);
        MockHttpServletResponse cbRes2 = new MockHttpServletResponse();

        LocalAccount.GooglePrincipal principal = createOidcPrincipal(Role.PATIENT, 301L, "winner@example.com");

        // When Winner reaches authManager.authenticate (after claiming state, but before successHandler runs):
        // Pause Winner, execute duplicate Callback 2 through filterChainProxy to its failureHandler, then resume Winner!
        doAnswer(inv -> {
            OAuth2LoginAuthenticationToken reqToken = inv.getArgument(0);
            if (reqToken == null) {
                return null;
            }

            // Interleaved: Execute duplicate Callback 2 while Winner is paused in authentication
            filterChainProxy.doFilter(cbReq2, cbRes2, new MockFilterChain());

            // Duplicate callback must be immediately rejected with 302 to login error and sensitive headers
            assertThat(cbRes2.getStatus()).isEqualTo(302);
            assertThat(cbRes2.getRedirectedUrl()).isEqualTo("http://localhost:5173/login?error=google");
            assertThat(cbRes2.getHeader("Cache-Control")).isEqualTo(SensitiveResponseHeaders.CACHE_CONTROL_NO_STORE);
            assertThat(cbRes2.getHeader("Pragma")).isEqualTo(SensitiveResponseHeaders.PRAGMA_NO_CACHE);
            assertThat(cbRes2.getHeader("X-Content-Type-Options")).isEqualTo(SensitiveResponseHeaders.NOSNIFF);

            // Now complete Winner's authentication
            OAuth2AccessToken accessToken = new OAuth2AccessToken(
                    OAuth2AccessToken.TokenType.BEARER,
                    "mock-token-301",
                    Instant.now(),
                    Instant.now().plusSeconds(3600)
            );
            return new OAuth2LoginAuthenticationToken(
                    reqToken.getClientRegistration(),
                    reqToken.getAuthorizationExchange(),
                    principal,
                    List.of(new SimpleGrantedAuthority("ROLE_PATIENT")),
                    accessToken
            );
        }).when(authManager).authenticate(any());

        // Run Winner through the filter chain
        filterChainProxy.doFilter(cbReq1, cbRes1, new MockFilterChain());

        // Winner successfully lands on /patient?winner=true despite duplicate callback failure cleanup
        assertThat(cbRes1.getStatus()).isEqualTo(302);
        assertThat(cbRes1.getRedirectedUrl()).isEqualTo("http://localhost:5173/patient?winner=true");
        assertThat(cbRes1.getHeader("Cache-Control")).isEqualTo(SensitiveResponseHeaders.CACHE_CONTROL_NO_STORE);
        assertThat(cbRes1.getHeader("Pragma")).isEqualTo(SensitiveResponseHeaders.PRAGMA_NO_CACHE);
        assertThat(cbRes1.getHeader("X-Content-Type-Options")).isEqualTo(SensitiveResponseHeaders.NOSNIFF);
    }

    @Test
    @DisplayName("Initiating more than MAX_PENDING_ENTRIES_PER_SESSION evicts oldest pending entries")
    void initiatingBeyondCapEvictsOldestEntry() throws Exception {
        MockHttpSession session = new MockHttpSession();
        // Initiate 6 requests
        for (int i = 1; i <= 6; i++) {
            MockHttpServletRequest initReq = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
            initReq.setParameter("redirect", "/patient?attempt=" + i);
            initReq.setSession(session);
            MockHttpServletResponse initRes = new MockHttpServletResponse();
            filterChainProxy.doFilter(initReq, initRes, new MockFilterChain());
        }

        // Count how many AUTH_REQUEST_ATTR_PREFIX entries remain in session
        int activeCount = 0;
        java.util.Enumeration<String> names = session.getAttributeNames();
        while (names.hasMoreElements()) {
            if (names.nextElement().startsWith(StateBoundAuthorizationRequestRepository.AUTH_REQUEST_ATTR_PREFIX)) {
                activeCount++;
            }
        }
        assertThat(activeCount).isLessThanOrEqualTo(StateBoundAuthorizationRequestRepository.MAX_PENDING_ENTRIES_PER_SESSION);
    }
}
