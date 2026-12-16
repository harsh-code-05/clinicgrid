import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { transformWithOxc } from 'vite';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const frontendRoot = path.resolve(__dirname, '..');

function h(type, props, ...children) {
  const flatChildren = [];
  const append = (item) => {
    if (Array.isArray(item)) {
      item.forEach(append);
    } else if (item !== null && item !== undefined && typeof item !== 'boolean') {
      flatChildren.push(item);
    }
  };
  children.forEach(append);
  return {
    type,
    props: { ...(props || {}), children: flatChildren },
  };
}

const Fragment = Symbol.for('clinicgrid.test.fragment');

function renderTree(node) {
  if (node === null || node === undefined || typeof node === 'boolean') return null;
  if (typeof node === 'string' || typeof node === 'number') return String(node);
  if (Array.isArray(node)) return node.map(renderTree).filter((child) => child !== null);
  if (typeof node.type === 'function') {
    return renderTree(node.type({ ...node.props }));
  }
  return {
    type: node.type,
    props: node.props,
    children: (node.props?.children || []).map(renderTree).filter((child) => child !== null),
  };
}

function findNodes(tree, predicate) {
  const matches = [];
  const visit = (node) => {
    if (!node || typeof node !== 'object') return;
    if (Array.isArray(node)) {
      node.forEach(visit);
      return;
    }
    if (predicate(node)) matches.push(node);
    if (Array.isArray(node.children)) node.children.forEach(visit);
  };
  visit(tree);
  return matches;
}

function nodeText(node) {
  if (node === null || node === undefined) return '';
  if (typeof node === 'string' || typeof node === 'number') return String(node);
  if (Array.isArray(node)) return node.map(nodeText).join('');
  if (Array.isArray(node.children)) return node.children.map(nodeText).join('');
  return '';
}

function stripEsmModuleWrapper(code) {
  return code
    .replace(/^\s*import\s+[\s\S]*?from\s+['"][^'"]+['"];?\s*$/gm, '')
    .replace(/^\s*import\s+['"][^'"]+['"];?\s*$/gm, '')
    .replace(/^\s*export\s+default\s+function\s+/gm, 'function ')
    .replace(/^\s*export\s+function\s+/gm, 'function ')
    .replace(/^\s*export\s+default\s+[^;]+;\s*$/gm, '');
}

async function compileJsxFile(relativePath, scope = {}, exportNames = []) {
  const fullPath = path.join(frontendRoot, relativePath);
  const source = fs.readFileSync(fullPath, 'utf8');
  const transformed = await transformWithOxc(source, fullPath, {
    lang: 'jsx',
    jsx: {
      runtime: 'classic',
      pragma: 'h',
      pragmaFrag: 'Fragment',
    },
  });
  const body = stripEsmModuleWrapper(transformed.code);
  const exportsObj = {};
  const namesToBind = Array.from(new Set(exportNames));
  const exportAssignment = namesToBind
    .map((name) => `if (typeof ${name} !== 'undefined') __exports.${name} = ${name};`)
    .join('\n');

  const sandbox = {
    h,
    Fragment,
    console,
    Promise,
    Set,
    Map,
    URLSearchParams,
    Error,
    setTimeout,
    clearTimeout,
    ...scope,
    __exports: exportsObj,
  };
  vm.createContext(sandbox);
  vm.runInContext(`${body}\n${exportAssignment}`, sandbox, { filename: fullPath });
  return exportsObj;
}

function createReactHookHarness() {
  const stateValues = [];
  const refValues = [];
  const callbackValues = [];
  const effectRecords = [];
  let stateCursor = 0;
  let refCursor = 0;
  let callbackCursor = 0;
  let effectCursor = 0;
  let contextValues = new Map();

  function beginRender(customContextValues) {
    stateCursor = 0;
    refCursor = 0;
    callbackCursor = 0;
    effectCursor = 0;
    if (customContextValues) {
      contextValues = customContextValues;
    }
  }

  function depsChanged(prevDeps, nextDeps) {
    if (!prevDeps || !nextDeps) return true;
    if (prevDeps.length !== nextDeps.length) return true;
    return prevDeps.some((value, idx) => !Object.is(value, nextDeps[idx]));
  }

  function useState(initial) {
    const idx = stateCursor++;
    if (!(idx in stateValues)) {
      stateValues[idx] = typeof initial === 'function' ? initial() : initial;
    }
    const setState = (updater) => {
      stateValues[idx] =
        typeof updater === 'function' ? updater(stateValues[idx]) : updater;
    };
    return [stateValues[idx], setState];
  }

  function useRef(initial) {
    const idx = refCursor++;
    if (!(idx in refValues)) {
      refValues[idx] = { current: initial };
    }
    return refValues[idx];
  }

  function useCallback(fn, deps) {
    const idx = callbackCursor++;
    const existing = callbackValues[idx];
    if (!existing || depsChanged(existing.deps, deps)) {
      callbackValues[idx] = { fn, deps };
    }
    return callbackValues[idx].fn;
  }

  function useEffect(effectFn, deps) {
    const idx = effectCursor++;
    const existing = effectRecords[idx];
    if (!existing || depsChanged(existing.deps, deps)) {
      if (existing && typeof existing.cleanup === 'function') {
        existing.cleanup();
      }
      effectRecords[idx] = { effectFn, deps, cleanup: null, pending: true };
    }
  }

  function flushEffects() {
    for (let idx = 0; idx < effectRecords.length; idx += 1) {
      const record = effectRecords[idx];
      if (record && record.pending) {
        record.pending = false;
        const cleanup = record.effectFn();
        record.cleanup = typeof cleanup === 'function' ? cleanup : null;
      }
    }
  }

  function unmountEffects() {
    for (let idx = 0; idx < effectRecords.length; idx += 1) {
      const record = effectRecords[idx];
      if (record && typeof record.cleanup === 'function') {
        record.cleanup();
        record.cleanup = null;
      }
    }
  }

  function useContext(ctx) {
    return contextValues.has(ctx) ? contextValues.get(ctx) : ctx?.defaultValue;
  }

  return {
    hooks: { useState, useRef, useCallback, useEffect, useContext },
    beginRender,
    flushEffects,
    unmountEffects,
  };
}

