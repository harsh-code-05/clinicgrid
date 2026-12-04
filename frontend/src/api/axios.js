
import axios from 'axios';
import { isValidPatientRedirect } from '../utils/patientRedirect.js';
import { configureSchedulingZone } from '../utils/schedulingDate.js';

export function resolveApiBaseUrl(rawUrl = (typeof import.meta !== 'undefined' ? import.meta.env?.VITE_API_BASE_URL : undefined)) {
  if (typeof rawUrl !== 'string') {
    return '/api';
  }
  const trimmed = rawUrl.trim();
  if (!trimmed) {
    return '/api';
  }
  const stripped = trimmed.replace(/\/+$/, '');
  return stripped || '/api';
}

export function resolveOAuthLoginUrl(
  rawBaseUrl = (typeof import.meta !== 'undefined' ? import.meta.env?.VITE_API_BASE_URL : undefined),
  redirectPath = undefined,
) {
  const resolved = resolveApiBaseUrl(rawBaseUrl);
  let baseOAuthUrl = '/oauth2/authorization/google';
  if (/^https?:\/\//i.test(resolved)) {
    try {
      const url = new URL(resolved);
      baseOAuthUrl = `${url.origin}/oauth2/authorization/google`;
    } catch {
      // fallback
    }
  }
  if (typeof redirectPath === 'string' && redirectPath.trim() && isValidPatientRedirect(redirectPath)) {
    const trimmed = redirectPath.trim();
    baseOAuthUrl += (baseOAuthUrl.includes('?') ? '&' : '?') + `redirect=${encodeURIComponent(trimmed)}`;
  }
  return baseOAuthUrl;
}

export function createApiClient(adapter, baseURL = resolveApiBaseUrl()) {
  const client = axios.create({
    baseURL,
    allowAbsoluteUrls: false,
    withCredentials: true,
    headers: { 'Content-Type': 'application/json' },
    adapter,
  });

  let tokenRequest;
  let tokenRequestSession;
  let session;
  let sessionAccountId;
  const expiryListeners = new Set();

  client.startSession = (accountId = undefined) => {
    session = Symbol();
    sessionAccountId = accountId != null ? accountId : undefined;
    tokenRequest = undefined;
    tokenRequestSession = undefined;
  };
  client.clearSession = () => {
    session = undefined;
    sessionAccountId = undefined;
    tokenRequest = undefined;
    tokenRequestSession = undefined;
  };
  client.onSessionExpired = (listener) => {
    expiryListeners.add(listener);
    return () => { expiryListeners.delete(listener); };
  };

  client.interceptors.request.use(async (config) => {
    config.appSession = session;
    if (['get', 'head', 'options', 'trace'].includes(config.method?.toLowerCase())) {
      return config;
    }

    // Share concurrent bootstraps within the same session, and never reuse across session changes.
    if (!tokenRequest || tokenRequestSession !== config.appSession) {
      const pendingToken = client.get('/auth/csrf').finally(() => {
        if (tokenRequest === pendingToken) {
          tokenRequest = undefined;
          tokenRequestSession = undefined;
        }
      });
      tokenRequest = pendingToken;
      tokenRequestSession = config.appSession;
    }
    const { data } = await tokenRequest;
    if (data?.schedulingZoneId) {
      configureSchedulingZone(data.schedulingZoneId);
    }
    if (config.appSession !== session) {
      throw new Error('Your session changed. Please sign in and try again.');
    }
    if (data?.headerName !== 'X-CSRF-TOKEN' || typeof data.token !== 'string' || !data.token) {
      throw new Error('Unable to obtain a CSRF token.');
    }
    if (sessionAccountId != null && data?.accountId != null
        && Number(data.accountId) !== Number(sessionAccountId)) {
      if (session && config.appSession === session) {
        client.clearSession();
        expiryListeners.forEach((listener) => listener());
      }
      throw new Error('Your signed-in account changed. Please sign in and try again.');
    }
    config.headers.set(data.headerName, data.token);
    return config;
  });

  client.interceptors.response.use((response) => {
    const headerZone = response?.headers?.get?.('x-hms-scheduling-zone')
      ?? response?.headers?.['x-hms-scheduling-zone'];
    const bodyZone = response?.data && typeof response.data === 'object' ? response.data.schedulingZoneId : undefined;
    if (typeof headerZone === 'string' && headerZone.trim()) {
      configureSchedulingZone(headerZone);
    } else if (typeof bodyZone === 'string' && bodyZone.trim()) {
      configureSchedulingZone(bodyZone);
    }
    return response;
  });

  client.interceptors.response.use(undefined, (error) => {
    if (error.response?.status === 401 && error.config?.url !== '/auth/login'
        && !error.config?.skipSessionExpiry
        && session && error.config?.appSession === session) {
      client.clearSession();
      expiryListeners.forEach((listener) => listener());
    }
    return Promise.reject(error);
  });

  return client;
}

export default createApiClient();
