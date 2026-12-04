package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.config.SecurityConfig;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.websocket.HttpSessionRevocationRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.util.WebUtils;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Shared database-backed authorization helper that resolves the actor's authoritative
 * {@link Role} from PostgreSQL via a scalar projection ({@link UserRepository#findRoleById})
 * so stale session claims or pre-lock Hibernate L1 cache entities cannot authorize actions.
 */
public final class ActorRoleGuard {

    private ActorRoleGuard() {
    }

    static Role requireDbRole(UserRepository userRepository, LocalAccount actor) {
        Objects.requireNonNull(userRepository, "UserRepository is required");
        if (actor == null) {
            throw new ForbiddenException("Authenticated account is required");
        }
        return userRepository.findRoleById(actor.id())
                .orElseThrow(() -> new ForbiddenException("Account no longer exists or is inactive"));
    }

    static Role requireMatchingRole(
            UserRepository userRepository,
            LocalAccount actor,
            String claimedRole,
            String failureMessage) {
        Role parsedClaim = parseRole(claimedRole);
        Role dbRole = requireDbRole(userRepository, actor);
        if (parsedClaim == null || parsedClaim != dbRole) {
            throw new ForbiddenException(failureMessage);
        }
        return dbRole;
    }

    static Role requireAdminOrDoctor(
            UserRepository userRepository,
            LocalAccount actor,
            boolean adminClaimed,
            String mismatchMessage) {
        Role dbRole = requireDbRole(userRepository, actor);
        Role expected = adminClaimed ? Role.ADMIN : Role.DOCTOR;
        if (dbRole != expected) {
            throw new ForbiddenException(mismatchMessage);
        }
        return dbRole;
    }

    static void requireRole(
            UserRepository userRepository,
            LocalAccount actor,
            Role expectedRole,
            String failureMessage) {
        Role dbRole = requireDbRole(userRepository, actor);
        if (dbRole != expectedRole) {
            throw new ForbiddenException(failureMessage);
        }
    }

    static Role parseRole(String authority) {
        if ("ROLE_ADMIN".equals(authority)) {
            return Role.ADMIN;
        }
        if ("ROLE_DOCTOR".equals(authority)) {
            return Role.DOCTOR;
        }
        if ("ROLE_PATIENT".equals(authority)) {
            return Role.PATIENT;
        }
        return null;
    }

    /**
     * Captures the caller's bound HTTP session and stored principal before waiting on database row locks,
     * returning a supplier that returns false if logout or account switch invalidates or mutates the session.
     */
    static BooleanSupplier resolveRequestSessionGuard(LocalAccount actor) {
        return resolveRequestSessionGuard(actor, null);
    }

    public static void requireActiveSession(BooleanSupplier activeSessionCheck) {
        if (activeSessionCheck != null && !activeSessionCheck.getAsBoolean()) {
            throw new ConflictException("ACCOUNT_SWITCHED",
                    "Your signed-in session expired or changed. Please sign in and try again.");
        }
    }

    /**
     * Captures the caller's bound HTTP session and stored principal before waiting on database row locks,
     * returning a supplier that returns false if logout, session revocation, or account switch invalidates or mutates the session.
     */
    public static BooleanSupplier resolveRequestSessionGuard(LocalAccount actor, HttpSessionRevocationRegistry registry) {
        return actor == null ? null : resolveRequestSessionGuard(actor.id(), registry);
    }

    public static BooleanSupplier resolveRequestSessionGuard(
            HttpServletRequest request, LocalAccount actor, HttpSessionRevocationRegistry registry) {
        return actor == null ? null : resolveRequestSessionGuard(request, actor.id(), registry);
    }

    public static BooleanSupplier resolveRequestSessionGuard(Long expectedAccountId, HttpSessionRevocationRegistry registry) {
        if (expectedAccountId == null) {
            return null;
        }
        var attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes servletAttributes)) {
            return null;
        }
        return resolveRequestSessionGuard(servletAttributes.getRequest(), expectedAccountId, registry);
    }

    public static BooleanSupplier resolveRequestSessionGuard(
            HttpServletRequest request, Long expectedAccountId, HttpSessionRevocationRegistry registry) {
        return resolveRequestSessionGuard(request, expectedAccountId, null, registry);
    }

    public static BooleanSupplier resolveRequestSessionGuard(
            Long expectedAccountId, String pinnedSessionId, HttpSessionRevocationRegistry registry) {
        if (expectedAccountId == null) {
            return null;
        }
        var attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes servletAttributes)) {
            return null;
        }
        return resolveRequestSessionGuard(servletAttributes.getRequest(), expectedAccountId, pinnedSessionId, registry);
    }

    public static BooleanSupplier resolveRequestSessionGuard(
            HttpServletRequest request,
            Long expectedAccountId,
            String pinnedSessionId,
            HttpSessionRevocationRegistry registry) {
        if (request == null || expectedAccountId == null) {
            return null;
        }
        Object attrId = request.getAttribute(SecurityConfig.ACTIVE_SESSION_ID_ATTR);
        Object attrStored = request.getAttribute(SecurityConfig.ACTIVE_SESSION_STORED_PRINCIPAL_ATTR);
        HttpSession currentSession = request.getSession(false);

        if (pinnedSessionId != null && !pinnedSessionId.isBlank()) {
            boolean hadStoredPrincipal = attrId instanceof String filterSessionId
                    && pinnedSessionId.equals(filterSessionId)
                    && attrStored instanceof Boolean stored
                    ? stored
                    : (currentSession != null
                            && pinnedSessionId.equals(currentSession.getId())
                            && hasStoredLocalPrincipal(currentSession));
            return () -> isSessionOwnedByAccount(
                    request, pinnedSessionId, expectedAccountId, hadStoredPrincipal, registry);
        }

        if (attrId instanceof String filterSessionId && !filterSessionId.isBlank()) {
            boolean hadStoredPrincipal = attrStored instanceof Boolean stored
                    ? stored
                    : (currentSession != null
                            && filterSessionId.equals(currentSession.getId())
                            && hasStoredLocalPrincipal(currentSession));
            return () -> isSessionOwnedByAccount(request, filterSessionId, expectedAccountId, hadStoredPrincipal, registry);
        }

        if (currentSession == null) {
            if (attrId != null
                    || (request.getRequestedSessionId() != null && !request.getRequestedSessionId().isBlank())) {
                return () -> false;
            }
            return null;
        }
        String initialSessionId = currentSession.getId();
        boolean hadStoredPrincipal = hasStoredLocalPrincipal(currentSession);
        return () -> isSessionOwnedByAccount(request, initialSessionId, expectedAccountId, hadStoredPrincipal, registry);
    }

    private static boolean hasStoredLocalPrincipal(HttpSession session) {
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

    private static boolean isSessionOwnedByAccount(
            HttpServletRequest request,
            String initialSessionId,
            long expectedAccountId,
            boolean requireStoredPrincipal,
            HttpSessionRevocationRegistry registry) {
        try {
            HttpSession current = request.getSession(false);
            if (current == null) {
                return false;
            }
            synchronized (WebUtils.getSessionMutex(current)) {
                HttpSession verified = request.getSession(false);
                if (verified == null || !initialSessionId.equals(verified.getId())) {
                    return false;
                }
                HttpSessionRevocationRegistry effectiveRegistry = registry;
                if (effectiveRegistry == null
                        && request.getAttribute(SecurityConfig.ACTIVE_SESSION_REVOCATION_REGISTRY_ATTR)
                        instanceof HttpSessionRevocationRegistry reqRegistry) {
                    effectiveRegistry = reqRegistry;
                }
                if (effectiveRegistry != null && effectiveRegistry.isSessionRevoked(verified.getId())) {
                    return false;
                }
                Object rawContext = verified.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
                if (rawContext instanceof SecurityContext stored
                        && stored.getAuthentication() != null
                        && stored.getAuthentication().getPrincipal() instanceof LocalAccount.Principal storedPrincipal) {
                    return storedPrincipal.account().id() == expectedAccountId;
                }
                return !requireStoredPrincipal;
            }
        } catch (IllegalStateException invalidated) {
            return false;
        }
    }
}