function createSharedBroadcastBus() {
  const listeners = new Set();
  return class MockBroadcastChannel {
    constructor(name) {
      this.name = name;
      this.onmessage = null;
      this.closed = false;
      listeners.add(this);
    }

    postMessage(data) {
      for (const peer of listeners) {
        if (peer !== this && !peer.closed && peer.name === this.name && typeof peer.onmessage === 'function') {
          peer.onmessage({ data });
        }
      }
    }

    close() {
      this.closed = true;
      listeners.delete(this);
    }
  };
}

function createDocumentVisibilityMock() {
  const listeners = new Map();
  return {
    visibilityState: 'hidden',
    addEventListener(type, fn) {
      if (!listeners.has(type)) listeners.set(type, new Set());
      listeners.get(type).add(fn);
    },
    removeEventListener(type, fn) {
      listeners.get(type)?.delete(fn);
    },
    dispatchVisibility(nextState) {
      this.visibilityState = nextState;
      for (const fn of listeners.get('visibilitychange') || []) {
        fn();
      }
    },
    listenerCount(type) {
      return listeners.get(type)?.size || 0;
    },
  };
}

function resolveOAuthLoginUrlHelper(baseUrl = '', redirectPath = null) {
  const safeRedirect = typeof redirectPath === 'string' && redirectPath.trim() ? redirectPath.trim() : null;
  const normalizedBase = typeof baseUrl === 'string' && baseUrl.trim() ? baseUrl.trim().replace(/\/+$/, '') : '';
  const suffix = safeRedirect
    ? `/oauth2/authorization/google?redirect=${encodeURIComponent(safeRedirect)}`
    : '/oauth2/authorization/google';
  return `${normalizedBase}${suffix}`;
}

test('authPortal resolves canonical role names and portals strictly by backend role', async () => {
  const mod = await import(pathToFileURL(path.join(frontendRoot, 'src/utils/authPortal.js')).href);

  assert.equal(mod.normalizeRole('PATIENT'), 'PATIENT');
  assert.equal(mod.normalizeRole(' ROLE_DOCTOR '), 'DOCTOR');
  assert.equal(mod.normalizeRole('admin'), 'ADMIN');
  assert.equal(mod.normalizeRole(''), '');
  assert.equal(mod.normalizeRole(null), '');

  assert.deepEqual(mod.getPortalForRole('PATIENT'), {
    role: 'PATIENT',
    path: '/patient',
    label: 'Patient Portal',
  });
  assert.deepEqual(mod.getPortalForRole('DOCTOR'), {
    role: 'DOCTOR',
    path: '/doctor',
    label: 'Doctor Portal',
  });
  assert.deepEqual(mod.getPortalForRole('ROLE_ADMIN'), {
    role: 'ADMIN',
    path: '/admin',
    label: 'Admin Portal',
  });
  assert.equal(mod.getPortalForRole('GUEST'), null);
  assert.equal(mod.getPortalForRole(undefined), null);
});

