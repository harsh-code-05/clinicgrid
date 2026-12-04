package com.harsh.hospitalmanagement.security;

import com.harsh.hospitalmanagement.config.SensitiveResponseHeaders;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.web.DefaultRedirectStrategy;
import org.springframework.security.web.RedirectStrategy;
import org.springframework.security.web.WebAttributes;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.RequestCache;
import org.springframework.security.web.savedrequest.SavedRequest;

import java.io.IOException;
import java.net.URI;

/**
 * Handles post-login redirection following successful Google OAuth2 authentication.
 * Routes users according to their verified role:
 * <ul>
 *     <li>ROLE_ADMIN -> Admin Portal (/admin)</li>
 *     <li>ROLE_DOCTOR -> Doctor Portal (/doctor)</li>
 *     <li>ROLE_PATIENT -> Patient Portal (/patient) or validated safe internal redirect target</li>
 * </ul>
 * Enforces strict open-redirect prevention and applies sensitive response headers (no-store).
 */
public class OAuth2AuthenticationSuccessHandler implements AuthenticationSuccessHandler {

    public static final String OAUTH_REDIRECT_ATTR = "hms.oauth.redirect";
    public static final String OAUTH_REDIRECT_TS_ATTR = "hms.oauth.redirect_ts";
    private static final long MAX_REDIRECT_AGE_MS = 5 * 60 * 1000L; // 5 minutes

    private final String frontendUrl;
    private final RequestCache requestCache;
    private final RedirectStrategy redirectStrategy;

    public OAuth2AuthenticationSuccessHandler(String frontendUrl, RequestCache requestCache) {
        this.frontendUrl = normalizeFrontendUrl(frontendUrl);
        this.requestCache = requestCache != null ? requestCache : new HttpSessionRequestCache();
        this.redirectStrategy = new DefaultRedirectStrategy();
    }

    private static String normalizeFrontendUrl(String url) {
        if (url == null || url.isBlank()) {
            return "http://localhost:5173/";
        }
        return url.trim().replaceAll("/+$", "") + "/";
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request,
                                        HttpServletResponse response,
                                        Authentication authentication) throws IOException, ServletException {
        String targetUrl = determineTargetUrl(request, response, authentication);
        clearAuthenticationAttributes(request);
        purgeSessionRedirectAttributes(request);
        SensitiveResponseHeaders.apply(response);
        redirectStrategy.sendRedirect(request, response, targetUrl);
    }

    public String determineTargetUrl(HttpServletRequest request,
                                     HttpServletResponse response,
                                     Authentication authentication) {
        clearSavedRequest(request, response);

        boolean isAdmin = hasAuthority(authentication, "ROLE_ADMIN");
        boolean isDoctor = hasAuthority(authentication, "ROLE_DOCTOR");
        boolean isPatient = hasAuthority(authentication, "ROLE_PATIENT");

        // 1. Admin always lands on Admin Portal
        if (isAdmin) {
            return frontendUrl + "admin";
        }

        // 2. Doctor always lands on Doctor Portal
        if (isDoctor) {
            return frontendUrl + "doctor";
        }

        // 3. Patient: check for validated safe redirect destination
        if (isPatient) {
            String candidate = extractCandidateRedirect(request, response);
            if (candidate != null) {
                String safeRedirect = RedirectValidationUtils.sanitizePatientRedirect(candidate);
                if (safeRedirect != null) {
                    String relativePath = safeRedirect.startsWith("/") ? safeRedirect.substring(1) : safeRedirect;
                    return frontendUrl + relativePath;
                }
                // Explicit candidate was invalid/rejected -> strictly fallback to /patient
                return frontendUrl + "patient";
            }
            return frontendUrl + "patient";
        }

        // Fallback for unmapped role
        return frontendUrl;
    }

    private String extractCandidateRedirect(HttpServletRequest request, HttpServletResponse response) {
        // Strictly retrieve state-bound redirect captured at OAuth initiation.
        // Rejects un-keyed session fallbacks and unauthenticated query parameters on the callback.
        return StateBoundAuthorizationRequestRepository.getAndClearRedirect(request);
    }

    private String extractRelativePath(String redirectUrl) {
        try {
            URI uri = URI.create(redirectUrl);
            if (uri.isAbsolute()) {
                URI frontendUri = URI.create(frontendUrl);
                if (uri.getHost() != null && uri.getHost().equalsIgnoreCase(frontendUri.getHost())) {
                    String path = uri.getRawPath();
                    String query = uri.getRawQuery();
                    return query != null ? path + "?" + query : path;
                }
                return null;
            }
            return redirectUrl;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private void clearSavedRequest(HttpServletRequest request, HttpServletResponse response) {
        SavedRequest savedRequest = requestCache.getRequest(request, response);
        if (savedRequest != null) {
            requestCache.removeRequest(request, response);
        }
    }

    private void purgeSessionRedirectAttributes(HttpServletRequest request) {
        StateBoundAuthorizationRequestRepository.clearRedirectForState(request);
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(OAUTH_REDIRECT_ATTR);
            session.removeAttribute(OAUTH_REDIRECT_TS_ATTR);
        }
    }

    protected void clearAuthenticationAttributes(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(WebAttributes.AUTHENTICATION_EXCEPTION);
        }
    }

    private static boolean hasAuthority(Authentication authentication, String authority) {
        if (authentication == null || authentication.getAuthorities() == null) {
            return false;
        }
        for (GrantedAuthority ga : authentication.getAuthorities()) {
            if (authority.equals(ga.getAuthority())) {
                return true;
            }
        }
        return false;
    }

    public String getFrontendUrl() {
        return frontendUrl;
    }
}
