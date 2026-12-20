import { useCallback, useEffect, useRef, useState } from 'react';
import api from '../api/axios';
import { isApiId, requireJsonResponse, UnexpectedApiResponse } from '../api/responseValidation';
import { clearOAuthRedirect } from '../utils/patientRedirect';
import { AuthContext } from './useAuth';
import { createFormDrafts } from './formDrafts';

function readSession(response) {
  return requireJsonResponse(response, (data) => isApiId(data?.id)
    && typeof data.email === 'string' && ['ROLE_ADMIN', 'ROLE_DOCTOR', 'ROLE_PATIENT'].includes(data.role));
}

function sameUserIdentity(a, b) {
  return Boolean(a && b && a.id === b.id && a.email === b.email && a.role === b.role);
}

function postAuthBroadcast(type, activeChannel = null) {
  if (activeChannel) {
    try {
      activeChannel.postMessage({ type });
      return;
    } catch {
      // Fall through if channel closed
    }
  }
  if (typeof BroadcastChannel === 'undefined') {
    return;
  }
  try {
    const channel = new BroadcastChannel('hms-auth');
    channel.postMessage({ type });
    channel.close();
  } catch {
    // Ignore environments without BroadcastChannel support
  }
}

export function AuthProvider({ children }) {
  const [user, setUser] = useState(null);
  const [loading, setLoading] = useState(true);
  const [sessionExpired, setSessionExpired] = useState(false);
  const [authRedirectSuppressed, setAuthRedirectSuppressed] = useState(false);
  const [formDrafts] = useState(createFormDrafts);
  const currentUserRef = useRef(null);
  const broadcastChannelRef = useRef(null);
  const authEpochRef = useRef(0);

  const acceptSession = useCallback((nextUser) => {
    if (sameUserIdentity(currentUserRef.current, nextUser)) {
      return;
    }
    currentUserRef.current = nextUser;
    formDrafts.selectOwner(nextUser.id);
    api.startSession(nextUser.id);
    setAuthRedirectSuppressed(false);
    setUser(nextUser);
    setSessionExpired(false);
  }, [formDrafts]);

  const applySignedOut = useCallback(({ suppressRedirect = false, expired = false } = {}) => {
    currentUserRef.current = null;
    api.clearSession();
    clearOAuthRedirect();
    formDrafts.selectOwner(null);
    if (suppressRedirect) {
      setAuthRedirectSuppressed(true);
      setSessionExpired(false);
    } else if (expired) {
      setSessionExpired(true);
    }
    setUser(null);
  }, [formDrafts]);

  const clearAuthRedirectSuppression = useCallback(() => {
    setAuthRedirectSuppressed(false);
  }, []);

  const syncSession = useCallback(async ({ fromLogoutBroadcast = false, isActive = null } = {}) => {
    const requestEpoch = ++authEpochRef.current;
    try {
      const nextUser = readSession(await api.get('/auth/me', { skipSessionExpiry: true }));
      if ((isActive && !isActive()) || requestEpoch !== authEpochRef.current) {
        return null;
      }
      acceptSession(nextUser);
      return nextUser;
    } catch (error) {
      if ((isActive && !isActive()) || requestEpoch !== authEpochRef.current) {
        return null;
      }
      if (error.response?.status === 401) {
        const wasAuthenticated = currentUserRef.current !== null;
        applySignedOut({ suppressRedirect: fromLogoutBroadcast || wasAuthenticated });
        return null;
      }

      throw error;
    }
  }, [acceptSession, applySignedOut]);

  async function refreshUser() {
    const nextUser = await syncSession();
    if (nextUser) {
      postAuthBroadcast('logged-in', broadcastChannelRef.current);
    }
    return nextUser;
  }

  async function logout(onSessionCleared) {
    authEpochRef.current += 1;
    try {
      const response = await api.post('/auth/logout');
      if (response.status !== 204) throw new UnexpectedApiResponse();
    } catch (error) {
      if (error?.response?.status !== 401) {
        throw error;
      }
    }
    authEpochRef.current += 1;
    currentUserRef.current = null;
    api.clearSession();
    clearOAuthRedirect();
    formDrafts.selectOwner(null);
    setAuthRedirectSuppressed(true);
    setSessionExpired(false);
    if (typeof onSessionCleared === 'function') {
      onSessionCleared();
    }
    setUser(null);
    postAuthBroadcast('logged-out', broadcastChannelRef.current);
  }

  useEffect(() => {
    let ignore = false;
    const isActive = () => !ignore;
    const unsubscribe = api.onSessionExpired(() => {
      authEpochRef.current += 1;
      applySignedOut({ expired: true });
    });

    async function checkSession() {
      try {
        const nextUser = await syncSession({ isActive });
        if (!ignore && nextUser) {
          postAuthBroadcast('logged-in', broadcastChannelRef.current);
        }
      } catch (error) {
        if (!ignore) {
          console.error('Unable to check login session:', error);
        }
      } finally {
        if (!ignore) {
          setLoading(false);
        }
      }
    }

    checkSession();

    let channel = null;
    if (typeof BroadcastChannel !== 'undefined') {
      try {
        channel = new BroadcastChannel('hms-auth');
        broadcastChannelRef.current = channel;
        channel.onmessage = (event) => {
          if (ignore) return;
          if (event?.data?.type === 'logged-out') {
            syncSession({ fromLogoutBroadcast: true }).catch(() => {});
          } else if (event?.data?.type === 'logged-in') {
            syncSession().catch(() => {});
          }
        };
      } catch {
        channel = null;
        broadcastChannelRef.current = null;
      }
    }

    const handleVisibilityChange = () => {
      if (!ignore && typeof document !== 'undefined' && document.visibilityState === 'visible') {
        syncSession().catch(() => {});
      }
    };
    if (typeof document !== 'undefined' && typeof document.addEventListener === 'function') {
      document.addEventListener('visibilitychange', handleVisibilityChange);
    }

    return () => {
      ignore = true;
      unsubscribe();
      if (broadcastChannelRef.current === channel) {
        broadcastChannelRef.current = null;
      }
      if (channel) {
        channel.close();
      }
      if (typeof document !== 'undefined' && typeof document.removeEventListener === 'function') {
        document.removeEventListener('visibilitychange', handleVisibilityChange);
      }
    };
  }, [applySignedOut, syncSession]);

  return (
    <AuthContext.Provider
      value={{
        user,
        loading,
        sessionExpired,
        authRedirectSuppressed,
        clearAuthRedirectSuppression,
        refreshUser,
        logout,
        formDrafts,
      }}
    >
      {children}
    </AuthContext.Provider>
  );
}

export default AuthProvider;