test('PublicHeader renders unauthenticated Log In & Sign Up, authenticated role portals + Sign Out, and loading placeholder without trusting localStorage', async () => {
  const portalMod = await import(pathToFileURL(path.join(frontendRoot, 'src/utils/authPortal.js')).href);

  async function renderPublicHeaderWithAuth(authValue, pathname = '/') {
    const harness = createReactHookHarness();
    const navigations = [];
    const AuthContext = { defaultValue: null };
    const ctxMap = new Map([[AuthContext, authValue]]);

    const mockLocalStorage = {
      getItem: () => JSON.stringify({ role: 'ADMIN', id: 999 }),
    };

    const { PublicHeader } = await compileJsxFile(
      'src/components/PublicLayout.jsx',
      {
        ...harness.hooks,
        Link: ({ to, children, ...rest }) => h('a', { href: to, ...rest }, children),
        useMatch: (pattern) => pathname === pattern,
        useNavigate: () => (to, opts) => navigations.push({ to, opts }),
        useSearchParams: () => [new URLSearchParams('')],
        AuthContext,
        getPortalForRole: portalMod.getPortalForRole,
        logoMark: 'hms-cross.svg',
        localStorage: mockLocalStorage,
      },
      ['PublicHeader']
    );

    const renderNow = () => {
      harness.beginRender(ctxMap);
      const vnode = PublicHeader({});
      harness.flushEffects();
      return renderTree(vnode);
    };

    const tree = renderNow();
    return { tree, renderNow, navigations, harness };
  }

  // Scenario 1: Unauthenticated visitor sees Log In + Sign Up even if localStorage has bogus data
  const unauth = await renderPublicHeaderWithAuth({
    user: null,
    loading: false,
    logout: async () => {},
    authRedirectSuppressed: false,
    clearAuthRedirectSuppression: () => {},
  });
  const unauthActions = findNodes(unauth.tree, (n) => n.props?.className === 'public-header__actions')[0];
  assert.ok(unauthActions, 'Desktop actions container must render');
  assert.ok(nodeText(unauthActions).includes('Log In'));
  assert.ok(nodeText(unauthActions).includes('Sign Up'));
  assert.equal(nodeText(unauthActions).includes('Portal'), false);
  assert.equal(nodeText(unauthActions).includes('Sign Out'), false);
  const loginLink = findNodes(unauthActions, (n) => n.type === 'a' && nodeText(n) === 'Log In')[0];
  assert.equal(loginLink.props.href, '/login');
  const signUpBtn = findNodes(unauthActions, (n) => n.type === 'button' && nodeText(n) === 'Sign Up')[0];
  signUpBtn.props.onClick();
  assert.deepEqual(unauth.navigations, [{ to: '/register/patient', opts: undefined }]);

  // Scenario 2: Authenticated Patient sees Patient Portal + Sign Out (never Log In / Sign Up)
  let patientLogoutCalls = [];
  const patient = await renderPublicHeaderWithAuth({
    user: { id: 101, role: 'ROLE_PATIENT', email: 'pat@example.com' },
    loading: false,
    logout: async (...args) => {
      patientLogoutCalls.push(args);
    },
    authRedirectSuppressed: false,
    clearAuthRedirectSuppression: () => {},
  });
  const patientActions = findNodes(patient.tree, (n) => n.props?.className === 'public-header__actions')[0];
  assert.ok(nodeText(patientActions).includes('Patient Portal'));
  assert.ok(nodeText(patientActions).includes('Sign Out'));
  assert.equal(nodeText(patientActions).includes('Log In'), false);
  assert.equal(nodeText(patientActions).includes('Sign Up'), false);
  const patientPortalLink = findNodes(patientActions, (n) => n.type === 'a')[0];
  assert.equal(patientPortalLink.props.href, '/patient');
  const mobileAuth = findNodes(patient.tree, (n) => n.props?.className === 'public-nav__auth')[0];
  assert.ok(nodeText(mobileAuth).includes('Patient Portal'));
  assert.ok(nodeText(mobileAuth).includes('Sign Out'));
  const patientSignOutBtn = findNodes(patientActions, (n) => n.type === 'button' && nodeText(n) === 'Sign Out')[0];
  await patientSignOutBtn.props.onClick();
  assert.equal(patientLogoutCalls.length, 1);
  assert.equal(patientLogoutCalls[0].length, 0);
  assert.deepEqual(patient.navigations, []);

  // Scenario 3: Authenticated Doctor sees Doctor Portal + Sign Out; Admin sees Admin Portal + Sign Out
  const doctor = await renderPublicHeaderWithAuth({
    user: { id: 202, role: 'DOCTOR', email: 'doc@example.com' },
    loading: false,
    logout: async () => {},
    authRedirectSuppressed: false,
    clearAuthRedirectSuppression: () => {},
  });
  const docActions = findNodes(doctor.tree, (n) => n.props?.className === 'public-header__actions')[0];
  assert.ok(nodeText(docActions).includes('Doctor Portal'));
  assert.ok(nodeText(docActions).includes('Sign Out'));
  assert.equal(nodeText(docActions).includes('Log In'), false);
  assert.equal(findNodes(docActions, (n) => n.type === 'a')[0].props.href, '/doctor');

  const admin = await renderPublicHeaderWithAuth({
    user: { id: 1, role: 'ADMIN' },
    loading: false,
    logout: async () => {},
    authRedirectSuppressed: false,
    clearAuthRedirectSuppression: () => {},
  });
  const adminActions = findNodes(admin.tree, (n) => n.props?.className === 'public-header__actions')[0];
  assert.equal(findNodes(adminActions, (n) => n.type === 'a')[0].props.href, '/admin');
  assert.ok(nodeText(adminActions).includes('Admin Portal'));

  // Scenario 4: While loading is true, neither Log In/Sign Up nor portal links flicker
  const loadingState = await renderPublicHeaderWithAuth({
    user: null,
    loading: true,
    logout: async () => {},
    authRedirectSuppressed: false,
    clearAuthRedirectSuppression: () => {},
  });
  const loadingActions = findNodes(loadingState.tree, (n) => n.props?.className === 'public-header__actions')[0];
  assert.equal(nodeText(loadingActions).includes('Log In'), false);
  assert.equal(nodeText(loadingActions).includes('Sign Up'), false);
  assert.equal(nodeText(loadingActions).includes('Portal'), false);
  assert.equal(nodeText(loadingActions).includes('Sign Out'), false);
  const loadingSpinner = findNodes(
    loadingActions,
    (n) => n.props?.className === 'public-header__auth-loading' && n.props?.['aria-busy'] === 'true'
  );
  assert.equal(loadingSpinner.length, 1);

  // PublicHeader outside AuthProvider safely defaults to unauthenticated
  const outside = await renderPublicHeaderWithAuth(null);
  assert.ok(nodeText(outside.tree).includes('Log In'));
  assert.ok(nodeText(outside.tree).includes('Sign Up'));

  // Logout failure renders visible role="alert" feedback in header
  const failing = await renderPublicHeaderWithAuth({
    user: { id: 303, role: 'ROLE_DOCTOR', email: 'doc303@example.com' },
    loading: false,
    logout: async () => {
      throw new Error('Network unavailable');
    },
    authRedirectSuppressed: false,
    clearAuthRedirectSuppression: () => {},
  });
  const docMobileAuth = findNodes(failing.tree, (n) => n.props?.className === 'public-nav__auth')[0];
  assert.ok(nodeText(docMobileAuth).includes('Doctor Portal'));
  assert.ok(nodeText(docMobileAuth).includes('Sign Out'));
  const failSignOutBtn = findNodes(failing.tree, (n) => n.type === 'button' && nodeText(n) === 'Sign Out')[0];
  await failSignOutBtn.props.onClick();
  const afterFailTree = failing.renderNow();
  const alertNode = findNodes(afterFailTree, (n) => n.props?.role === 'alert')[0];
  assert.ok(alertNode && nodeText(alertNode).includes('Unable to sign out'), 'Failed logout must show user alert');
});

