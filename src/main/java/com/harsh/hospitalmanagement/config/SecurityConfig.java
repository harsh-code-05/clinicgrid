package com.harsh.hospitalmanagement.config;

import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.service.CustomOidcUserService;
import com.harsh.hospitalmanagement.service.CustomUserDetailsService;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.security.LoginRateLimiter;
import com.harsh.hospitalmanagement.security.OAuth2AuthenticationSuccessHandler;
import com.harsh.hospitalmanagement.security.RedirectValidationUtils;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import com.harsh.hospitalmanagement.security.StateBoundAuthorizationRequestRepository;
import com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.authentication.logout.LogoutFilter;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.authentication.session.CompositeSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationException;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.WebUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

@Configuration
public class SecurityConfig {

    public static final String ACTIVE_SESSION_ID_ATTR = SecurityConfig.class.getName() + ".ACTIVE_SESSION_ID";
    public static final String ACTIVE_SESSION_STORED_PRINCIPAL_ATTR =
            SecurityConfig.class.getName() + ".ACTIVE_SESSION_STORED_PRINCIPAL";
    public static final String ACTIVE_SESSION_REVOCATION_REGISTRY_ATTR =
            SecurityConfig.class.getName() + ".ACTIVE_SESSION_REVOCATION_REGISTRY";

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public DaoAuthenticationProvider authenticationProvider(
            CustomUserDetailsService userDetailsService,
            PasswordEncoder passwordEncoder) {

        DaoAuthenticationProvider provider =
                new DaoAuthenticationProvider(userDetailsService);

        provider.setPasswordEncoder(passwordEncoder);

        return provider;
    }
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository() {
            @Override
            public void saveContext(SecurityContext context, HttpServletRequest request, HttpServletResponse response) {
                HttpSession session = request != null ? request.getSession(false) : null;
                if (session == null) {
                    super.saveContext(context, request, response);
                    return;
                }
                try {
                    synchronized (WebUtils.getSessionMutex(session)) {
                        super.saveContext(context, request, response);
                    }
                } catch (IllegalStateException invalidated) {
                    // Session invalidated concurrently before or during context save.
                }
            }
        };
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public CsrfTokenRepository csrfTokenRepository() {
        return new HttpSessionCsrfTokenRepository();
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public SessionAuthenticationStrategy passwordSessionStrategy(CsrfTokenRepository csrfTokens) {
        return new CompositeSessionAuthenticationStrategy(List.of(
                new ChangeSessionIdAuthenticationStrategy(), new CsrfAuthenticationStrategy(csrfTokens)));
    }

    @Bean
    public LoginRateLimiter loginRateLimiter() {
        return new LoginRateLimiter();
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public AuthenticationManager authenticationManager(
            AuthenticationConfiguration configuration) throws Exception {

        return configuration.getAuthenticationManager();
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public CorsConfigurationSource corsConfigurationSource(
            @Value("${app.frontend.url:http://localhost:5173/}") String frontendUrl,
            @Value("${app.cors.allowed-origins:}") String additionalOrigins,
            @Value("${app.cors.allow-localhost:true}") boolean allowLocalhost) {

        CorsConfiguration configuration = new CorsConfiguration();
        Set<String> origins = new LinkedHashSet<>();

        String normalizedFrontend = frontendUrl != null ? frontendUrl.replaceAll("/+$", "").trim() : "";
        if (!normalizedFrontend.isEmpty()) {
            origins.add(normalizedFrontend);
        }
        if (allowLocalhost) {
            origins.add("http://localhost:5173");
            origins.add("http://127.0.0.1:5173");
        }

        if (additionalOrigins != null && !additionalOrigins.isBlank()) {
            for (String origin : additionalOrigins.split(",")) {
                String trimmed = origin.replaceAll("/+$", "").trim();
                if (!trimmed.isEmpty() && !"*".equals(trimmed)) {
                    origins.add(trimmed);
                }
            }
        }

        configuration.setAllowedOrigins(new ArrayList<>(origins));
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD"));
        configuration.setAllowedHeaders(List.of(
                "Authorization",
                "Content-Type",
                "X-CSRF-TOKEN",
                "Accept",
                "Origin",
                "X-Requested-With"
        ));
        configuration.setExposedHeaders(List.of(
                "X-CSRF-TOKEN",
                "Content-Disposition",
                "X-HMS-Scheduling-Zone"
        ));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            SecurityContextRepository securityContextRepository,
            CsrfTokenRepository csrfTokens,
            CustomOidcUserService customOidcUserService,
            CorsConfigurationSource corsConfigurationSource,
            ObjectProvider<ClientRegistrationRepository> clientRegistrationRepositoryProvider,
            @Value("${app.frontend.url:http://localhost:5173/}") String frontendUrl)
            throws Exception {
        return securityFilterChain(http, securityContextRepository, csrfTokens, customOidcUserService,
                corsConfigurationSource, clientRegistrationRepositoryProvider, null, null, frontendUrl);
    }

    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            SecurityContextRepository securityContextRepository,
            CsrfTokenRepository csrfTokens,
            CustomOidcUserService customOidcUserService,
            CorsConfigurationSource corsConfigurationSource,
            ObjectProvider<ClientRegistrationRepository> clientRegistrationRepositoryProvider,
            ObjectProvider<UserRepository> userRepositoryProvider,
            @Value("${app.frontend.url:http://localhost:5173/}") String frontendUrl)
            throws Exception {
        return securityFilterChain(http, securityContextRepository, csrfTokens, customOidcUserService,
                corsConfigurationSource, clientRegistrationRepositoryProvider, userRepositoryProvider, null, frontendUrl);
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            SecurityContextRepository securityContextRepository,
            CsrfTokenRepository csrfTokens,
            CustomOidcUserService customOidcUserService,
            CorsConfigurationSource corsConfigurationSource,
            ObjectProvider<ClientRegistrationRepository> clientRegistrationRepositoryProvider,
            ObjectProvider<UserRepository> userRepositoryProvider,
            ObjectProvider<HttpSessionRevocationRegistry> revocationRegistryProvider,
            @Value("${app.frontend.url:http://localhost:5173/}") String frontendUrl)
            throws Exception {

        ClientRegistrationRepository clientRegistrationRepository = clientRegistrationRepositoryProvider.getIfAvailable();
        HttpSessionRevocationRegistry revocationRegistry =
                revocationRegistryProvider != null ? revocationRegistryProvider.getIfAvailable() : null;
        String targetUrl = frontendUrl.endsWith("/") ? frontendUrl : frontendUrl + "/";
        var apiRequests = PathPatternRequestMatcher.withDefaults().matcher("/api/**");
        var browserLogin = new LoginUrlAuthenticationEntryPoint(targetUrl + "login");
        var browserAccessDenied = new AccessDeniedHandlerImpl();
        var browserRequestCache = new HttpSessionRequestCache();
        browserRequestCache.setRequestMatcher(request ->
                HttpMethod.GET.matches(request.getMethod()) && !apiRequests.matches(request));

        http
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .requestCache(cache -> cache.requestCache(browserRequestCache))
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, failure) -> {
                    if (apiRequests.matches(request)) {
                        response.setStatus(HttpStatus.UNAUTHORIZED.value());
                        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                        SensitiveResponseHeaders.apply(response);
                        response.getWriter().write("{\"message\":\"Not authenticated\"}");
                    } else {
                        browserLogin.commence(request, response, failure);
                    }
                }).accessDeniedHandler((request, response, failure) -> {
                    if (apiRequests.matches(request)) {
                        // sendError would redispatch to the protected /error route and redirect anonymous API callers.
                        response.setStatus(HttpStatus.FORBIDDEN.value());
                        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                        SensitiveResponseHeaders.apply(response);
                        response.getWriter().write("{\"status\":403,\"message\":\"Access denied\"}");
                    } else {
                        browserAccessDenied.handle(request, response, failure);
                    }
                }))
                .csrf(csrf -> csrf
                        .ignoringRequestMatchers("/ws/**")
                        .csrfTokenRepository(csrfTokens)
                        .csrfTokenRequestHandler(headerOnlyMultipartCsrfHandler()))
                .logout(logout -> logout
                        .logoutRequestMatcher(PathPatternRequestMatcher.withDefaults()
                                .matcher(HttpMethod.POST, "/api/auth/logout"))
                        .deleteCookies("JSESSIONID")
                        .addLogoutHandler((req, res, auth) -> {
                            HttpSession session = req != null ? req.getSession(false) : null;
                            if (revocationRegistry != null && session != null) {
                                revocationRegistry.markSessionRevoked(session.getId());
                            }
                        })
                        .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)))
                .addFilterAfter(new OncePerRequestFilter() {
                    @Override
                    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                                    FilterChain chain) throws ServletException, IOException {
                        HttpSession initialSession = request.getSession(false);
                        String initialSessionId = initialSession != null ? initialSession.getId() : null;
                        boolean hadStoredPrincipal = hasStoredLocalPrincipal(initialSession);
                        if (initialSessionId != null) {
                            request.setAttribute(ACTIVE_SESSION_ID_ATTR, initialSessionId);
                            request.setAttribute(ACTIVE_SESSION_STORED_PRINCIPAL_ATTR, hadStoredPrincipal);
                        }
                        if (revocationRegistry != null) {
                            request.setAttribute(ACTIVE_SESSION_REVOCATION_REGISTRY_ATTR, revocationRegistry);
                            if (initialSessionId != null && revocationRegistry.isSessionRevoked(initialSessionId)) {
                                clearSessionIfIdMatches(request, initialSessionId, revocationRegistry);
                                chain.doFilter(request, response);
                                return;
                            }
                        }
                        chain.doFilter(request, response);
                    }
                }, LogoutFilter.class)
                .addFilterBefore(new OncePerRequestFilter() {
                    @Override
                    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                                    FilterChain chain) throws ServletException, IOException {
                        String initialSessionId = request.getAttribute(ACTIVE_SESSION_ID_ATTR) instanceof String existingId
                                ? existingId : null;
                        boolean hadStoredPrincipal = request.getAttribute(ACTIVE_SESSION_STORED_PRINCIPAL_ATTR) instanceof Boolean stored
                                && stored;
                        if (initialSessionId == null) {
                            HttpSession initialSession = request.getSession(false);
                            initialSessionId = initialSession != null ? initialSession.getId() : null;
                            hadStoredPrincipal = hasStoredLocalPrincipal(initialSession);
                            if (initialSessionId != null) {
                                request.setAttribute(ACTIVE_SESSION_ID_ATTR, initialSessionId);
                                request.setAttribute(ACTIVE_SESSION_STORED_PRINCIPAL_ATTR, hadStoredPrincipal);
                            }
                        }
                        if (revocationRegistry != null) {
                            request.setAttribute(ACTIVE_SESSION_REVOCATION_REGISTRY_ATTR, revocationRegistry);
                            if (initialSessionId != null && revocationRegistry.isSessionRevoked(initialSessionId)) {
                                clearSessionIfIdMatches(request, initialSessionId, revocationRegistry);
                                chain.doFilter(request, response);
                                return;
                            }
                        }
                        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
                        if (authentication != null && authentication.isAuthenticated()) {
                            // Invalidate sessions from before local-ID principals were introduced.
                            if (!(authentication.getPrincipal() instanceof LocalAccount.Principal principal)) {
                                clearSession(request, revocationRegistry);
                            } else {
                                UserRepository userRepository = userRepositoryProvider != null
                                        ? userRepositoryProvider.getIfAvailable() : null;
                                if (userRepository != null) {
                                    synchronizeSessionWithDatabase(
                                            request, response, authentication, principal, userRepository,
                                            securityContextRepository, initialSessionId, hadStoredPrincipal,
                                            revocationRegistry);
                                }
                            }
                        }
                        chain.doFilter(request, response);
                    }
                }, AnonymousAuthenticationFilter.class)

                .sessionManagement(session -> session
                        .sessionAuthenticationStrategy(
                                sessionFixationWithRevocation(csrfTokens, revocationRegistry)))
                .securityContext(securityContext ->
                        securityContext
                                .securityContextRepository(
                                        securityContextRepository));

        if (clientRegistrationRepository != null) {
            var oauth2SuccessHandler = new OAuth2AuthenticationSuccessHandler(targetUrl, browserRequestCache);
            var authorizationRequestRepository = new StateBoundAuthorizationRequestRepository();
            http.oauth2Login(oauth2 ->
                    oauth2
                            .clientRegistrationRepository(clientRegistrationRepository)
                            .loginPage(targetUrl + "login")
                            .authorizationEndpoint(authorization ->
                                    authorization.authorizationRequestRepository(authorizationRequestRepository))
                            .userInfoEndpoint(userInfo ->
                                    userInfo
                                            .oidcUserService(
                                                    customOidcUserService))
                            .successHandler(oauth2SuccessHandler)
                            .failureHandler((req, res, exc) -> {
                                StateBoundAuthorizationRequestRepository.clearRedirectForState(req);
                                SensitiveResponseHeaders.apply(res);
                                res.sendRedirect(targetUrl + "login?error=google");
                            }));

            http.addFilterBefore(new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                                FilterChain filterChain) throws ServletException, IOException {
                    if (request.getRequestURI() != null && request.getRequestURI().startsWith("/oauth2/authorization/")) {
                        browserRequestCache.removeRequest(request, response);
                    }
                    filterChain.doFilter(request, response);
                }
            }, OAuth2AuthorizationRequestRedirectFilter.class);
        }

        http.authorizeHttpRequests(auth -> auth

                        .requestMatchers(
                                "/oauth2/**",
                                "/login/**"
                        ).permitAll()
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/users",
                                "/api/patients/register",
                                "/api/doctors/register"
                        ).permitAll()

                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/auth/login",
                                "/api/auth/register",
                                "/api/auth/register/**"
                        ).permitAll()

                        .requestMatchers(
                                getAndHead("/api/auth/me", "/api/auth/csrf")
                        ).permitAll()

                        .requestMatchers(
                                getAndHead("/api/health")
                        ).permitAll()

                        .requestMatchers("/logout", "/api/auth/logout").denyAll()

                        .requestMatchers(
                                getAndHead("/api/specializations")
                        ).permitAll()

                        .requestMatchers(getAndHead("/api/v2/discovery/**")).permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v2/discovery/locations/resolve",
                                "/api/v2/discovery/locations/nearby").permitAll()

                        // Doctor application: public registration (unauthenticated)
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/doctor-applications/register"
                        ).permitAll()

                        // Doctor application: admin-only review endpoints
                        .requestMatchers(
                                getAndHead("/api/doctor-applications/pending")
                        ).hasRole("ADMIN")

                        // Doctor application: authenticated applicant routes (must be before /* wildcard)
                        .requestMatchers(
                                getAndHead("/api/doctor-applications/me")
                        ).authenticated()

                        .requestMatchers(
                                getAndHead("/api/doctor-applications/*")
                        ).hasRole("ADMIN")

                        .requestMatchers(
                                HttpMethod.PATCH,
                                "/api/doctor-applications/*/approve"
                        ).hasRole("ADMIN")

                        .requestMatchers(
                                HttpMethod.PATCH,
                                "/api/doctor-applications/*/reject"
                        ).hasRole("ADMIN")

                        // Doctor application: authenticated applicant POST apply
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/doctor-applications/apply"
                        ).authenticated()

                        .requestMatchers(
                                "/api/admin/**"
                        ).hasRole("ADMIN")

                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/specializations/**"
                        ).hasRole("ADMIN")

                        .requestMatchers(
                                getAndHead("/api/doctors/me")
                        ).hasRole("DOCTOR")

                        .requestMatchers(
                                "/api/doctors/*/locations",
                                "/api/doctors/*/locations/*",
                                "/api/doctors/*/video-fee",
                                "/api/doctors/*/practice-district"
                        ).hasAnyRole("DOCTOR", "ADMIN")

                        .requestMatchers("/api/doctors/*/verification").hasAnyRole("DOCTOR", "ADMIN")

                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/doctors/*/verification/credentials",
                                "/api/doctors/*/verification/submit"
                        ).hasRole("DOCTOR")

                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/doctors/*/verification/review",
                                "/api/doctors/*/verification/approve",
                                "/api/doctors/*/verification/reject"
                        ).hasRole("ADMIN")

                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/doctors/*/verification/documents/*"
                        ).hasRole("DOCTOR")

                        .requestMatchers(
                                HttpMethod.DELETE,
                                "/api/doctors/*/verification/documents/*"
                        ).hasRole("DOCTOR")

                        .requestMatchers(
                                getAndHead("/api/doctors/*/verification/documents/*")
                        ).hasRole("ADMIN")

                        .requestMatchers(
                                getAndHead(
                                        "/api/doctors/*/verification/documents",
                                        "/api/doctors/*/verification/documents/*/history")
                        ).hasAnyRole("DOCTOR", "ADMIN")

                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/doctors/**"
                        ).hasRole("ADMIN")

                        .requestMatchers(
                                HttpMethod.PUT,
                                "/api/doctors/**"
                        ).hasRole("ADMIN")

                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/patients/me"
                        ).hasRole("PATIENT")

                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/patients/**"
                        ).hasRole("ADMIN")

                        .requestMatchers(
                                getAndHead(
                                        "/api/doctor-availability",
                                        "/api/doctor-availability/**")
                        ).hasAnyRole("DOCTOR", "ADMIN")

                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/doctor-availability/**"
                        ).hasAnyRole("DOCTOR", "ADMIN")

                        .requestMatchers(
                                HttpMethod.PUT,
                                "/api/doctor-availability/**"
                        ).hasAnyRole("DOCTOR", "ADMIN")

                        .requestMatchers(
                                getAndHead(
                                        "/api/appointment-slots/available",
                                        "/api/appointment-slots/offers")
                        ).authenticated()

                        .requestMatchers(
                                getAndHead("/api/appointment-slots/*")
                        ).hasAnyRole("DOCTOR", "ADMIN")

                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/appointment-slots/**"
                        ).hasAnyRole("DOCTOR", "ADMIN")

                        .requestMatchers(
                                HttpMethod.PATCH,
                                "/api/appointment-slots/*/unblock"
                        ).hasRole("ADMIN")

                        .requestMatchers(HttpMethod.PATCH, "/api/appointments/*/cancel")
                        .hasAnyRole("PATIENT", "DOCTOR", "ADMIN")

                        .requestMatchers(HttpMethod.PATCH, "/api/appointments/*/complete")
                        .hasAnyRole("DOCTOR", "ADMIN")


                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/appointments/**", "/api/v2/appointments"
                        ).hasRole("PATIENT")

                        .requestMatchers(getAndHead(
                                "/api/appointments/video-status",
                                "/api/appointments/video-consultation/status"))
                        .hasAnyRole("DOCTOR", "PATIENT", "ADMIN")

                        .requestMatchers(getAndHead("/api/appointments/*/video-room"))
                        .hasAnyRole("DOCTOR", "PATIENT")

                        .requestMatchers("/ws/**").authenticated()

                        .requestMatchers("/api/patient/assistant/**").hasRole("PATIENT")
                        .requestMatchers("/api/patient/bills/**").hasRole("PATIENT")

                        .requestMatchers("/api/**").authenticated()

                        .anyRequest().authenticated()
                );

        return http.build();
    }

    private static CsrfTokenRequestHandler headerOnlyMultipartCsrfHandler() {
        var delegate = new XorCsrfTokenRequestAttributeHandler();
        return new CsrfTokenRequestHandler() {
            @Override
            public void handle(HttpServletRequest request, HttpServletResponse response, Supplier<CsrfToken> csrfToken) {
                delegate.handle(request, response, csrfToken);
            }

            @Override
            public String resolveCsrfTokenValue(HttpServletRequest request, CsrfToken csrfToken) {
                if (isMultipartRequest(request)) {
                    // Reject parameter-only CSRF tokens on multipart uploads so Tomcat never calls parseParts() inside CsrfFilter.
                    return delegate.resolveCsrfTokenValue(new HeaderOnlyCsrfRequestWrapper(request), csrfToken);
                }
                return delegate.resolveCsrfTokenValue(request, csrfToken);
            }
        };
    }

    private static boolean isMultipartRequest(HttpServletRequest request) {
        String contentType = request.getContentType();
        return contentType != null && contentType.stripLeading().toLowerCase(Locale.ROOT).startsWith("multipart/");
    }

    private static final class HeaderOnlyCsrfRequestWrapper extends HttpServletRequestWrapper {

        private HeaderOnlyCsrfRequestWrapper(HttpServletRequest request) {
            super(request);
        }

        @Override
        public String getParameter(String name) {
            return null;
        }

        @Override
        public String[] getParameterValues(String name) {
            return null;
        }

        @Override
        public Enumeration<String> getParameterNames() {
            return Collections.emptyEnumeration();
        }

        @Override
        public Map<String, String[]> getParameterMap() {
            return Collections.emptyMap();
        }
    }

    private static SessionAuthenticationStrategy sessionFixationWithRevocation(
            CsrfTokenRepository csrfTokens,
            HttpSessionRevocationRegistry revocationRegistry) {
        SessionAuthenticationStrategy delegate = new CompositeSessionAuthenticationStrategy(List.of(
                new ChangeSessionIdAuthenticationStrategy(),
                new CsrfAuthenticationStrategy(csrfTokens)));
        if (revocationRegistry == null) {
            return delegate;
        }
        return (authentication, request, response) -> {
            String expectedInitialId = request != null
                    && request.getAttribute(ACTIVE_SESSION_ID_ATTR) instanceof String startedId
                    && !startedId.isBlank()
                    ? startedId : null;
            HttpSession preSession = request != null ? request.getSession(false) : null;
            if (preSession == null) {
                String requestedId = request != null ? request.getRequestedSessionId() : null;
                if (expectedInitialId != null
                        || (requestedId != null && !requestedId.isBlank()
                                && revocationRegistry.isSessionRevoked(requestedId))) {
                    throw new SessionAuthenticationException("Session was invalidated or revoked prior to authentication completion");
                }
                delegate.onAuthentication(authentication, request, response);
                return;
            }
            try {
                String capturedPreId = preSession.getId();
                if (expectedInitialId != null && !expectedInitialId.equals(capturedPreId)) {
                    throw new SessionAuthenticationException("Session changed prior to authentication completion");
                }
                synchronized (WebUtils.getSessionMutex(preSession)) {
                    HttpSession currentPre = request.getSession(false);
                    if (currentPre == null
                            || !capturedPreId.equals(currentPre.getId())
                            || (expectedInitialId != null && !expectedInitialId.equals(currentPre.getId()))
                            || revocationRegistry.isSessionRevoked(capturedPreId)) {
                        throw new SessionAuthenticationException("Session was invalidated or revoked prior to authentication completion");
                    }
                    delegate.onAuthentication(authentication, request, response);
                    HttpSession postSession = request.getSession(false);
                    if (capturedPreId != null
                            && (postSession == null || !capturedPreId.equals(postSession.getId()))) {
                        revocationRegistry.markSessionRevoked(capturedPreId);
                    }
                }
            } catch (IllegalStateException invalidated) {
                throw new SessionAuthenticationException("Session was invalidated during authentication");
            }
        };
    }

    private static RequestMatcher[] getAndHead(String... patterns) {
        var builder = PathPatternRequestMatcher.withDefaults();
        RequestMatcher[] matchers = new RequestMatcher[patterns.length * 2];
        for (int i = 0; i < patterns.length; i++) {
            matchers[i * 2] = builder.matcher(HttpMethod.GET, patterns[i]);
            matchers[i * 2 + 1] = builder.matcher(HttpMethod.HEAD, patterns[i]);
        }
        return matchers;
    }

    private static void synchronizeSessionWithDatabase(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication,
            LocalAccount.Principal principal,
            UserRepository userRepository,
            SecurityContextRepository securityContextRepository,
            String initialSessionId,
            boolean hadStoredPrincipal,
            HttpSessionRevocationRegistry revocationRegistry) {
        LocalAccount account = principal.account();
        if (!sessionRemainsOwnedBy(request, initialSessionId, account.id(), hadStoredPrincipal)) {
            SecurityContextHolder.clearContext();
            return;
        }
        User dbUser = userRepository.findById(account.id()).orElse(null);
        if (dbUser == null || dbUser.getRole() == null || !emailsEqual(dbUser.getEmail(), account.email())) {
            clearOwnedSession(request, initialSessionId, account.id(), hadStoredPrincipal, revocationRegistry);
            return;
        }
        if (principal instanceof LocalAccount.PasswordPrincipal
                && dbUser.getGoogleId() != null && !dbUser.getGoogleId().isBlank()
                && (dbUser.getPassword() == null || dbUser.getPassword().isBlank())) {
            clearOwnedSession(request, initialSessionId, account.id(), hadStoredPrincipal, revocationRegistry);
            return;
        }
        if (!sessionRemainsOwnedBy(request, initialSessionId, account.id(), hadStoredPrincipal)) {
            // Concurrent logout or account switch invalidated or replaced the session while loading DB state.
            SecurityContextHolder.clearContext();
            return;
        }
        String expectedAuthority = "ROLE_" + dbUser.getRole().name();
        List<String> currentRoleAuthorities = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority != null && authority.startsWith("ROLE_"))
                .toList();
        if (currentRoleAuthorities.size() == 1 && expectedAuthority.equals(currentRoleAuthorities.getFirst())) {
            return;
        }
        Authentication refreshed = refreshAuthenticationRole(authentication, account, dbUser.getRole());
        if (refreshed == null) {
            clearOwnedSession(request, initialSessionId, account.id(), hadStoredPrincipal, revocationRegistry);
            return;
        }
        SecurityContext updated = SecurityContextHolder.createEmptyContext();
        updated.setAuthentication(refreshed);
        SecurityContextHolder.setContext(updated);
        if (initialSessionId != null) {
            HttpSession currentSession = request.getSession(false);
            if (!isOwnedSession(currentSession, initialSessionId, account.id(), hadStoredPrincipal)) {
                SecurityContextHolder.clearContext();
                return;
            }
            try {
                synchronized (WebUtils.getSessionMutex(currentSession)) {
                    if (!isOwnedSession(request.getSession(false), initialSessionId, account.id(), hadStoredPrincipal)) {
                        SecurityContextHolder.clearContext();
                        return;
                    }
                    AtomicBoolean abortedSave = new AtomicBoolean(false);
                    // Never allow a background DB role refresh to mint a new session or overwrite a switched account.
                    HttpServletRequest nonCreatingRequest = new HttpServletRequestWrapper(request) {
                        private HttpSession currentOwnedSession() {
                            HttpSession session = super.getSession(false);
                            if (!isOwnedSession(session, initialSessionId, account.id(), hadStoredPrincipal)) {
                                abortedSave.set(true);
                                return null;
                            }
                            return session;
                        }

                        @Override
                        public HttpSession getSession(boolean create) {
                            return currentOwnedSession();
                        }

                        @Override
                        public HttpSession getSession() {
                            return currentOwnedSession();
                        }
                    };
                    securityContextRepository.saveContext(updated, nonCreatingRequest, response);
                    if (abortedSave.get()
                            || !sessionRemainsOwnedBy(request, initialSessionId, account.id(), hadStoredPrincipal)) {
                        SecurityContextHolder.clearContext();
                    }
                }
            } catch (IllegalStateException invalidatedDuringSave) {
                SecurityContextHolder.clearContext();
            }
        }
    }

    public static void clearOwnedSession(
            HttpServletRequest request,
            String initialSessionId,
            long expectedAccountId,
            boolean requireStoredPrincipal) {
        clearOwnedSession(request, initialSessionId, expectedAccountId, requireStoredPrincipal, null);
    }

    public static void clearOwnedSession(
            HttpServletRequest request,
            String initialSessionId,
            long expectedAccountId,
            boolean requireStoredPrincipal,
            HttpSessionRevocationRegistry revocationRegistry) {
        SecurityContextHolder.clearContext();
        if (request == null) {
            return;
        }
        if (initialSessionId == null) {
            clearSession(request, revocationRegistry);
            return;
        }
        HttpSession currentSession = request.getSession(false);
        if (currentSession == null) {
            return;
        }
        try {
            synchronized (WebUtils.getSessionMutex(currentSession)) {
                HttpSession session = request.getSession(false);
                if (isOwnedSession(session, initialSessionId, expectedAccountId, requireStoredPrincipal)) {
                    clearSessionInstance(session, revocationRegistry);
                }
            }
        } catch (IllegalStateException ignored) {
            // Concurrent invalidation already cleared the session.
        }
    }

    public static boolean hasStoredLocalPrincipal(HttpSession session) {
        if (session == null) {
            return false;
        }
        try {
            Object rawContext = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            return rawContext instanceof SecurityContext stored
                    && stored.getAuthentication() != null
                    && stored.getAuthentication().getPrincipal() instanceof LocalAccount.Principal;
        } catch (IllegalStateException invalidated) {
            return false;
        }
    }

    private static boolean sessionRemainsOwnedBy(
            HttpServletRequest request,
            String initialSessionId,
            long expectedAccountId,
            boolean requireStoredPrincipal) {
        if (initialSessionId == null) {
            return true;
        }
        return isOwnedSession(request.getSession(false), initialSessionId, expectedAccountId, requireStoredPrincipal);
    }

    private static boolean isOwnedSession(
            HttpSession currentSession,
            String initialSessionId,
            long expectedAccountId,
            boolean requireStoredPrincipal) {
        if (currentSession == null) {
            return false;
        }
        try {
            if (!initialSessionId.equals(currentSession.getId())) {
                return false;
            }
            Object rawContext = currentSession.getAttribute(
                    HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            if (rawContext instanceof SecurityContext stored
                    && stored.getAuthentication() != null
                    && stored.getAuthentication().getPrincipal() instanceof LocalAccount.Principal storedPrincipal) {
                return storedPrincipal.account().id() == expectedAccountId;
            }
            return !requireStoredPrincipal;
        } catch (IllegalStateException invalidated) {
            return false;
        }
    }

    private static Authentication refreshAuthenticationRole(
            Authentication authentication,
            LocalAccount account,
            Role dbRole) {
        if (authentication instanceof OAuth2AuthenticationToken oauth
                && authentication.getPrincipal() instanceof LocalAccount.GooglePrincipal googlePrincipal) {
            var refreshedPrincipal = new LocalAccount.GooglePrincipal(account, dbRole, googlePrincipal);
            var refreshedToken = new OAuth2AuthenticationToken(
                    refreshedPrincipal,
                    refreshedPrincipal.getAuthorities(),
                    oauth.getAuthorizedClientRegistrationId());
            refreshedToken.setDetails(oauth.getDetails());
            return refreshedToken;
        }
        if (authentication.getPrincipal() instanceof LocalAccount.PasswordPrincipal) {
            var refreshedPrincipal = new LocalAccount.PasswordPrincipal(account, "", dbRole);
            var refreshedToken = UsernamePasswordAuthenticationToken.authenticated(
                    refreshedPrincipal, null, refreshedPrincipal.getAuthorities());
            refreshedToken.setDetails(authentication.getDetails());
            return refreshedToken;
        }
        return null;
    }

    private static boolean emailsEqual(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return left.trim().toLowerCase(Locale.ROOT).equals(right.trim().toLowerCase(Locale.ROOT));
    }

    private static void clearSessionIfIdMatches(
            HttpServletRequest request,
            String expectedSessionId,
            HttpSessionRevocationRegistry revocationRegistry) {
        SecurityContextHolder.clearContext();
        if (request == null || expectedSessionId == null) {
            return;
        }
        HttpSession current = request.getSession(false);
        if (current == null) {
            return;
        }
        try {
            synchronized (WebUtils.getSessionMutex(current)) {
                HttpSession verified = request.getSession(false);
                if (verified != null && expectedSessionId.equals(verified.getId())) {
                    clearSessionInstance(verified, revocationRegistry);
                }
            }
        } catch (IllegalStateException ignored) {
            // Concurrent invalidation already cleared the session.
        }
    }

    private static void clearSession(HttpServletRequest request, HttpSessionRevocationRegistry revocationRegistry) {
        clearSessionInstance(request != null ? request.getSession(false) : null, revocationRegistry);
    }

    private static void clearSessionInstance(HttpSession session, HttpSessionRevocationRegistry revocationRegistry) {
        SecurityContextHolder.clearContext();
        if (session != null) {
            String sessionId = null;
            try {
                sessionId = session.getId();
                session.invalidate();
            } catch (IllegalStateException ignored) {
                // Concurrent invalidation already cleared the session.
            }
            if (revocationRegistry != null && sessionId != null) {
                revocationRegistry.markSessionRevoked(sessionId);
            }
        }
    }
}
