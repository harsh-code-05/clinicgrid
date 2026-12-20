/**
 * Normalizes backend role strings (e.g., "ROLE_PATIENT" or "PATIENT")
 * and maps verified roles to their portal labels and routes.
 */
export function normalizeRole(role) {
  if (typeof role !== 'string') {
    return '';
  }
  return role.trim().replace(/^ROLE_/i, '').toUpperCase();
}

const PORTAL_BY_ROLE = {
  PATIENT: { role: 'PATIENT', label: 'Patient Portal', path: '/patient' },
  DOCTOR: { role: 'DOCTOR', label: 'Doctor Portal', path: '/doctor' },
  ADMIN: { role: 'ADMIN', label: 'Admin Portal', path: '/admin' },
};

/**
 * Returns the portal destination metadata for a verified role, or null if unknown.
 */
export function getPortalForRole(role) {
  const normalized = normalizeRole(role);
  return PORTAL_BY_ROLE[normalized] ?? null;
}
