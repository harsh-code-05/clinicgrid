import { Fragment, useEffect } from 'react';
import { Navigate, useLocation } from 'react-router-dom';
import { useAuth } from '../context/useAuth';
import { clearOAuthRedirect, isValidPatientRedirect } from '../utils/patientRedirect';

/**
 * Normalizes a backend role string by stripping the "ROLE_" prefix
 * so that both "ROLE_PATIENT" and "PATIENT" match uniformly.
 */
function normalizeRole(role) {
  if (typeof role !== 'string') return '';
  return role.replace(/^ROLE_/i, '').toUpperCase();
}

/**
 * Route guard component.
 *
 * Props:
 *   allowedRoles – optional array of role strings (e.g. ["ADMIN", "DOCTOR"]).
 *                  When omitted, any authenticated user may access the route.
 *   children     – the protected content to render.
 */
export default function ProtectedRoute({ allowedRoles, children }) {
  const { user, loading, authRedirectSuppressed } = useAuth();
  const location = useLocation();

  useEffect(() => {
    if (user) {
      clearOAuthRedirect();
    }
  }, [user]);

  if (loading) {
    return <div>Loading…</div>;
  }

  if (!user) {
    if (authRedirectSuppressed) {
      return <Navigate to="/login" replace />;
    }
    const target = (location?.pathname || '') + (location?.search || '');
    const safeTarget = isValidPatientRedirect(target) ? target : null;
    const loginUrl = safeTarget ? `/login?redirect=${encodeURIComponent(safeTarget)}` : '/login';
    return <Navigate to={loginUrl} replace />;
  }

  if (allowedRoles && allowedRoles.length > 0) {
    const userRole = normalizeRole(user.role);
    const permitted = allowedRoles.some(
      (role) => normalizeRole(role) === userRole,
    );

    if (!permitted) {
      return <Navigate to="/unauthorized" replace />;
    }
  }

  return <Fragment key={user.id}>{children}</Fragment>;
}