test('AuthProvider + ProtectedRoute + Dashboards clear session synchronously before unsetting user, prevent /login?redirect carryover on logout, and preserve BUG-17 deep-links', async () => {
  const { createFormDrafts } = await import(
    pathToFileURL(path.join(frontendRoot, 'src/context/formDrafts.js')).href
  );
  const redirectMod = await import(
    pathToFileURL(path.join(frontendRoot, 'src/utils/patientRedirect.js')).href
  );
  const validationMod = await import(
    pathToFileURL(path.join(frontendRoot, 'src/api/responseValidation.js')).href
  );

  const store = new Map();
  globalThis.sessionStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: (k) => store.delete(k),
    clear: () => store.clear(),
  };

  const harness = createReactHookHarness();
  const AuthContext = {
    Provider: ({ value, children }) => h('AuthContextProvider', { value }, children),
  };

  let backendUser = { id: 77, role: 'ROLE_PATIENT', email: 'pat77@example.com' };
  const apiCalls = [];
  let sessionClearedCalls = 0;
  const mockApi = {
    async get(url) {
      apiCalls.push(['GET', url]);
      if (!backendUser) {
        const err = new Error('Unauthorized');
        err.response = { status: 401 };
        throw err;
      }
      return { data: backendUser, headers: { 'content-type': 'application/json' } };
    },
    async post(url) {
      apiCalls.push(['POST', url]);
      if (url === '/auth/logout') {
        backendUser = null;
        return { status: 204 };
      }
      return { status: 200 };
    },
    clearSession() {
      sessionClearedCalls += 1;
    },
    startSession() {},
    onSessionExpired() {
      return () => {};
    },
  };

  const BroadcastChannelMock = createSharedBroadcastBus();
  const docMock = createDocumentVisibilityMock();

  const { AuthProvider } = await compileJsxFile(
    'src/context/AuthContext.jsx',
    {
      ...harness.hooks,
      api: mockApi,
      isApiId: validationMod.isApiId,
      requireJsonResponse: validationMod.requireJsonResponse,
      UnexpectedApiResponse: validationMod.UnexpectedApiResponse,
      AuthContext,
      createFormDrafts,
      clearOAuthRedirect: redirectMod.clearOAuthRedirect,
      BroadcastChannel: BroadcastChannelMock,
      document: docMock,
    },
    ['AuthProvider']
  );

  harness.beginRender();
  let rendered = AuthProvider({ children: 'app' });
  harness.flushEffects();
  await new Promise((r) => setTimeout(r, 20));

  harness.beginRender();
  rendered = AuthProvider({ children: 'app' });
  let authValue = rendered.props.value;
  assert.equal(authValue.loading, false);
  assert.deepEqual(authValue.user, { id: 77, role: 'ROLE_PATIENT', email: 'pat77@example.com' });
  assert.equal(authValue.authRedirectSuppressed, false);

  authValue.formDrafts.save(77, 'booking', { reason: 'checkup' });
  redirectMod.saveOAuthRedirect('/patient?doctorId=9');
  assert.equal(authValue.formDrafts.get(77, 'booking').reason, 'checkup');
  assert.equal(redirectMod.peekOAuthRedirect(), '/patient?doctorId=9');

  const navigations = [];
  let authAtNavigationTime;
  await authValue.logout(() => {
    authAtNavigationTime = 'navigated-before-null-rerender';
    navigations.push('/login');
  });

  harness.beginRender();
  rendered = AuthProvider({ children: 'app' });
  authValue = rendered.props.value;

  assert.equal(authAtNavigationTime, 'navigated-before-null-rerender');
  assert.deepEqual(navigations, ['/login']);
  assert.equal(authValue.user, null);
  assert.equal(authValue.authRedirectSuppressed, true);
  assert.equal(authValue.sessionExpired, false);
  assert.equal(sessionClearedCalls, 1);
  assert.equal(redirectMod.peekOAuthRedirect(), null);
  assert.equal(authValue.formDrafts.get(77, 'booking'), undefined);
  assert.ok(apiCalls.some(([m, u]) => m === 'POST' && u === '/auth/logout'));

  // Scenario 7: Backend session is invalidated (GET /api/auth/me -> 401)
  await assert.rejects(() => mockApi.get('/auth/me'), (e) => e.response?.status === 401);

  const compileProtected = async (currentAuth, pathname, search, allowedRoles) => {
    const protHarness = createReactHookHarness();
    const { ProtectedRoute } = await compileJsxFile(
      'src/components/ProtectedRoute.jsx',
      {
        ...protHarness.hooks,
        Navigate: ({ to, replace, state }) => h('Navigate', { to, replace, state }),
        useLocation: () => ({ pathname, search }),
        useAuth: () => currentAuth,
        clearOAuthRedirect: redirectMod.clearOAuthRedirect,
        isValidPatientRedirect: redirectMod.isValidPatientRedirect,
        normalizeRole: (r) => (typeof r === 'string' ? r.trim().replace(/^ROLE_/i, '').toUpperCase() : ''),
      },
      ['ProtectedRoute']
    );
    protHarness.beginRender();
    const tree = renderTree(ProtectedRoute({ allowedRoles, children: 'secret' }));
    protHarness.flushEffects();
    return tree;
  };

  // Scenario 5: Patient on /patient after logout -> bare /login
  const afterPatientLogout = await compileProtected(authValue, '/patient', '', ['PATIENT']);
  assert.equal(afterPatientLogout.type, 'Navigate');
  assert.equal(afterPatientLogout.props.to, '/login');

  // Scenario 6: Doctor on /doctor after logout -> bare /login
  const afterDoctorLogout = await compileProtected(authValue, '/doctor', '', ['DOCTOR']);
  assert.equal(afterDoctorLogout.type, 'Navigate');
  assert.equal(afterDoctorLogout.props.to, '/login');

  // Scenario 8 & 9: Clearing authRedirectSuppressed when /login mounts restores BUG-17 deep-link capture
  authValue.clearAuthRedirectSuppression();
  harness.beginRender();
  rendered = AuthProvider({ children: 'app' });
  authValue = rendered.props.value;
  assert.equal(authValue.authRedirectSuppressed, false);

  const directDeepLink = await compileProtected(authValue, '/patient', '?doctorId=42', ['PATIENT']);
  assert.equal(directDeepLink.type, 'Navigate');
  assert.equal(directDeepLink.props.to, '/login?redirect=%2Fpatient%3FdoctorId%3D42');

  // Scenario 8 continued: subsequent login refreshes user from /api/auth/me
  backendUser = { id: 88, role: 'ROLE_DOCTOR', email: 'doc88@example.com' };
  const refreshed = await authValue.refreshUser();
  assert.equal(refreshed.role, 'ROLE_DOCTOR');
  harness.beginRender();
  rendered = AuthProvider({ children: 'app' });
  authValue = rendered.props.value;
  assert.deepEqual(authValue.user, { id: 88, role: 'ROLE_DOCTOR', email: 'doc88@example.com' });
  assert.equal(authValue.authRedirectSuppressed, false);

  // Verify ProtectedRoute keys subtree by user.id so same-role account switch cleanly remounts
  const authedDoctor = await compileProtected(authValue, '/doctor', '', ['DOCTOR']);
  assert.equal(authedDoctor.type, Fragment);
  assert.equal(authedDoctor.props.key, 88);
  assert.deepEqual(authedDoctor.children, ['secret']);

  const authedOtherDoctor = await compileProtected(
    { ...authValue, user: { id: 89, role: 'ROLE_DOCTOR', email: 'doc89@example.com' } },
    '/doctor',
    '',
    ['DOCTOR']
  );
  assert.equal(authedOtherDoctor.props.key, 89);
  assert.notEqual(authedOtherDoctor.props.key, authedDoctor.props.key);

  harness.unmountEffects();
  assert.equal(docMock.listenerCount('visibilitychange'), 0);
  delete globalThis.sessionStorage;
});

