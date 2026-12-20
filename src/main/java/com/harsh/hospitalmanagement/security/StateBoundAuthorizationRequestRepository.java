package com.harsh.hospitalmanagement.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

import java.io.Serializable;

/**
 * AuthorizationRequestRepository that stores each OAuth2AuthorizationRequest and its
 * associated safe patient redirect target strictly bound to the unique OAuth2 'state'.
 * Prevents cross-attempt pollution, supports concurrent tabs/attempts within the same session,
 * ensures atomic single-use consumption, and rejects mismatched or duplicate states.
 */
public class StateBoundAuthorizationRequestRepository implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

    public static final String AUTH_REQUEST_ATTR_PREFIX = "hms.oauth.auth_req.state.";
    public static final String REDIRECT_ATTR_PREFIX = "hms.oauth.redirect.state.";
    public static final String CONSUMED_REDIRECT_REQ_ATTR = "hms.oauth.consumed_redirect";
    public static final long MAX_REDIRECT_AGE_MS = 5 * 60 * 1000L;
    public static final int MAX_PENDING_ENTRIES_PER_SESSION = 5;

    public record StateSessionEntry(OAuth2AuthorizationRequest authReq, String redirect, long timestamp) implements Serializable {}
    public record RedirectEntry(String redirect, long timestamp) implements Serializable {}

    @Override
    public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
        String state = request.getParameter("state");
        if (state == null || state.isBlank()) {
            return null;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        synchronized (session) {
            Object obj = session.getAttribute(AUTH_REQUEST_ATTR_PREFIX + state);
            if (obj instanceof StateSessionEntry entry) {
                return entry.authReq();
            } else if (obj instanceof OAuth2AuthorizationRequest req) {
                return req;
            }
            return null;
        }
    }

    @Override
    public void saveAuthorizationRequest(OAuth2AuthorizationRequest authorizationRequest,
                                         HttpServletRequest request,
                                         HttpServletResponse response) {
        if (authorizationRequest == null) {
            removeAuthorizationRequest(request, response);
            return;
        }

        String state = authorizationRequest.getState();
        if (state == null || state.isBlank()) {
            return;
        }

        String redirect = request.getParameter("redirect");
        String safe = (redirect != null && !redirect.isBlank())
                ? RedirectValidationUtils.sanitizePatientRedirect(redirect)
                : null;

        HttpSession session = request.getSession(true);
        synchronized (session) {
            cleanupExpiredAndEnforceCap(session);
            session.setAttribute(AUTH_REQUEST_ATTR_PREFIX + state,
                    new StateSessionEntry(authorizationRequest, safe, System.currentTimeMillis()));
            if (safe != null) {
                session.setAttribute(REDIRECT_ATTR_PREFIX + state,
                        new RedirectEntry(safe, System.currentTimeMillis()));
            } else {
                session.removeAttribute(REDIRECT_ATTR_PREFIX + state);
            }
        }
    }

    private void cleanupExpiredAndEnforceCap(HttpSession session) {
        long now = System.currentTimeMillis();
        java.util.List<String> states = new java.util.ArrayList<>();
        java.util.Map<String, Long> timestamps = new java.util.HashMap<>();

        java.util.Enumeration<String> names = session.getAttributeNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (name.startsWith(AUTH_REQUEST_ATTR_PREFIX)) {
                String stateKey = name.substring(AUTH_REQUEST_ATTR_PREFIX.length());
                Object obj = session.getAttribute(name);
                long ts = 0;
                if (obj instanceof StateSessionEntry entry) {
                    ts = entry.timestamp();
                }
                if (now - ts > MAX_REDIRECT_AGE_MS) {
                    session.removeAttribute(name);
                    session.removeAttribute(REDIRECT_ATTR_PREFIX + stateKey);
                } else {
                    states.add(stateKey);
                    timestamps.put(stateKey, ts);
                }
            }
        }

        if (states.size() >= MAX_PENDING_ENTRIES_PER_SESSION) {
            states.sort(java.util.Comparator.comparingLong(timestamps::get));
            while (states.size() >= MAX_PENDING_ENTRIES_PER_SESSION) {
                String oldest = states.remove(0);
                session.removeAttribute(AUTH_REQUEST_ATTR_PREFIX + oldest);
                session.removeAttribute(REDIRECT_ATTR_PREFIX + oldest);
            }
        }
    }

    @Override
    public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request,
                                                                 HttpServletResponse response) {
        String state = request.getParameter("state");
        if (state == null || state.isBlank()) {
            return null;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        synchronized (session) {
            String attrName = AUTH_REQUEST_ATTR_PREFIX + state;
            Object obj = session.getAttribute(attrName);
            if (obj == null) {
                return null;
            }
            if (obj instanceof StateSessionEntry entry) {
                session.removeAttribute(attrName);
                session.removeAttribute(REDIRECT_ATTR_PREFIX + state);
                if (entry.redirect() != null && (System.currentTimeMillis() - entry.timestamp() <= MAX_REDIRECT_AGE_MS)) {
                    request.setAttribute(CONSUMED_REDIRECT_REQ_ATTR, entry.redirect());
                }
                return entry.authReq();
            } else if (obj instanceof OAuth2AuthorizationRequest req) {
                Object redObj = session.getAttribute(REDIRECT_ATTR_PREFIX + state);
                if (redObj instanceof RedirectEntry entry) {
                    if (entry.redirect() != null && (System.currentTimeMillis() - entry.timestamp() <= MAX_REDIRECT_AGE_MS)) {
                        request.setAttribute(CONSUMED_REDIRECT_REQ_ATTR, entry.redirect());
                    }
                }
                session.removeAttribute(attrName);
                session.removeAttribute(REDIRECT_ATTR_PREFIX + state);
                return req;
            }
            return null;
        }
    }

    /**
     * Retrieves and atomically removes the redirect destination bound to the request's state.
     * Checks thread-local request attribute first (set during atomic removeAuthorizationRequest),
     * then falls back to session lookup for standalone test scenarios.
     * Returns null if state is missing, mismatched, or if the redirect has expired.
     */
    public static String getAndClearRedirect(HttpServletRequest request) {
        Object reqAttr = request.getAttribute(CONSUMED_REDIRECT_REQ_ATTR);
        if (reqAttr instanceof String s && !s.isBlank()) {
            request.removeAttribute(CONSUMED_REDIRECT_REQ_ATTR);
            return s;
        }

        String state = request.getParameter("state");
        if (state == null || state.isBlank()) {
            return null;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        synchronized (session) {
            String attrName = REDIRECT_ATTR_PREFIX + state;
            Object obj = session.getAttribute(attrName);
            session.removeAttribute(attrName);
            if (obj instanceof RedirectEntry entry) {
                if (System.currentTimeMillis() - entry.timestamp() <= MAX_REDIRECT_AGE_MS) {
                    return entry.redirect();
                }
            }
            String authAttrName = AUTH_REQUEST_ATTR_PREFIX + state;
            Object authObj = session.getAttribute(authAttrName);
            if (authObj instanceof StateSessionEntry entry) {
                session.removeAttribute(authAttrName);
                if (entry.redirect() != null && (System.currentTimeMillis() - entry.timestamp() <= MAX_REDIRECT_AGE_MS)) {
                    return entry.redirect();
                }
            }
            return null;
        }
    }

    /**
     * Cleans up any authorization request and redirect entry bound to the request's state
     * upon failure or cancellation.
     */
    public static void clearRedirectForState(HttpServletRequest request) {
        request.removeAttribute(CONSUMED_REDIRECT_REQ_ATTR);
        String state = request.getParameter("state");
        if (state != null && !state.isBlank()) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                synchronized (session) {
                    session.removeAttribute(AUTH_REQUEST_ATTR_PREFIX + state);
                    session.removeAttribute(REDIRECT_ATTR_PREFIX + state);
                }
            }
        }
    }
}
