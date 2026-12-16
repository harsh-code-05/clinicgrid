package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.security.AuthenticationAudit;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.util.WebUtils;

import java.io.Serializable;
import java.time.Instant;
import java.util.Locale;
import java.util.function.BooleanSupplier;

@Service
public class CustomOidcUserService implements OAuth2UserService<OidcUserRequest, OidcUser> {
    public static final String GOOGLE_LINK_INTENT_ATTR = CustomOidcUserService.class.getName() + ".GOOGLE_LINK_INTENT";
    private static final long GOOGLE_LINK_INTENT_TTL_SECONDS = 300L;

    public record GoogleLinkIntent(long userId, String normalizedEmail, String sessionId, Instant expiresAt)
            implements Serializable {
    }

    private final OAuth2UserService<OidcUserRequest, OidcUser> delegate;
    private final UserService userService;
    private final AuthenticationAudit audit;
    private final HttpSessionRevocationRegistry sessionRevocationRegistry;

    @Autowired
    public CustomOidcUserService(
            UserService userService,
            AuthenticationAudit audit,
            @Autowired(required = false) HttpSessionRevocationRegistry sessionRevocationRegistry) {
        this(userService, audit, new OidcUserService(), sessionRevocationRegistry);
    }

    public CustomOidcUserService(UserService userService, AuthenticationAudit audit) {
        this(userService, audit, new OidcUserService(), null);
    }

    public CustomOidcUserService(UserService userService, AuthenticationAudit audit,
                                 OAuth2UserService<OidcUserRequest, OidcUser> delegate) {
        this(userService, audit, delegate, null);
    }

    CustomOidcUserService(UserService userService, AuthenticationAudit audit,
                          OAuth2UserService<OidcUserRequest, OidcUser> delegate,
                          HttpSessionRevocationRegistry sessionRevocationRegistry) {
        this.userService = userService;
        this.audit = audit;
        this.delegate = delegate;
        this.sessionRevocationRegistry = sessionRevocationRegistry;
    }

    public static void storeGoogleLinkIntent(HttpSession session, long userId, String email) {
        if (session == null || email == null || email.isBlank()) {
            return;
        }
        session.setAttribute(
                GOOGLE_LINK_INTENT_ATTR,
                new GoogleLinkIntent(
                        userId,
                        email.trim().toLowerCase(Locale.ROOT),
                        session.getId(),
                        Instant.now().plusSeconds(GOOGLE_LINK_INTENT_TTL_SECONDS)));
    }

    @Override
    public OidcUser loadUser(OidcUserRequest userRequest) throws OAuth2AuthenticationException {
        if (!"google".equals(userRequest.getClientRegistration().getRegistrationId())) {
            throw new OAuth2AuthenticationException(new OAuth2Error("unsupported_provider"));
        }
        OidcUser verifiedUser = delegate.loadUser(userRequest);
        String email = verifiedUser.getEmail();
        if (email == null || email.isBlank()) {
            throw new OAuth2AuthenticationException(new OAuth2Error("missing_email"));
        }

        if (!Boolean.TRUE.equals(verifiedUser.getEmailVerified())) {
            throw new OAuth2AuthenticationException(new OAuth2Error("unverified_email"));
        }

        GoogleLinkIntent linkIntent = consumePendingLinkIntent();
        User user;
        try {
            if (linkIntent != null) {
                validateActiveLinkIntent(linkIntent, email, sessionRevocationRegistry);
                BooleanSupplier activeSessionGuard = ActorRoleGuard.resolveRequestSessionGuard(
                        linkIntent.userId(), linkIntent.sessionId(), sessionRevocationRegistry);
                ActorRoleGuard.requireActiveSession(activeSessionGuard);
                user = userService.linkGoogleAccountAfterPasswordVerification(
                        linkIntent.userId(), email, verifiedUser.getSubject(), activeSessionGuard);
            } else {
                user = userService.findOrCreateGoogleUser(email, verifiedUser.getSubject());
            }
        } catch (BadRequestException | ConflictException | DataIntegrityViolationException ex) {
            throw new OAuth2AuthenticationException(new OAuth2Error("account_link_conflict",
                    "Google sign-in cannot be used for this account", null), ex);
        }

        LocalAccount account = new LocalAccount(user.getId(), user.getEmail());
        try {
            audit.success(account, "ROLE_" + user.getRole().name(), "Google", null);
        } catch (AuthenticationServiceException ex) {
            throw new OAuth2AuthenticationException(
                    new OAuth2Error("audit_unavailable", "Sign-in temporarily unavailable", null), ex);
        }
        return new LocalAccount.GooglePrincipal(account, user.getRole(), verifiedUser);
    }

    private static GoogleLinkIntent consumePendingLinkIntent() {
        var attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes servletAttrs)) {
            return null;
        }
        HttpSession session = servletAttrs.getRequest().getSession(false);
        if (session == null) {
            return null;
        }
        Object rawIntent;
        synchronized (WebUtils.getSessionMutex(session)) {
            rawIntent = session.getAttribute(GOOGLE_LINK_INTENT_ATTR);
            if (rawIntent != null) {
                session.removeAttribute(GOOGLE_LINK_INTENT_ATTR);
            }
        }
        return rawIntent instanceof GoogleLinkIntent intent ? intent : null;
    }

    private static void validateActiveLinkIntent(
            GoogleLinkIntent intent,
            String verifiedEmail,
            HttpSessionRevocationRegistry sessionRevocationRegistry) {
        Authentication currentAuth = SecurityContextHolder.getContext().getAuthentication();
        if (currentAuth == null || !currentAuth.isAuthenticated()
                || !(currentAuth.getPrincipal() instanceof LocalAccount.PasswordPrincipal passwordPrincipal)) {
            throw new BadRequestException("Password authentication is required to link Google access");
        }
        if (passwordPrincipal.account().id() != intent.userId()) {
            throw new BadRequestException("Signed-in account does not match Google link authorization");
        }
        if (intent.expiresAt() == null || Instant.now().isAfter(intent.expiresAt())) {
            throw new BadRequestException("Google link authorization expired. Please re-enter your password and try again.");
        }
        var attrs = RequestContextHolder.getRequestAttributes();
        HttpSession session = attrs instanceof ServletRequestAttributes servletAttrs
                ? servletAttrs.getRequest().getSession(false)
                : null;
        if (session == null || !intent.sessionId().equals(session.getId())) {
            throw new BadRequestException("Session changed before Google link completed");
        }
        if (sessionRevocationRegistry != null && sessionRevocationRegistry.isSessionRevoked(session.getId())) {
            throw new BadRequestException("Session changed before Google link completed");
        }
        String normalizedEmail = verifiedEmail.trim().toLowerCase(Locale.ROOT);
        if (!normalizedEmail.equals(intent.normalizedEmail())) {
            throw new BadRequestException("Verified Google email does not match your account email");
        }
    }
}