test('LoginPage clears suppression on unauthenticated mount and builds clean OAuth URL after logout while preserving explicit deep-links', async () => {
  const redirectMod = await import(
    pathToFileURL(path.join(frontendRoot, 'src/utils/patientRedirect.js')).href
  );
  const validationMod = await import(
    pathToFileURL(path.join(frontendRoot, 'src/api/responseValidation.js')).href
  );

  const store = new Map();
  globalThis.sessionStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: (k) => store.delete(k),
    clear: () => store.clear(),
  };

  async function renderLoginWithSearch(searchString) {
    const harness = createReactHookHarness();
    let clearCalled = 0;
    const params = new URLSearchParams(searchString);
    const { LoginPage } = await compileJsxFile(
      'src/pages/LoginPage.jsx',
      {
        ...harness.hooks,
        Link: ({ to, children, ...rest }) => h('a', { href: to, ...rest }, children),
        Navigate: ({ to, replace }) => h('Navigate', { to, replace }),
        useNavigate: () => () => {},
        useSearchParams: () => [params],
        api: {},
        resolveOAuthLoginUrl: resolveOAuthLoginUrlHelper,
        mutationErrorMessage: validationMod.mutationErrorMessage,
        requireJsonResponse: validationMod.requireJsonResponse,
        useAuth: () => ({
          user: null,
          loading: false,
          sessionExpired: false,
          refreshUser: async () => null,
          clearAuthRedirectSuppression: () => {
            clearCalled += 1;
          },
        }),
        getSafePatientRedirect: redirectMod.getSafePatientRedirect,
        saveOAuthRedirect: redirectMod.saveOAuthRedirect,
        clearOAuthRedirect: redirectMod.clearOAuthRedirect,
        consumeOAuthRedirect: redirectMod.consumeOAuthRedirect,
      },
      ['LoginPage']
    );

    harness.beginRender();
    const vnode = LoginPage({});
    harness.flushEffects();
    return { tree: renderTree(vnode), clearCalled };
  }

  // After logout: bare /login -> clearAuthRedirectSuppression called & Google OAuth href has NO ?redirect=
  const bareLogin = await renderLoginWithSearch('');
  assert.equal(bareLogin.clearCalled, 1);
  const bareGoogleBtn = findNodes(bareLogin.tree, (n) => n.type === 'a' && nodeText(n).includes('Sign in with Google'))[0];
  assert.equal(bareGoogleBtn.props.href, '/oauth2/authorization/google');

  // Deep-link to /login?redirect=/patient?doctorId=42 still preserves redirect in OAuth link
  const deepLogin = await renderLoginWithSearch('?redirect=%2Fpatient%3FdoctorId%3D42');
  const deepGoogleBtn = findNodes(deepLogin.tree, (n) => n.type === 'a' && nodeText(n).includes('Sign in with Google'))[0];
  assert.equal(
    deepGoogleBtn.props.href,
    '/oauth2/authorization/google?redirect=%2Fpatient%3FdoctorId%3D42'
  );

  delete globalThis.sessionStorage;
});

