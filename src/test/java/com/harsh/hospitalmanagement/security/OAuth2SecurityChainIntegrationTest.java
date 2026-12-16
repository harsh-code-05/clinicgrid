package com.harsh.hospitalmanagement.security;

import com.harsh.hospitalmanagement.config.GoogleOAuthConfiguration;
import com.harsh.hospitalmanagement.config.SecurityConfig;
import com.harsh.hospitalmanagement.config.SensitiveResponseHeaders;
import com.harsh.hospitalmanagement.controller.AuthController;
import com.harsh.hospitalmanagement.dto.AuthMeResponse;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.repository.UserRepository;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.authentication.builders.AuthenticationManagerBuilder;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    @Test
    @DisplayName("Database role sync refreshes PasswordPrincipal session authorities and blocks stale admin access")
    void passwordPrincipalSessionSyncsDatabaseRoleChangesAndUpdatesContext() throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        FilterChainProxy dbBackedChain = buildChainWithUserRepository(userRepository);
        var contextRepository = new HttpSessionSecurityContextRepository();

        LocalAccount account = new LocalAccount(501L, "sync.pw@clinicgrid.tech");
        var initialPrincipal = new LocalAccount.PasswordPrincipal(account, "", Role.ADMIN);
        var initialAuth = UsernamePasswordAuthenticationToken.authenticated(
                initialPrincipal, null, initialPrincipal.getAuthorities());
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(initialAuth));

        User demotedUser = new User();
        demotedUser.setId(501L);
        demotedUser.setEmail("SYNC.PW@clinicgrid.tech");
        demotedUser.setPassword("$2a$10$hash");
        demotedUser.setRole(Role.PATIENT);
        when(userRepository.findById(501L)).thenReturn(Optional.of(demotedUser));

        MockHttpServletRequest adminReq = new MockHttpServletRequest("GET", "/api/admin/bills");
        adminReq.setSession(session);
        MockHttpServletResponse adminRes = new MockHttpServletResponse();
        AtomicBoolean handlerCalled = new AtomicBoolean(false);

        dbBackedChain.doFilter(adminReq, adminRes, (req, res) -> handlerCalled.set(true));

        assertThat(handlerCalled.get()).isFalse();
        assertThat(adminRes.getStatus()).isEqualTo(403);
        SecurityContext persisted = (SecurityContext) session.getAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        assertThat(persisted.getAuthentication().getAuthorities())
                .extracting(org.springframework.security.core.GrantedAuthority::getAuthority)
                .containsExactly("ROLE_PATIENT");
        assertThat(contextRepository).isNotNull();
    }

    @Test
    @DisplayName("Database role sync refreshes GooglePrincipal session authorities for promoted and demoted accounts")
    void googlePrincipalSessionSyncsDatabaseRoleChangesAndUpdatesContext() throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        FilterChainProxy dbBackedChain = buildChainWithUserRepository(userRepository);

        LocalAccount account = new LocalAccount(502L, "sync.oidc@clinicgrid.tech");
        LocalAccount.GooglePrincipal oidcPrincipal = createOidcPrincipal(Role.PATIENT, 502L, "sync.oidc@clinicgrid.tech");
        OAuth2AuthenticationToken initialOAuth = new OAuth2AuthenticationToken(
                oidcPrincipal, oidcPrincipal.getAuthorities(), "google");
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(initialOAuth));

        User promotedUser = new User();
        promotedUser.setId(502L);
        promotedUser.setEmail("sync.oidc@clinicgrid.tech");
        promotedUser.setRole(Role.DOCTOR);
        when(userRepository.findById(502L)).thenReturn(Optional.of(promotedUser));

        MockHttpServletRequest meReq = new MockHttpServletRequest("GET", "/api/auth/me");
        meReq.setSession(session);
        MockHttpServletResponse meRes = new MockHttpServletResponse();
        AtomicReference<List<String>> seenAuthorities = new AtomicReference<>();

        dbBackedChain.doFilter(meReq, meRes, (req, res) ->
                seenAuthorities.set(SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream()
                        .map(org.springframework.security.core.GrantedAuthority::getAuthority)
                        .toList()));

        assertThat(seenAuthorities.get()).containsExactly("ROLE_DOCTOR");
        SecurityContext persisted = (SecurityContext) session.getAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        assertThat(persisted.getAuthentication()).isInstanceOf(OAuth2AuthenticationToken.class);
        assertThat(persisted.getAuthentication().getAuthorities())
                .extracting(org.springframework.security.core.GrantedAuthority::getAuthority)
                .containsExactly("ROLE_DOCTOR");
    }

    @Test
    @DisplayName("Missing DB user or mismatched email invalidates stale session")
    void missingOrMismatchedDatabaseUserInvalidatesSessionAcrossFilterChain() throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        FilterChainProxy dbBackedChain = buildChainWithUserRepository(userRepository);

        LocalAccount account = new LocalAccount(503L, "gone@clinicgrid.tech");
        var principal = new LocalAccount.PasswordPrincipal(account, "", Role.ADMIN);
        MockHttpSession missingSession = new MockHttpSession();
        missingSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(
                        principal, null, principal.getAuthorities())));

        when(userRepository.findById(503L)).thenReturn(Optional.empty());
        MockHttpServletResponse missingRes = new MockHttpServletResponse();
        MockHttpServletRequest missingReq = new MockHttpServletRequest("GET", "/api/admin/bills");
        missingReq.setSession(missingSession);
        dbBackedChain.doFilter(missingReq, missingRes, (req, res) -> {
            throw new AssertionError("Filter chain must reject invalidated missing user before controller");
        });
        assertThat(missingSession.isInvalid()).isTrue();
        assertThat(missingRes.getStatus()).isEqualTo(401);

        User renamedUser = new User();
        renamedUser.setId(504L);
        renamedUser.setEmail("different@clinicgrid.tech");
        renamedUser.setRole(Role.PATIENT);
        when(userRepository.findById(504L)).thenReturn(Optional.of(renamedUser));
        LocalAccount mismatchedAccount = new LocalAccount(504L, "original@clinicgrid.tech");
        var mismatchedPrincipal = new LocalAccount.PasswordPrincipal(mismatchedAccount, "", Role.PATIENT);
        MockHttpSession mismatchSession = new MockHttpSession();
        mismatchSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(
                        mismatchedPrincipal, null, mismatchedPrincipal.getAuthorities())));

        var authMe = new AuthController(null, null, null, null, null);
        var authMeResponse = new AtomicReference<ResponseEntity<?>>();
        MockHttpServletResponse mismatchRes = new MockHttpServletResponse();
        MockHttpServletRequest mismatchReq = new MockHttpServletRequest("GET", "/api/auth/me");
        mismatchReq.setSession(mismatchSession);
        dbBackedChain.doFilter(mismatchReq, mismatchRes, (req, res) ->
                authMeResponse.set(authMe.getCurrentUser(SecurityContextHolder.getContext().getAuthentication())));
        assertThat(mismatchSession.isInvalid()).isTrue();
        assertThat(authMeResponse.get().getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("Concurrent logout while DB role refresh is in flight never recreates a session or retains auth")
    void concurrentLogoutDuringRoleRefreshNeverRecreatesSessionOrKeepsAuth() throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        FilterChainProxy dbBackedChain = buildChainWithUserRepository(userRepository);
        var csrfRepo = new HttpSessionCsrfTokenRepository();

        LocalAccount account = new LocalAccount(505L, "race.logout@clinicgrid.tech");
        var initialPrincipal = new LocalAccount.PasswordPrincipal(account, "", Role.PATIENT);
        var initialAuth = UsernamePasswordAuthenticationToken.authenticated(
                initialPrincipal, null, initialPrincipal.getAuthorities());
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(initialAuth));
        var csrfToken = csrfRepo.generateToken(new MockHttpServletRequest());
        MockHttpServletRequest csrfInitReq = new MockHttpServletRequest();
        csrfInitReq.setSession(session);
        csrfRepo.saveToken(csrfToken, csrfInitReq, new MockHttpServletResponse());

        User promotedUser = new User();
        promotedUser.setId(505L);
        promotedUser.setEmail("race.logout@clinicgrid.tech");
        promotedUser.setPassword("$2a$10$hash");
        promotedUser.setRole(Role.DOCTOR);

        var executor = Executors.newSingleThreadExecutor();
        try {
            // Obtain the masked CSRF header token produced by the real SecurityConfig CSRF handler.
            User initialUser = new User();
            initialUser.setId(505L);
            initialUser.setEmail("race.logout@clinicgrid.tech");
            initialUser.setPassword("$2a$10$hash");
            initialUser.setRole(Role.PATIENT);
            when(userRepository.findById(505L)).thenReturn(Optional.of(initialUser));
            var maskedCsrfToken = new AtomicReference<String>();
            MockHttpServletRequest csrfFetchReq = new MockHttpServletRequest("GET", "/api/auth/me");
            csrfFetchReq.setSession(session);
            dbBackedChain.doFilter(csrfFetchReq, new MockHttpServletResponse(), (req, res) -> {
                var tokenAttr = (org.springframework.security.web.csrf.CsrfToken) req.getAttribute(
                        org.springframework.security.web.csrf.CsrfToken.class.getName());
                if (tokenAttr != null) {
                    maskedCsrfToken.set(tokenAttr.getToken());
                }
            });
            assertThat(maskedCsrfToken.get()).isNotBlank();

            CountDownLatch enteredDbSync = new CountDownLatch(1);
            CountDownLatch allowDbSyncFinish = new CountDownLatch(1);
            when(userRepository.findById(505L)).thenAnswer(invocation -> {
                enteredDbSync.countDown();
                assertThat(allowDbSyncFinish.await(5, TimeUnit.SECONDS)).isTrue();
                return Optional.of(promotedUser);
            });

            MockHttpServletRequest inFlightReq = new MockHttpServletRequest("GET", "/api/doctors/me");
            inFlightReq.setSession(session);
            MockHttpServletResponse inFlightRes = new MockHttpServletResponse();
            AtomicBoolean handlerCalled = new AtomicBoolean(false);

            var future = executor.submit(() -> {
                dbBackedChain.doFilter(inFlightReq, inFlightRes, (req, res) -> handlerCalled.set(true));
                return null;
            });

            try {
                assertThat(enteredDbSync.await(5, TimeUnit.SECONDS)).isTrue();

                MockHttpServletRequest logoutReq = new MockHttpServletRequest("POST", "/api/auth/logout");
                logoutReq.setSession(session);
                logoutReq.addHeader(csrfToken.getHeaderName(), maskedCsrfToken.get());
                MockHttpServletResponse logoutRes = new MockHttpServletResponse();
                dbBackedChain.doFilter(logoutReq, logoutRes, (req, res) -> {});
                assertThat(logoutRes.getStatus()).isEqualTo(204);
                assertThat(session.isInvalid()).isTrue();
            } finally {
                allowDbSyncFinish.countDown();
            }
            future.get(5, TimeUnit.SECONDS);

            assertThat(handlerCalled.get()).isFalse();
            assertThat(inFlightRes.getStatus()).isEqualTo(401);
            assertThat(inFlightReq.getSession(false)).isNull();
            assertThat(inFlightRes.getHeaders("Set-Cookie")).isEmpty();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Concurrent account switch in the same session prevents stale role refresh from overwriting the new user")
    void concurrentAccountSwitchDuringRoleRefreshNeverOverwritesNewAccountSession() throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        FilterChainProxy dbBackedChain = buildChainWithUserRepository(userRepository);

        LocalAccount userA = new LocalAccount(505L, "user.a@clinicgrid.tech");
        var principalA = new LocalAccount.PasswordPrincipal(userA, "", Role.PATIENT);
        var authA = UsernamePasswordAuthenticationToken.authenticated(principalA, null, principalA.getAuthorities());

        LocalAccount userB = new LocalAccount(506L, "user.b@clinicgrid.tech");
        var principalB = new LocalAccount.PasswordPrincipal(userB, "", Role.PATIENT);
        var authB = UsernamePasswordAuthenticationToken.authenticated(principalB, null, principalB.getAuthorities());

        MockHttpSession sharedSession = new MockHttpSession();
        sharedSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(authA));

        User promotedA = new User();
        promotedA.setId(505L);
        promotedA.setEmail("user.a@clinicgrid.tech");
        promotedA.setPassword("$2a$10$hash");
        promotedA.setRole(Role.DOCTOR);

        CountDownLatch enteredDbSync = new CountDownLatch(1);
        CountDownLatch allowDbSyncFinish = new CountDownLatch(1);
        when(userRepository.findById(505L)).thenAnswer(invocation -> {
            enteredDbSync.countDown();
            assertThat(allowDbSyncFinish.await(5, TimeUnit.SECONDS)).isTrue();
            return Optional.of(promotedA);
        });

        var executor = Executors.newSingleThreadExecutor();
        try {
            MockHttpServletRequest reqA = new MockHttpServletRequest("GET", "/api/doctors/me");
            reqA.setSession(sharedSession);
            MockHttpServletResponse resA = new MockHttpServletResponse();
            AtomicBoolean handlerCalled = new AtomicBoolean(false);

            var future = executor.submit(() -> {
                dbBackedChain.doFilter(reqA, resA, (req, res) -> handlerCalled.set(true));
                return null;
            });

            try {
                assertThat(enteredDbSync.await(5, TimeUnit.SECONDS)).isTrue();
                // Simulate concurrent login in Tab 2 replacing session ID & principal with User B
                sharedSession.changeSessionId();
                sharedSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                        new SecurityContextImpl(authB));
            } finally {
                allowDbSyncFinish.countDown();
            }
            future.get(5, TimeUnit.SECONDS);

            assertThat(handlerCalled.get()).isFalse();
            assertThat(resA.getStatus()).isEqualTo(401);
            var stored = (org.springframework.security.core.context.SecurityContext)
                    sharedSession.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            assertThat(stored.getAuthentication().getPrincipal()).isEqualTo(principalB);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Concurrent session invalidation between getSession and getSessionMutex returns cleanly without 500")
    void concurrentInvalidationBeforeMutexLookupReturnsSafelyWithoutServerError() throws Exception {
        LocalAccount account = new LocalAccount(606L, "mutex.race@clinicgrid.tech");
        var principal = new LocalAccount.PasswordPrincipal(account, "", Role.DOCTOR);
        var auth = UsernamePasswordAuthenticationToken.authenticated(
                principal, null, principal.getAuthorities());
        MockHttpSession session = new MockHttpSession();
        String sessionId = session.getId();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(auth));
        session.invalidate();

        MockHttpServletRequest baseRequest = new MockHttpServletRequest("GET", "/api/doctors/me");
        HttpServletRequest invalidatedAfterLookup = new jakarta.servlet.http.HttpServletRequestWrapper(baseRequest) {
            @Override
            public HttpSession getSession(boolean create) {
                return create ? super.getSession(true) : session;
            }

            @Override
            public HttpSession getSession() {
                return session;
            }
        };
        SecurityContextHolder.getContext().setAuthentication(auth);

        SecurityConfig.clearOwnedSession(invalidatedAfterLookup, sessionId, 606L, true);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        // Also verify DB-sync filter handles concurrent invalidation right at WebUtils.getSessionMutex without 500
        AtomicBoolean simulateRaceOnMutexLookup = new AtomicBoolean(false);
        MockHttpSession liveSession = new MockHttpSession() {
            @Override
            public Object getAttribute(String name) {
                if (org.springframework.web.util.WebUtils.SESSION_MUTEX_ATTRIBUTE.equals(name)
                        && simulateRaceOnMutexLookup.compareAndSet(true, false)) {
                    invalidate();
                }
                return super.getAttribute(name);
            }
        };
        liveSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(auth));
        MockHttpServletRequest raceRequest = new MockHttpServletRequest("GET", "/api/doctors/me");
        raceRequest.setSession(liveSession);

        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.findById(606L)).thenAnswer(inv -> {
            simulateRaceOnMutexLookup.set(true);
            return Optional.empty();
        });
        FilterChainProxy dbBackedChain = buildChainWithUserRepository(userRepository);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean handlerCalled = new AtomicBoolean(false);
        try {
            dbBackedChain.doFilter(raceRequest, response, (req, res) -> handlerCalled.set(true));
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(handlerCalled.get()).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);

        // Also cover role-changed sync path (SecurityConfig.saveContext / WebUtils.getSessionMutex)
        AtomicBoolean roleSyncRace = new AtomicBoolean(false);
        MockHttpSession roleSyncSession = new MockHttpSession() {
            @Override
            public Object getAttribute(String name) {
                if (org.springframework.web.util.WebUtils.SESSION_MUTEX_ATTRIBUTE.equals(name)
                        && roleSyncRace.compareAndSet(true, false)) {
                    invalidate();
                }
                return super.getAttribute(name);
            }
        };
        var patientAuth = UsernamePasswordAuthenticationToken.authenticated(
                new LocalAccount.PasswordPrincipal(account, "", Role.PATIENT),
                null,
                List.of(new SimpleGrantedAuthority("ROLE_PATIENT")));
        roleSyncSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(patientAuth));
        MockHttpServletRequest roleSyncReq = new MockHttpServletRequest("GET", "/api/doctors/me");
        roleSyncReq.setSession(roleSyncSession);
        User updatedRoleUser = new User();
        updatedRoleUser.setId(606L);
        updatedRoleUser.setEmail("mutex.race@clinicgrid.tech");
        updatedRoleUser.setPassword("$2a$10$hash");
        updatedRoleUser.setRole(Role.DOCTOR);
        when(userRepository.findById(606L)).thenAnswer(inv -> {
            roleSyncRace.set(true);
            return Optional.of(updatedRoleUser);
        });
        MockHttpServletResponse roleSyncRes = new MockHttpServletResponse();
        AtomicBoolean roleSyncHandlerCalled = new AtomicBoolean(false);
        try {
            dbBackedChain.doFilter(roleSyncReq, roleSyncRes, (req, res) -> roleSyncHandlerCalled.set(true));
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(roleSyncHandlerCalled.get()).isFalse();
        assertThat(roleSyncRes.getStatus()).isEqualTo(401);
    }

    private FilterChainProxy buildChainWithUserRepository(UserRepository userRepository) throws Exception {
        return buildChainWithUserRepository(userRepository, null);
    }

    private FilterChainProxy buildChainWithUserRepository(
            UserRepository userRepository,
            com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry revocationRegistry) throws Exception {
        SecurityConfig securityConfig = new SecurityConfig();
        ClientRegistration google = CommonOAuth2Provider.GOOGLE.getBuilder("google")
                .clientId("test-client-id-12345.apps.googleusercontent.com")
                .clientSecret("test-client-secret-xyz")
                .build();
        @SuppressWarnings("unchecked")
        ObjectProvider<ClientRegistrationRepository> clientProvider = mock(ObjectProvider.class);
        when(clientProvider.getIfAvailable()).thenReturn(new InMemoryClientRegistrationRepository(google));
        @SuppressWarnings("unchecked")
        ObjectProvider<UserRepository> userRepoProvider = mock(ObjectProvider.class);
        org.mockito.Mockito.lenient().when(userRepoProvider.getIfAvailable()).thenReturn(userRepository);
        @SuppressWarnings("unchecked")
        ObjectProvider<com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry> revocationProvider =
                mock(ObjectProvider.class);
        when(revocationProvider.getIfAvailable()).thenReturn(revocationRegistry);

        AuthenticationManagerBuilder authBuilder = mock(AuthenticationManagerBuilder.class);
        AuthenticationManager localAuthManager = mock(AuthenticationManager.class);
        when(authBuilder.build()).thenReturn(localAuthManager);

        StaticApplicationContext context = new StaticApplicationContext();
        context.registerBean(PathPatternRequestMatcher.Builder.class, PathPatternRequestMatcher::withDefaults);
        context.refresh();

        Map<Class<?>, Object> sharedObjects = new java.util.HashMap<>();
        sharedObjects.put(AuthenticationManagerBuilder.class, authBuilder);
        sharedObjects.put(AuthenticationManager.class, localAuthManager);
        sharedObjects.put(ApplicationContext.class, context);
        sharedObjects.put(PathPatternRequestMatcher.Builder.class, PathPatternRequestMatcher.withDefaults());

        org.springframework.security.config.ObjectPostProcessor<Object> postProcessor =
                new org.springframework.security.config.ObjectPostProcessor<>() {
                    @Override
                    public <O> O postProcess(O object) {
                        return object;
                    }
                };
        HttpSecurity http = new HttpSecurity(postProcessor, authBuilder, sharedObjects);
        CorsConfigurationSource corsSource = securityConfig.corsConfigurationSource(FRONTEND_URL, "", true);

        SecurityFilterChain chain = securityConfig.securityFilterChain(
                http,
                securityConfig.securityContextRepository(),
                new HttpSessionCsrfTokenRepository(),
                customOidcUserService,
                corsSource,
                clientProvider,
                userRepoProvider,
                revocationProvider,
                FRONTEND_URL
        );
        return new FilterChainProxy(chain);
    }

    @Test
    @DisplayName("HEAD requests on role-restricted GET endpoints enforce the exact same authorization rules")
    void headRequestsMatchGetAuthorizationParityAcrossRestrictedRoutes() throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        FilterChainProxy chain = buildChainWithUserRepository(userRepository);

        LocalAccount patientAccount = new LocalAccount(707L, "patient.head@clinicgrid.tech");
        var patientPrincipal = new LocalAccount.PasswordPrincipal(patientAccount, "", Role.PATIENT);
        var patientAuth = UsernamePasswordAuthenticationToken.authenticated(
                patientPrincipal, null, patientPrincipal.getAuthorities());
        User patientUser = new User();
        patientUser.setId(707L);
        patientUser.setEmail("patient.head@clinicgrid.tech");
        patientUser.setPassword("$2a$10$hash");
        patientUser.setRole(Role.PATIENT);
        when(userRepository.findById(707L)).thenReturn(Optional.of(patientUser));

        for (String path : List.of(
                "/api/doctors/me",
                "/api/doctors/1/locations",
                "/api/doctors/1/verification",
                "/api/doctors/1/verification/documents/1",
                "/api/doctors/1/verification/documents",
                "/api/doctor-applications/pending",
                "/api/doctor-applications/1",
                "/api/admin/audit-logs",
                "/api/doctor-availability",
                "/api/appointment-slots/1")) {
            MockHttpSession patientSession = new MockHttpSession();
            patientSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                    new SecurityContextImpl(patientAuth));

            MockHttpServletRequest anonReq = new MockHttpServletRequest("HEAD", path);
            MockHttpServletResponse anonRes = new MockHttpServletResponse();
            AtomicBoolean called = new AtomicBoolean(false);
            try {
                chain.doFilter(anonReq, anonRes, (req, res) -> called.set(true));
            } finally {
                SecurityContextHolder.clearContext();
            }
            assertThat(called.get()).isFalse();
            assertThat(anonRes.getStatus()).as("Anonymous HEAD " + path).isEqualTo(401);

            MockHttpServletRequest patReq = new MockHttpServletRequest("HEAD", path);
            patReq.setSession(patientSession);
            MockHttpServletResponse patRes = new MockHttpServletResponse();
            called.set(false);
            try {
                chain.doFilter(patReq, patRes, (req, res) -> called.set(true));
            } finally {
                SecurityContextHolder.clearContext();
            }
            assertThat(called.get()).isFalse();
            assertThat(patRes.getStatus()).as("Patient HEAD " + path).isEqualTo(403);
        }
    }

    @Test
    @DisplayName("Revoking password invalidates other PasswordPrincipal sessions while keeping GooglePrincipal active")
    void revokingPasswordInvalidatesExistingPasswordSessionsWhileKeepingGoogleSession() throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        var revocationRegistry = new com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry();
        FilterChainProxy chain = buildChainWithUserRepository(userRepository, revocationRegistry);

        LocalAccount account = new LocalAccount(808L, "linked.user@clinicgrid.tech");
        var passwordPrincipal = new LocalAccount.PasswordPrincipal(account, "", Role.PATIENT);
        var passwordAuth = UsernamePasswordAuthenticationToken.authenticated(
                passwordPrincipal, null, passwordPrincipal.getAuthorities());
        MockHttpSession passwordSession = new MockHttpSession();
        String pwSessionId = passwordSession.getId();
        passwordSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(passwordAuth));

        LocalAccount.GooglePrincipal googlePrincipal = createOidcPrincipal(Role.PATIENT, 808L, "linked.user@clinicgrid.tech");
        OAuth2AuthenticationToken googleAuth = new OAuth2AuthenticationToken(
                googlePrincipal, googlePrincipal.getAuthorities(), "google");
        MockHttpSession googleSession = new MockHttpSession();
        googleSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(googleAuth));

        User revokedPasswordUser = new User();
        revokedPasswordUser.setId(808L);
        revokedPasswordUser.setEmail("linked.user@clinicgrid.tech");
        revokedPasswordUser.setGoogleId("google-sub-808");
        revokedPasswordUser.setPassword(null);
        revokedPasswordUser.setRole(Role.PATIENT);
        when(userRepository.findById(808L)).thenReturn(Optional.of(revokedPasswordUser));

        MockHttpServletRequest pwReq = new MockHttpServletRequest("GET", "/api/appointments");
        pwReq.setSession(passwordSession);
        MockHttpServletResponse pwRes = new MockHttpServletResponse();
        AtomicBoolean pwCalled = new AtomicBoolean(false);
        try {
            chain.doFilter(pwReq, pwRes, (req, res) -> pwCalled.set(true));
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(pwCalled.get()).isFalse();
        assertThat(pwRes.getStatus()).isEqualTo(401);
        assertThat(passwordSession.isInvalid()).isTrue();
        assertThat(revocationRegistry.isSessionRevoked(pwSessionId)).isTrue();

        MockHttpServletRequest googleReq = new MockHttpServletRequest("GET", "/api/appointments");
        googleReq.setSession(googleSession);
        MockHttpServletResponse googleRes = new MockHttpServletResponse();
        AtomicBoolean googleCalled = new AtomicBoolean(false);
        try {
            chain.doFilter(googleReq, googleRes, (req, res) -> googleCalled.set(true));
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(googleCalled.get()).isTrue();
        assertThat(googleRes.getStatus()).isEqualTo(200);
        assertThat(googleSession.isInvalid()).isFalse();
    }

    @Test
    @DisplayName("OAuth2 session fixation aborts when pre-session disappears or was revoked during logout")
    void sessionFixationRejectsInvalidatedOrRevokedPreSessionWhenSessionDisappears() throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        var revocationRegistry = new com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry();
        FilterChainProxy chain = buildChainWithUserRepository(userRepository, revocationRegistry);

        OAuth2LoginAuthenticationFilter loginFilter = chain.getFilters("/login/oauth2/code/google").stream()
                .filter(f -> f instanceof OAuth2LoginAuthenticationFilter)
                .map(f -> (OAuth2LoginAuthenticationFilter) f)
                .findFirst()
                .orElseThrow();
        var sessionStrategy = (org.springframework.security.web.authentication.session.SessionAuthenticationStrategy)
                ReflectionTestUtils.getField(loginFilter, "sessionStrategy");
        assertThat(sessionStrategy).isNotNull();

        LocalAccount.GooglePrincipal googlePrincipal = createOidcPrincipal(Role.PATIENT, 909L, "oauth@clinicgrid.tech");
        OAuth2AuthenticationToken googleAuth = new OAuth2AuthenticationToken(
                googlePrincipal, googlePrincipal.getAuthorities(), "google");

        MockHttpServletRequest disappearedReq = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        disappearedReq.setAttribute(SecurityConfig.ACTIVE_SESSION_ID_ATTR, "session-lost-mid-request");
        MockHttpServletResponse disappearedRes = new MockHttpServletResponse();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> sessionStrategy.onAuthentication(googleAuth, disappearedReq, disappearedRes))
                .isInstanceOf(org.springframework.security.web.authentication.session.SessionAuthenticationException.class);
        assertThat(disappearedReq.getSession(false)).isNull();

        revocationRegistry.markSessionRevoked("session-revoked-before-fixation");
        MockHttpServletRequest revokedReq = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        revokedReq.setRequestedSessionId("session-revoked-before-fixation");
        MockHttpServletResponse revokedRes = new MockHttpServletResponse();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> sessionStrategy.onAuthentication(googleAuth, revokedReq, revokedRes))
                .isInstanceOf(org.springframework.security.web.authentication.session.SessionAuthenticationException.class);
        assertThat(revokedReq.getSession(false)).isNull();

        HttpServletRequest disappearingPreRequest = mock(HttpServletRequest.class);
        MockHttpSession disappearingSession = new MockHttpSession();
        when(disappearingPreRequest.getSession(false)).thenReturn(disappearingSession).thenReturn(null);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> sessionStrategy.onAuthentication(googleAuth, disappearingPreRequest, disappearedRes))
                .isInstanceOf(org.springframework.security.web.authentication.session.SessionAuthenticationException.class);

        MockHttpSession rotatedPreSession = new MockHttpSession();
        MockHttpServletRequest rotatedBeforeLookupReq = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        rotatedBeforeLookupReq.setAttribute(SecurityConfig.ACTIVE_SESSION_ID_ATTR, "session-started-before-rotation");
        rotatedBeforeLookupReq.setSession(rotatedPreSession);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> sessionStrategy.onAuthentication(googleAuth, rotatedBeforeLookupReq, disappearedRes))
                .isInstanceOf(org.springframework.security.web.authentication.session.SessionAuthenticationException.class);
        assertThat(rotatedBeforeLookupReq.getSession(false).getId()).isEqualTo(rotatedPreSession.getId());

        MockHttpSession oauthSession = new MockHttpSession();
        String oauthSessionId = oauthSession.getId();
        MockHttpServletRequest callbackPreFilterReq = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        callbackPreFilterReq.setSession(oauthSession);
        MockHttpServletResponse callbackPreFilterRes = new MockHttpServletResponse();
        try {
            chain.doFilter(callbackPreFilterReq, callbackPreFilterRes, new MockFilterChain());
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(callbackPreFilterReq.getAttribute(SecurityConfig.ACTIVE_SESSION_ID_ATTR)).isEqualTo(oauthSessionId);
    }
}
