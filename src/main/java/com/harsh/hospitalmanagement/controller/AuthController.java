package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.config.SecurityConfig;
import com.harsh.hospitalmanagement.config.SensitiveResponseHeaders;
import com.harsh.hospitalmanagement.dto.AuthMeResponse;
import com.harsh.hospitalmanagement.dto.DoctorRegisterRequest;
import com.harsh.hospitalmanagement.dto.LoginRequest;
import com.harsh.hospitalmanagement.dto.LoginResponse;
import com.harsh.hospitalmanagement.dto.PatientRegisterRequest;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.AuthenticationAudit;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.security.LoginRateLimiter;
import com.harsh.hospitalmanagement.service.ActorRoleGuard;
import com.harsh.hospitalmanagement.service.CustomOidcUserService;
import com.harsh.hospitalmanagement.service.DoctorService;
import com.harsh.hospitalmanagement.service.PatientService;
import com.harsh.hospitalmanagement.service.UserService;
import com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.web.util.WebUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

import java.time.ZoneId;
import java.util.Map;
import java.util.function.BooleanSupplier;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository securityContextRepository;
    private final AuthenticationAudit audit;
    private final LoginRateLimiter rateLimiter;
    private final SessionAuthenticationStrategy passwordSessionStrategy;
    private final PatientService patientService;
    private final DoctorService doctorService;
    private final UserRepository userRepository;
    private final UserService userService;
    private final PasswordEncoder passwordEncoder;
    private final HttpSessionRevocationRegistry sessionRevocationRegistry;
    private final String schedulingZoneId;

    public AuthController(AuthenticationManager authenticationManager,
                          SecurityContextRepository securityContextRepository,
                          AuthenticationAudit audit, LoginRateLimiter rateLimiter,
                          SessionAuthenticationStrategy passwordSessionStrategy) {
        this(authenticationManager, securityContextRepository, audit, rateLimiter, passwordSessionStrategy,
                null, null, null, null, null, null, "Asia/Kolkata");
    }

    public AuthController(AuthenticationManager authenticationManager,
                          SecurityContextRepository securityContextRepository,
                          AuthenticationAudit audit, LoginRateLimiter rateLimiter,
                          SessionAuthenticationStrategy passwordSessionStrategy,
                          PatientService patientService,
                          DoctorService doctorService) {
        this(authenticationManager, securityContextRepository, audit, rateLimiter,
                passwordSessionStrategy, patientService, doctorService, null, null, null, null, "Asia/Kolkata");
    }

    public AuthController(AuthenticationManager authenticationManager,
                          SecurityContextRepository securityContextRepository,
                          AuthenticationAudit audit, LoginRateLimiter rateLimiter,
                          SessionAuthenticationStrategy passwordSessionStrategy,
                          PatientService patientService,
                          DoctorService doctorService,
                          UserRepository userRepository) {
        this(authenticationManager, securityContextRepository, audit, rateLimiter,
                passwordSessionStrategy, patientService, doctorService, userRepository, null, null, null, "Asia/Kolkata");
    }

    public AuthController(AuthenticationManager authenticationManager,
                          SecurityContextRepository securityContextRepository,
                          AuthenticationAudit audit, LoginRateLimiter rateLimiter,
                          SessionAuthenticationStrategy passwordSessionStrategy,
                          PatientService patientService,
                          DoctorService doctorService,
                          UserRepository userRepository,
                          String schedulingZoneId) {
        this(authenticationManager, securityContextRepository, audit, rateLimiter,
                passwordSessionStrategy, patientService, doctorService, userRepository,
                null, null, null, schedulingZoneId);
    }

    @Autowired
    public AuthController(AuthenticationManager authenticationManager,
                          SecurityContextRepository securityContextRepository,
                          AuthenticationAudit audit, LoginRateLimiter rateLimiter,
                          SessionAuthenticationStrategy passwordSessionStrategy,
                          @Autowired(required = false) PatientService patientService,
                          @Autowired(required = false) DoctorService doctorService,
                          @Autowired(required = false) UserRepository userRepository,
                          @Autowired(required = false) UserService userService,
                          @Autowired(required = false) PasswordEncoder passwordEncoder,
                          @Autowired(required = false) HttpSessionRevocationRegistry sessionRevocationRegistry,
                          @Value("${hms.scheduling.zone-id:Asia/Kolkata}") String schedulingZoneId) {
        this.authenticationManager = authenticationManager;
        this.securityContextRepository = securityContextRepository;
        this.audit = audit;
        this.rateLimiter = rateLimiter;
        this.passwordSessionStrategy = passwordSessionStrategy;
        this.patientService = patientService;
        this.doctorService = doctorService;
        this.userRepository = userRepository;
        this.userService = userService;
        this.passwordEncoder = passwordEncoder;
        this.sessionRevocationRegistry = sessionRevocationRegistry;
        this.schedulingZoneId = ZoneId.of(schedulingZoneId != null && !schedulingZoneId.isBlank()
                ? schedulingZoneId.trim() : "Asia/Kolkata").getId();
    }

    @ModelAttribute
    void applySchedulingZoneHeader(HttpServletResponse response) {
        if (response != null) {
            response.setHeader("X-HMS-Scheduling-Zone", schedulingZoneId);
        }
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest request,
                                   HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        String clientIp = httpRequest.getRemoteAddr();
        long retryAfter = rateLimiter.reserve(clientIp);
        if (retryAfter > 0) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
                    .body(Map.of("message", "Too many sign-in attempts. Try again shortly."));
        }

        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(request.getEmail().trim(), request.getPassword()));
        } catch (AuthenticationException ex) {
            audit.rejectedPassword(request.getEmail(), clientIp);
            throw ex;
        }

        LocalAccount account = LocalAccount.require(authentication);
        String role = roleOf(authentication);
        try {
            audit.success(account, role, "password", clientIp);
        } catch (AuthenticationServiceException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", ex.getMessage()));
        }

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        HttpSession existingSession = httpRequest != null ? httpRequest.getSession(false) : null;
        String previousSessionId = existingSession != null ? existingSession.getId() : null;
        if (existingSession != null) {
            synchronized (WebUtils.getSessionMutex(existingSession)) {
                passwordSessionStrategy.onAuthentication(authentication, httpRequest, httpResponse);
                securityContextRepository.saveContext(context, httpRequest, httpResponse);
                registerLoginSession(account.id(), previousSessionId, httpRequest.getSession(false));
            }
        } else {
            passwordSessionStrategy.onAuthentication(authentication, httpRequest, httpResponse);
            securityContextRepository.saveContext(context, httpRequest, httpResponse);
            HttpSession createdSession = httpRequest != null ? httpRequest.getSession(false) : null;
            if (createdSession != null) {
                synchronized (WebUtils.getSessionMutex(createdSession)) {
                    registerLoginSession(account.id(), previousSessionId, createdSession);
                }
            }
        }
        SecurityContextHolder.setContext(context);

        return ResponseEntity.ok(new LoginResponse("Login successful", account.email(), role.substring(5)));
    }

    private void registerLoginSession(long accountId, String previousSessionId, HttpSession activeSession) {
        if (sessionRevocationRegistry == null) {
            return;
        }
        String activeId = activeSession != null ? activeSession.getId() : null;
        if (previousSessionId != null && !previousSessionId.equals(activeId)) {
            sessionRevocationRegistry.markSessionRevoked(previousSessionId);
        }
        if (activeId != null) {
            sessionRevocationRegistry.registerPasswordSession(accountId, activeId);
        }
    }

    @PostMapping("/register/patient")
    public ResponseEntity<?> registerPatient(@Valid @RequestBody PatientRegisterRequest request) {
        if (patientService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Registration service unavailable"));
        }
        Patient patient = patientService.registerPatient(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "message", "Patient registered successfully",
                "email", patient.getUser().getEmail(),
                "role", "PATIENT",
                "patientId", patient.getId()
        ));
    }

    @PostMapping("/register/doctor")
    public ResponseEntity<?> registerDoctor(@Valid @RequestBody DoctorRegisterRequest request) {
        if (doctorService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Registration service unavailable"));
        }
        Doctor doctor = doctorService.registerDoctor(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "message", "Doctor registered successfully. Account is pending verification.",
                "email", doctor.getUser().getEmail(),
                "role", "DOCTOR",
                "doctorId", doctor.getId(),
                "verificationStatus", doctor.getVerificationStatus().name()
        ));
    }

    public ResponseEntity<?> getCurrentUser(Authentication authentication) {
        return getCurrentUser(authentication, null);
    }

    @GetMapping("/me")
    public ResponseEntity<?> getCurrentUser(Authentication authentication, HttpServletRequest request) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof LocalAccount.Principal)) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.UNAUTHORIZED))
                    .body(Map.of("message", "Not authenticated"));
        }

        LocalAccount account = LocalAccount.require(authentication);
        if (userRepository != null) {
            User dbUser = userRepository.findById(account.id()).orElse(null);
            if (dbUser == null || dbUser.getRole() == null || dbUser.getEmail() == null
                    || !account.email().trim().equalsIgnoreCase(dbUser.getEmail().trim())) {
                if (request != null) {
                    HttpSession session = request.getSession(false);
                    Object attrId = request.getAttribute(SecurityConfig.ACTIVE_SESSION_ID_ATTR);
                    String initialSessionId = attrId instanceof String s
                            ? s
                            : (session != null ? session.getId() : null);
                    Object attrStored = request.getAttribute(SecurityConfig.ACTIVE_SESSION_STORED_PRINCIPAL_ATTR);
                    boolean requireStored = attrStored instanceof Boolean b
                            ? b
                            : SecurityConfig.hasStoredLocalPrincipal(session);
                    SecurityConfig.clearOwnedSession(request, initialSessionId, account.id(), requireStored);
                } else {
                    SecurityContextHolder.clearContext();
                }
                return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.UNAUTHORIZED))
                        .body(Map.of("message", "Not authenticated"));
            }
            return SensitiveResponseHeaders.apply(ResponseEntity.ok())
                    .body(new AuthMeResponse(dbUser.getId(), dbUser.getEmail(), "ROLE_" + dbUser.getRole().name(),
                            schedulingZoneId));
        }
        return SensitiveResponseHeaders.apply(ResponseEntity.ok())
                .body(new AuthMeResponse(account.id(), account.email(), roleOf(authentication), schedulingZoneId));
    }

    @GetMapping("/csrf")
    public ResponseEntity<Map<String, Object>> csrf(CsrfToken token, Authentication authentication) {
        if (authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof LocalAccount.Principal principal) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(Map.of(
                            "headerName", token.getHeaderName(),
                            "token", token.getToken(),
                            "accountId", principal.account().id(),
                            "schedulingZoneId", schedulingZoneId));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of(
                        "headerName", token.getHeaderName(),
                        "token", token.getToken(),
                        "schedulingZoneId", schedulingZoneId));
    }

    public record GoogleLinkAuthorizeRequest(@NotBlank(message = "Password is required") String password) {
    }

    @PostMapping("/google-link/authorize")
    public ResponseEntity<Void> authorizeGoogleLink(
            @Valid @RequestBody GoogleLinkAuthorizeRequest request,
            Authentication authentication,
            HttpServletRequest httpRequest) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof LocalAccount.PasswordPrincipal)) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.FORBIDDEN)).build();
        }
        if (userRepository == null || passwordEncoder == null) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)).build();
        }
        if (rateLimiter != null && httpRequest != null) {
            long retryAfter = rateLimiter.reserve(httpRequest.getRemoteAddr());
            if (retryAfter > 0) {
                return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))).build();
            }
        }
        LocalAccount account = LocalAccount.require(authentication);
        HttpSession initialSession = httpRequest != null ? httpRequest.getSession(false) : null;
        if (initialSession == null) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.UNAUTHORIZED)).build();
        }
        BooleanSupplier activeSessionCheck = ActorRoleGuard.resolveRequestSessionGuard(
                httpRequest, account, sessionRevocationRegistry);
        if (activeSessionCheck != null && !activeSessionCheck.getAsBoolean()) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.UNAUTHORIZED)).build();
        }
        User dbUser = userRepository.findById(account.id()).orElse(null);
        if (dbUser == null || dbUser.getEmail() == null
                || dbUser.getPassword() == null || dbUser.getPassword().isBlank()
                || !passwordEncoder.matches(request.password(), dbUser.getPassword())) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.UNAUTHORIZED)).build();
        }
        if (dbUser.getGoogleId() != null && !dbUser.getGoogleId().isBlank()) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.CONFLICT)).build();
        }
        HttpSession currentSession = httpRequest.getSession(false);
        if (currentSession == null) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.UNAUTHORIZED)).build();
        }
        try {
            synchronized (WebUtils.getSessionMutex(currentSession)) {
                HttpSession verifiedSession = httpRequest.getSession(false);
                if (verifiedSession == null || (activeSessionCheck != null && !activeSessionCheck.getAsBoolean())) {
                    return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.UNAUTHORIZED)).build();
                }
                CustomOidcUserService.storeGoogleLinkIntent(verifiedSession, account.id(), dbUser.getEmail());
            }
        } catch (IllegalStateException sessionInvalidated) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.UNAUTHORIZED)).build();
        }
        return SensitiveResponseHeaders.apply(ResponseEntity.noContent()).build();
    }

    @PostMapping("/revoke-password")
    public ResponseEntity<Void> revokePassword(
            Authentication authentication,
            HttpServletRequest httpRequest) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof LocalAccount.GooglePrincipal)) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.FORBIDDEN)).build();
        }
        if (userService == null || userRepository == null) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)).build();
        }
        LocalAccount account = LocalAccount.require(authentication);
        BooleanSupplier activeSessionCheck = ActorRoleGuard.resolveRequestSessionGuard(
                httpRequest, account, sessionRevocationRegistry);
        ActorRoleGuard.requireActiveSession(activeSessionCheck);
        User dbUser = userRepository.findById(account.id()).orElse(null);
        if (dbUser == null || dbUser.getGoogleId() == null || dbUser.getGoogleId().isBlank()) {
            return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.CONFLICT)).build();
        }
        userService.revokePasswordForGoogleLinkedUser(account.id(), activeSessionCheck);
        String preservedSessionId = null;
        if (httpRequest != null) {
            String oldSessionId = null;
            try {
                HttpSession current = httpRequest.getSession(false);
                if (current != null) {
                    synchronized (WebUtils.getSessionMutex(current)) {
                        HttpSession lockedSession = httpRequest.getSession(false);
                        if (lockedSession != null && (activeSessionCheck == null || activeSessionCheck.getAsBoolean())) {
                            oldSessionId = lockedSession.getId();
                            httpRequest.changeSessionId();
                            HttpSession rotated = httpRequest.getSession(false);
                            preservedSessionId = rotated != null ? rotated.getId() : null;
                        }
                    }
                }
            } catch (IllegalStateException sessionInvalidated) {
                preservedSessionId = null;
            } finally {
                if (sessionRevocationRegistry != null && oldSessionId != null
                        && !oldSessionId.equals(preservedSessionId)) {
                    sessionRevocationRegistry.markSessionRevoked(oldSessionId);
                }
            }
        }
        if (sessionRevocationRegistry != null) {
            sessionRevocationRegistry.revokePasswordSessionsForUser(account.id(), preservedSessionId);
        }
        return SensitiveResponseHeaders.apply(ResponseEntity.noContent()).build();
    }

    private String roleOf(Authentication authentication) {
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority.startsWith("ROLE_"))
                .findFirst()
                .orElseThrow(() -> new AuthenticationServiceException("No local role assigned"));
    }
}
