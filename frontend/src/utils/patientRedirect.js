/**
 * Utility for safe patient route redirects and OAuth destination preservation.
 */

const ENCODED_CTRL_REGEX = /%(?:0[0-9a-f]|1[0-9a-f]|7f)/i;
const SCHEME_REGEX = /^[a-zA-Z][a-zA-Z0-9+.-]*:/;
const INVALID_PERCENT_REGEX = /%(?![0-9a-f]{2})/i;

/**
 * Strictly validates that a redirect target is a safe internal patient route.
 * Rejects protocol-relative URLs, absolute URLs, backslashes, double slashes,
 * raw and percent-encoded control characters, directory traversal, and host-confusion prefixes.
 */
export function isValidPatientRedirect(target) {
  if (typeof target !== 'string' || !target.trim()) {
    return false;
  }

  // 1. Reject embedded raw control characters, non-ASCII Unicode whitespace, U+FEFF, and U+FFFD on original un-trimmed input
  // eslint-disable-next-line no-control-regex
  if (/[\x00-\x1F\x7F\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000\uFEFF\uFFFD]/.test(target)) {
    return false;
  }

  const trimmed = target.trim();

  // Reject invalid, incomplete, or non-ASCII percent-encodings (e.g. %2, %, %G0, %\uFF11\uFF12)
  if (INVALID_PERCENT_REGEX.test(trimmed)) {
    return false;
  }

  // 2. Reject percent-encoded control characters (%00-%1F, %7F, including %0d/%0a)
  if (ENCODED_CTRL_REGEX.test(trimmed)) {
    return false;
  }

  // 3. Reject protocol-relative URLs (e.g. //evil.example)
  if (trimmed.startsWith('//')) {
    return false;
  }

  // 4. Reject backslashes or percent-encoded backslashes (%5c / %5C)
  if (trimmed.includes('\\') || /%5c/i.test(trimmed)) {
    return false;
  }

  // 5. Reject parent-directory traversal and percent-encoded dots (even if whitespace stripped)
  const cleaned = trimmed.replace(/[\t\r\n]/g, '');
  if (/\.\./.test(cleaned) || /%2e/i.test(cleaned)) {
    return false;
  }

  // 6. Reject absolute URLs with schemes (http:, https:, javascript:, data:, etc.)
  if (SCHEME_REGEX.test(trimmed)) {
    return false;
  }

  // 7. Must begin with "/patient"
  if (!trimmed.startsWith('/patient')) {
    return false;
  }

  // 8. Reject double slashes anywhere in the path (e.g. /patient//evil.com)
  if (trimmed.includes('//')) {
    return false;
  }

  // 9. Character immediately following "/patient" must be end-of-string, '?', or '/'
  // This rejects "/patient.evil.com", "/patients", etc.
  const charAfter = trimmed.charAt('/patient'.length);
  if (charAfter !== '' && charAfter !== '?' && charAfter !== '/') {
    return false;
  }

  // 10. Re-validate decoded URI components to defeat nested/obfuscated encodings and double encoding
  try {
    const decoded = decodeURIComponent(trimmed);

    // Reject decoded control characters, Unicode whitespace, U+FEFF, and U+FFFD
    if (decoded.includes('\uFFFD') || decoded.includes('\uFEFF')) {
      return false;
    }
    // eslint-disable-next-line no-control-regex
    if (/[\x00-\x1F\x7F\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000\uFEFF\uFFFD]/.test(decoded)) {
      return false;
    }
    if (decoded.includes('\\') || decoded.startsWith('//') || decoded.includes('//')) {
      return false;
    }
    const decodedCleaned = decoded.replace(/[\t\r\n]/g, '');
    if (/\.\./.test(decodedCleaned)) {
      return false;
    }
    // Reject residual encoded controls, dots (%2e), backslashes (%5c), slashes (%2f)
    if (ENCODED_CTRL_REGEX.test(decoded) || /%2e/i.test(decoded) || /%5c/i.test(decoded) || /%2f/i.test(decoded)) {
      return false;
    }
    if (SCHEME_REGEX.test(decoded)) {
      return false;
    }
    if (!decoded.startsWith('/patient')) {
      return false;
    }
    const charAfterDecoded = decoded.charAt('/patient'.length);
    if (charAfterDecoded !== '' && charAfterDecoded !== '?' && charAfterDecoded !== '/') {
      return false;
    }

    // If decoded still contains '%', test for nested double-decoding attacks
    if (decoded.includes('%')) {
      if (INVALID_PERCENT_REGEX.test(decoded)) {
        return false;
      }
      try {
        const doubleDecoded = decodeURIComponent(decoded);
        if (doubleDecoded !== decoded) {
          if (doubleDecoded.includes('\uFFFD') || doubleDecoded.includes('\uFEFF')) {
            return false;
          }
          if (doubleDecoded.includes('%') && INVALID_PERCENT_REGEX.test(doubleDecoded)) {
            return false;
          }
          // eslint-disable-next-line no-control-regex
          if (/[\x00-\x1F\x7F\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000\uFEFF\uFFFD]/.test(doubleDecoded)) {
            return false;
          }
          if (doubleDecoded.includes('\\') || doubleDecoded.includes('//') ||
              /\.\./.test(doubleDecoded.replace(/[\t\r\n]/g, '')) ||
              SCHEME_REGEX.test(doubleDecoded) ||
              !doubleDecoded.startsWith('/patient')) {
            return false;
          }
        }
      } catch {
        return false;
      }
    }
  } catch {
    // Malformed percent encoding
    return false;
  }

  return true;
}

export function getSafePatientRedirect(redirect) {
  return isValidPatientRedirect(redirect) ? redirect.trim() : null;
}

const OAUTH_REDIRECT_KEY = 'oauth_patient_redirect';

export function saveOAuthRedirect(redirect) {
  const safe = getSafePatientRedirect(redirect);
  try {
    if (safe) {
      sessionStorage.setItem(OAUTH_REDIRECT_KEY, safe);
    } else {
      sessionStorage.removeItem(OAUTH_REDIRECT_KEY);
    }
  } catch {
    return;
  }
}

export function consumeOAuthRedirect() {
  try {
    const saved = sessionStorage.getItem(OAUTH_REDIRECT_KEY);
    sessionStorage.removeItem(OAUTH_REDIRECT_KEY);
    return getSafePatientRedirect(saved);
  } catch {
    return null;
  }
}

export function peekOAuthRedirect() {
  try {
    const saved = sessionStorage.getItem(OAUTH_REDIRECT_KEY);
    return getSafePatientRedirect(saved);
  } catch {
    return null;
  }
}

export function clearOAuthRedirect() {
  try {
    sessionStorage.removeItem(OAUTH_REDIRECT_KEY);
  } catch {
    return;
  }
}