test('Multi-tab BroadcastChannel logout and focus visibilitychange re-verify /api/auth/me cleanly without marking sessionExpired', async () => {
  const { createFormDrafts } = await import(
    pathToFileURL(path.join(frontendRoot, 'src/context/formDrafts.js')).href
  );
  const redirectMod = await import(
    pathToFileURL(path.join(frontendRoot, 'src/utils/patientRedirect.js')).href
  );
  const validationMod = await import(
    pathToFileURL(path.join(frontendRoot, 'src/api/responseValidation.js')).href
  );

  let backendUser = { id: 55, role: 'ROLE_DOCTOR', email: 'doc55@example.com' };
  const Bus = createSharedBroadcastBus();
  const docA = createDocumentVisibilityMock();
  const docB = createDocumentVisibilityMock();

  const createTabApi = (callsLog) => ({
    async get(url) {
      callsLog.push(url);
      if (!backendUser) {
        const err = new Error('Unauthorized');
        err.response = { status: 401 };
        throw err;
      }
      return { data: backendUser, headers: { 'content-type': 'application/json' } };
    },
    async post(url) {
      if (url === '/auth/logout') backendUser = null;
      return { status: 204 };
    },
    clearSession() {},
    startSession() {},
    onSessionExpired() {
      return () => {};
    },
  });

  async function mountTab(docMock, callsLog) {
    const harness = createReactHookHarness();
    const AuthContext = {
      Provider: ({ value, children }) => h('AuthContextProvider', { value }, children),
    };
    const { AuthProvider } = await compileJsxFile(
      'src/context/AuthContext.jsx',
      {
        ...harness.hooks,
        api: createTabApi(callsLog),
        isApiId: validationMod.isApiId,
        requireJsonResponse: validationMod.requireJsonResponse,
        UnexpectedApiResponse: validationMod.UnexpectedApiResponse,
        AuthContext,
        createFormDrafts,
        clearOAuthRedirect: redirectMod.clearOAuthRedirect,
        BroadcastChannel: Bus,
        document: docMock,
      },
      ['AuthProvider']
    );
    const readValue = () => {
      harness.beginRender();
      const vnode = AuthProvider({ children: 'tab' });
      harness.flushEffects();
      return vnode.props.value;
    };
    readValue();
    await new Promise((r) => setTimeout(r, 20));
    return { readValue, harness };
  }

  const tabACalls = [];
  const tabBCalls = [];
  const tabA = await mountTab(docA, tabACalls);
  const tabB = await mountTab(docB, tabBCalls);

  assert.equal(tabA.readValue().user.role, 'ROLE_DOCTOR');
  assert.equal(tabB.readValue().user.role, 'ROLE_DOCTOR');

  // Tab B signs out -> BroadcastChannel notifies Tab A (without echoing back to Tab B)
  await tabB.readValue().logout();
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(tabBCalls.length, 1, 'Sender tab must not echo BroadcastChannel message back to itself');

  const tabAAfter = tabA.readValue();
  assert.equal(tabAAfter.user, null);
  assert.equal(tabAAfter.sessionExpired, false);
  assert.equal(tabAAfter.authRedirectSuppressed, true);
  assert.ok(tabACalls.length >= 2, 'Tab A must re-verify backend /auth/me after broadcast');

  // Simulating tab focus visibilitychange after external login syncs Tab A from /auth/me
  backendUser = { id: 55, role: 'ROLE_DOCTOR', email: 'doc55@example.com' };
  docA.dispatchVisibility('visible');
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(tabA.readValue().user.id, 55);
  assert.equal(tabA.readValue().authRedirectSuppressed, false);

  tabA.harness.unmountEffects();
  tabB.harness.unmountEffects();
});

test('PatientDashboard, DoctorDashboard, and AdminDashboard pass explicit navigate(/login) callback into logout', () => {
  for (const rel of [
    'src/pages/PatientDashboard.jsx',
    'src/pages/DoctorDashboard.jsx',
    'src/pages/AdminDashboard.jsx',
  ]) {
    const src = fs.readFileSync(path.join(frontendRoot, rel), 'utf8');
    assert.match(
      src,
      /await\s+logout\s*\(\s*\(\)\s*=>\s*navigate\s*\(\s*['"]\/login['"]\s*,\s*\{\s*replace:\s*true\s*\}\s*\)\s*\)/,
      `${rel} handleLogout must pass navigate('/login', { replace: true }) to logout(...)`
    );
  }
});

test('AuthProvider + real Axios interceptor ignore out-of-order /auth/me results, preserve session expiry across broadcast checks, and recover visibility-only logout without ?redirect=', async () => {
  const { createApiClient } = await import(
    pathToFileURL(path.join(frontendRoot, 'src/api/axios.js')).href
  );
  const { createFormDrafts } = await import(
    pathToFileURL(path.join(frontendRoot, 'src/context/formDrafts.js')).href
  );
  const redirectMod = await import(
    pathToFileURL(path.join(frontendRoot, 'src/utils/patientRedirect.js')).href
  );
  const validationMod = await import(
    pathToFileURL(path.join(frontendRoot, 'src/api/responseValidation.js')).href
  );

  let mode = 'patientA';
  let deferredMe = null;
  let logoutCalls = 0;

  const docMock = createDocumentVisibilityMock();

  const mockAdapter = async (config) => {
    const url = config.url;
    if (url === '/auth/csrf') {
      return {
        status: 200,
        headers: { 'content-type': 'application/json' },
        data: { headerName: 'X-CSRF-TOKEN', token: 'mock-csrf-token' },
        config,
      };
    }
    if (url === '/auth/logout') {
      logoutCalls += 1;
      mode = 'unauth';
      return { status: 204, headers: {}, data: null, config };
    }
    if (url === '/auth/me') {
      if (deferredMe) {
        return deferredMe(config);
      }
      if (mode === 'unauth') {
        const err = new Error('Unauthorized');
        err.config = config;
        err.response = { status: 401, headers: { 'content-type': 'application/json' }, data: {} };
        throw err;
      }
      if (mode === 'serverError') {
        const err = new Error('Server Error');
        err.config = config;
        err.response = { status: 500, headers: { 'content-type': 'application/json' }, data: {} };
        throw err;
      }
      const user = mode === 'patientB'
        ? { id: 202, role: 'ROLE_PATIENT', email: 'patB@example.com' }
        : { id: 101, role: 'ROLE_PATIENT', email: 'patA@example.com' };
      return {
        status: 200,
        headers: { 'content-type': 'application/json' },
        data: user,
        config,
      };
    }
    if (url === '/appointments') {
      if (mode === 'unauth') {
        const err = new Error('Unauthorized');
        err.config = config;
        err.response = { status: 401, headers: { 'content-type': 'application/json' }, data: {} };
        throw err;
      }
      return { status: 200, headers: { 'content-type': 'application/json' }, data: [], config };
    }
    throw new Error(`Unexpected url: ${url}`);
  };

  const api = createApiClient(mockAdapter);
  const Bus = createSharedBroadcastBus();
  const harness = createReactHookHarness();
  const AuthContext = {
    Provider: ({ value, children }) => h('AuthContextProvider', { value }, children),
  };

  const { AuthProvider } = await compileJsxFile(
    'src/context/AuthContext.jsx',
    {
      ...harness.hooks,
      api,
      isApiId: validationMod.isApiId,
      requireJsonResponse: validationMod.requireJsonResponse,
      UnexpectedApiResponse: validationMod.UnexpectedApiResponse,
      AuthContext,
      createFormDrafts,
      clearOAuthRedirect: redirectMod.clearOAuthRedirect,
      BroadcastChannel: Bus,
      document: docMock,
    },
    ['AuthProvider']
  );

  const readAuth = () => {
    harness.beginRender();
    const vnode = AuthProvider({ children: 'app' });
    harness.flushEffects();
    return vnode.props.value;
  };

  readAuth();
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(readAuth().user.id, 101);

  // 1) Broadcast 'logged-out' arriving while user is still logged in on server (500 or same user 200)
  // must NOT leave Axios session cleared when user stays logged in
  const peerChannel = new Bus('hms-auth');
  mode = 'serverError';
  peerChannel.postMessage({ type: 'logged-out' });
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(readAuth().user.id, 101);

  // Now if a real protected endpoint returns 401, Axios session expiry listener MUST still fire
  mode = 'unauth';
  await assert.rejects(() => api.get('/appointments'), (e) => e.response?.status === 401);
  assert.equal(readAuth().user, null);
  assert.equal(readAuth().sessionExpired, true);

  // Restore session and verify delayed /api/auth/me (200) from before logout cannot restore user
  mode = 'patientA';
  await readAuth().refreshUser();
  assert.equal(readAuth().user.id, 101);

  let resolveStaleMe;
  deferredMe = (config) => new Promise((resolve) => {
    resolveStaleMe = () => resolve({
      status: 200,
      headers: { 'content-type': 'application/json' },
      data: { id: 101, role: 'ROLE_PATIENT', email: 'patA@example.com' },
      config,
    });
  });

  docMock.dispatchVisibility('visible');
  await new Promise((r) => setTimeout(r, 10));
  await readAuth().logout();
  resolveStaleMe();
  await new Promise((r) => setTimeout(r, 20));

  deferredMe = null;
  assert.equal(logoutCalls, 1);
  assert.equal(readAuth().user, null, 'Stale 200 /auth/me resolved after logout must be discarded');
  assert.equal(readAuth().authRedirectSuppressed, true);

  // 2) Delayed 401 /auth/me from before fresh refreshUser cannot log out newer Patient B login
  mode = 'patientB';
  let rejectStale401;
  deferredMe = (config) => new Promise((_, reject) => {
    rejectStale401 = () => {
      const err = new Error('Unauthorized');
      err.config = config;
      err.response = { status: 401, headers: { 'content-type': 'application/json' }, data: {} };
      reject(err);
    };
  });
  docMock.dispatchVisibility('visible');
  await new Promise((r) => setTimeout(r, 10));
  deferredMe = null;
  await readAuth().refreshUser();
  rejectStale401();
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(readAuth().user.id, 202, 'Stale 401 must not undo newer Patient B login');

  // 3) Visibility-only logout recovery (missed BroadcastChannel) uses skipSessionExpiry
  // so wasAuthenticated stays true -> suppresses redirect and does not set sessionExpired
  mode = 'unauth';
  docMock.dispatchVisibility('visible');
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(readAuth().user, null);
  assert.equal(readAuth().sessionExpired, false);
  assert.equal(readAuth().authRedirectSuppressed, true);

  peerChannel.close();
  harness.unmountEffects();
});
