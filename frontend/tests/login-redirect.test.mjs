import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';
import { transformWithOxc } from 'vite';
import {
  clearOAuthRedirect,
  consumeOAuthRedirect,
  getSafePatientRedirect,
  isValidPatientRedirect,
  saveOAuthRedirect,
} from '../src/utils/patientRedirect.js';

function componentSource(path) {
  return readFileSync(new URL(path, import.meta.url), 'utf8')
    .replace(/^import .*\r?\n/gm, '')
    .replace(/export (default )?function/g, 'function');
}

const { code: loginCode } = await transformWithOxc(
  componentSource('../src/pages/LoginPage.jsx'),
  'LoginPage.jsx',
  { jsx: { runtime: 'classic', pragma: 'h', pragmaFrag: 'Fragment' } }
);

const { code: homeCode } = await transformWithOxc(
  componentSource('../src/pages/HomePage.jsx'),
  'HomePage.jsx',
  { jsx: { runtime: 'classic', pragma: 'h', pragmaFrag: 'Fragment' } }
);

const { code: protectedCode } = await transformWithOxc(
  componentSource('../src/components/ProtectedRoute.jsx'),
  'ProtectedRoute.jsx',
  { jsx: { runtime: 'classic', pragma: 'h', pragmaFrag: 'Fragment' } }
);

function createLoginSandbox(overrides = {}) {
  const navigations = [];
  const storage = overrides.sessionStorageMap || new Map();
  const mockStorage = overrides.sessionStorage || {
    getItem: (key) => storage.get(key) ?? null,
    setItem: (key, val) => storage.set(key, String(val)),
    removeItem: (key) => storage.delete(key),
  };

  const context = vm.createContext({
    h: (type, props, ...children) => ({ type, props: props ?? {}, children }),
    Fragment: Symbol('Fragment'),
    useAuth: () => ({
      user: overrides.user ?? null,
      loading: overrides.loading ?? false,
      sessionExpired: false,
      refreshUser: async () => overrides.refreshedUser ?? overrides.user,
    }),
    useNavigate: () => (target, options) => {
      navigations.push({ target, options });
    },
    useSearchParams: () => [
      new URLSearchParams(overrides.searchParams ?? ''),
      () => {},
    ],
    useState: (initial) => [typeof initial === 'function' ? initial() : initial, () => {}],
    useEffect: (fn) => fn(),
    api: overrides.api ?? { post: async () => ({ data: {} }) },
    requireJsonResponse: () => {},
    mutationErrorMessage: (err, fallback) => fallback,
    Link: ({ to, children }) => ({ type: 'a', props: { href: to }, children }),
    Navigate: ({ to, replace }) => ({ type: 'Navigate', props: { to, replace } }),
    URLSearchParams,
    sessionStorage: mockStorage,
    isValidPatientRedirect,
    getSafePatientRedirect,
    consumeOAuthRedirect: () => {
      const val = mockStorage.getItem('oauth_patient_redirect');
      mockStorage.removeItem('oauth_patient_redirect');
      return getSafePatientRedirect(val);
    },
    saveOAuthRedirect: (r) => {
      const safe = getSafePatientRedirect(r);
      if (safe) mockStorage.setItem('oauth_patient_redirect', safe);
      else mockStorage.removeItem('oauth_patient_redirect');
    },
    clearOAuthRedirect: () => {
      mockStorage.removeItem('oauth_patient_redirect');
    },
  });

  const script = new vm.Script(`
    ${loginCode};
    ({ LoginPage });
  `);

  const exports = script.runInContext(context);
  return { ...exports, navigations, context, storage: mockStorage };
}

function createHomeSandbox(overrides = {}) {
  const navigations = [];
  const storage = overrides.sessionStorageMap || new Map();
  const mockStorage = overrides.sessionStorage || {
    getItem: (key) => storage.get(key) ?? null,
    setItem: (key, val) => storage.set(key, String(val)),
    removeItem: (key) => storage.delete(key),
  };

  const context = vm.createContext({
    h: (type, props, ...children) => ({ type, props: props ?? {}, children }),
    Fragment: Symbol('Fragment'),
    useAuth: () => ({
      user: overrides.user ?? null,
      loading: overrides.loading ?? false,
    }),
    useNavigate: () => (target, options) => {
      navigations.push({ target, options });
    },
    useState: (initial) => [typeof initial === 'function' ? initial() : initial, () => {}],
    useEffect: (fn) => fn(),
    api: overrides.api ?? { get: async () => ({ data: [] }) },
    sessionStorage: mockStorage,
    consumeOAuthRedirect: () => {
      const val = mockStorage.getItem('oauth_patient_redirect');
      mockStorage.removeItem('oauth_patient_redirect');
      return getSafePatientRedirect(val);
    },
    DiscoverySearchForm: () => null,
    PublicHeader: () => null,
    PublicFooter: () => null,
    SpecialtyIcon: () => null,
    discoveryQuery: () => new URLSearchParams(),
    heroImage: '',
    arrowIcon: '',
  });

  const script = new vm.Script(`
    ${homeCode};
    ({ HomePage });
  `);

  const exports = script.runInContext(context);
  return { ...exports, navigations, context, storage: mockStorage };
}

function createProtectedSandbox(overrides = {}) {
  const storage = overrides.sessionStorageMap || new Map();
  const mockStorage = overrides.sessionStorage || {
    getItem: (key) => storage.get(key) ?? null,
    setItem: (key, val) => storage.set(key, String(val)),
    removeItem: (key) => storage.delete(key),
  };

  const context = vm.createContext({
    h: (type, props, ...children) => ({ type, props: props ?? {}, children }),
    Fragment: Symbol('Fragment'),
    useAuth: () => ({
      user: overrides.user ?? null,
      loading: overrides.loading ?? false,
    }),
    useLocation: () => overrides.location ?? { pathname: '/patient', search: '' },
    useEffect: (fn) => fn(),
    Navigate: ({ to, replace }) => ({ type: 'Navigate', props: { to, replace } }),
    sessionStorage: mockStorage,
    clearOAuthRedirect: () => {
      mockStorage.removeItem('oauth_patient_redirect');
    },
    isValidPatientRedirect,
  });

  const script = new vm.Script(`
    ${protectedCode};
    ({ ProtectedRoute });
  `);

  const exports = script.runInContext(context);
  return { ...exports, context, storage: mockStorage };
}

// 1. Valid /patient redirect
test('1. isValidPatientRedirect allows valid /patient path', () => {
  assert.equal(isValidPatientRedirect('/patient'), true);
});

// 2. Valid /patient?doctorId=42
test('2. isValidPatientRedirect allows /patient?doctorId=42', () => {
  assert.equal(isValidPatientRedirect('/patient?doctorId=42'), true);
  assert.equal(isValidPatientRedirect('/patient?doctorId=42&specialtyId=1'), true);
});

// 3. Valid nested patient path
test('3. isValidPatientRedirect allows valid nested patient routes', () => {
  assert.equal(isValidPatientRedirect('/patient/appointments'), true);
  assert.equal(isValidPatientRedirect('/patient/profile'), true);
});

// 4. /patient.evil.com rejection
test('4. isValidPatientRedirect rejects host-confusion /patient.evil.com', () => {
  assert.equal(isValidPatientRedirect('/patient.evil.com'), false);
  assert.equal(isValidPatientRedirect('/patients'), false);
  assert.equal(isValidPatientRedirect('/patient-portal'), false);
});

// 5. /patient//evil.com rejection
test('5. isValidPatientRedirect rejects double slash paths /patient//evil.com', () => {
  assert.equal(isValidPatientRedirect('/patient//evil.com'), false);
  assert.equal(isValidPatientRedirect('/patient//appointments'), false);
});

// 6. //evil.example rejection
test('6. isValidPatientRedirect rejects protocol-relative //evil.example', () => {
  assert.equal(isValidPatientRedirect('//evil.example'), false);
  assert.equal(isValidPatientRedirect('//patient'), false);
});

// 7. Backslash-based path rejection
test('7. isValidPatientRedirect rejects backslash and percent-encoded backslash attempts', () => {
  assert.equal(isValidPatientRedirect('/patient\\evil.com'), false);
  assert.equal(isValidPatientRedirect('/patient\\..\\evil.com'), false);
  assert.equal(isValidPatientRedirect('/patient%5cevil.com'), false);
  assert.equal(isValidPatientRedirect('/patient%5Cevil.com'), false);
});

// 7.1 Parent-directory traversal, control character, and percent-encoded dot rejection
test('7.1 isValidPatientRedirect rejects parent directory traversal, control characters, and encoded dots', () => {
  assert.equal(isValidPatientRedirect('/patient/../doctor'), false);
  assert.equal(isValidPatientRedirect('/patient/..'), false);
  assert.equal(isValidPatientRedirect('/patient/..%2fadmin'), false);
  assert.equal(isValidPatientRedirect('/patient/%2e%2e/doctor'), false);
  assert.equal(isValidPatientRedirect('/patient/%2e/profile'), false);
  assert.equal(isValidPatientRedirect('/patient/.\t./doctor'), false);
  assert.equal(isValidPatientRedirect('/patient/.\n./admin'), false);
  assert.equal(isValidPatientRedirect('/patient/\r..\r/doctor'), false);
  assert.equal(isValidPatientRedirect('/patient/\0../admin'), false);
});

// 8. Absolute external URL rejection
test('8. isValidPatientRedirect rejects absolute external URLs with schemes', () => {
  assert.equal(isValidPatientRedirect('https://evil.example/patient'), false);
  assert.equal(isValidPatientRedirect('http://evil.example/patient'), false);
  assert.equal(isValidPatientRedirect('javascript:alert(1)'), false);
  assert.equal(isValidPatientRedirect('data:text/html,evil'), false);
});

// 9. ADMIN redirected to /admin
test('9. ADMIN user is redirected to /admin even if patient redirect is requested', () => {
  const { LoginPage } = createLoginSandbox({
    user: { id: 2, role: 'ADMIN' },
    searchParams: 'redirect=' + encodeURIComponent('/patient?doctorId=42'),
  });
  const vdom = LoginPage();
  assert.equal(vdom.props.to, '/admin', 'Admin must be navigated to /admin, never to patient redirect');
  assert.equal(vdom.props.replace, true);
});

// 10. DOCTOR redirected to /doctor
test('10. DOCTOR user is redirected to /doctor even if patient redirect is requested', () => {
  const { LoginPage } = createLoginSandbox({
    user: { id: 3, role: 'DOCTOR' },
    searchParams: 'redirect=' + encodeURIComponent('/patient?doctorId=42'),
  });
  const vdom = LoginPage();
  assert.equal(vdom.props.to, '/doctor', 'Doctor must be navigated to /doctor, never to patient redirect');
  assert.equal(vdom.props.replace, true);
});

test('authenticated PATIENT user follows valid patient redirect on mount', () => {
  const target = '/patient?doctorId=42&specialtyId=1';
  const { LoginPage } = createLoginSandbox({
    user: { id: 7, role: 'PATIENT' },
    searchParams: 'redirect=' + encodeURIComponent(target),
  });
  const vdom = LoginPage();
  assert.equal(vdom.props.to, target);
  assert.equal(vdom.props.replace, true);
});

test('authenticated PATIENT user falls back to /patient if redirect is invalid or malicious', () => {
  const { LoginPage } = createLoginSandbox({
    user: { id: 7, role: 'PATIENT' },
    searchParams: 'redirect=' + encodeURIComponent('/patient.evil.com'),
  });
  const vdom = LoginPage();
  assert.equal(vdom.props.to, '/patient', 'Malicious redirect must fall back to default patient dashboard');
  assert.equal(vdom.props.replace, true);
});

test('authenticated PATIENT user without query redirect navigates to /patient and does not use stale sessionStorage', () => {
  const staleTarget = '/patient?doctorId=99&specialtyId=4';
  const storageMap = new Map([['oauth_patient_redirect', staleTarget]]);
  const { LoginPage } = createLoginSandbox({
    user: { id: 7, role: 'PATIENT' },
    searchParams: '', // empty on return from OAuth
    sessionStorageMap: storageMap,
  });
  const vdom = LoginPage();
  assert.equal(vdom.props.to, '/patient', 'Should default to /patient without picking up stale sessionStorage');
  assert.equal(vdom.props.replace, true);
});

test('authenticated PATIENT user falls back to /patient if redirect uses directory traversal or control characters', () => {
  const traversalTargets = [
    '/patient/../doctor',
    '/patient/..',
    '/patient/..%2fadmin',
    '/patient/%2e%2e/doctor',
    '/patient/%2e/profile',
    '/patient/.\t./doctor',
    '/patient/.\n./admin',
    '/patient/.\r./doctor',
    '/patient/\r..\r/doctor',
    '/patient/\0../admin',
    '/patient/\x0B../admin',
    '/patient/\x7F../doctor',
    '/patient/..%5cadmin',
  ];
  for (const target of traversalTargets) {
    const { LoginPage } = createLoginSandbox({
      user: { id: 7, role: 'PATIENT' },
      searchParams: 'redirect=' + encodeURIComponent(target),
    });
    const vdom = LoginPage();
    assert.equal(vdom.props.to, '/patient', `Target ${target} must fall back to /patient`);
    assert.equal(vdom.props.replace, true);
  }
});

test('HomePage does NOT redirect authenticated patient even if residual target in sessionStorage', () => {
  const target = '/patient?doctorId=42&specialtyId=1';
  const storageMap = new Map([
    ['oauth_patient_redirect', target],
  ]);
  const { HomePage, navigations } = createHomeSandbox({
    user: { id: 7, role: 'PATIENT' },
    sessionStorageMap: storageMap,
  });
  HomePage();
  assert.equal(navigations.length, 0, 'Homepage must never kick authenticated patients off home');
});

test('HomePage does NOT redirect authenticated patient browsing normally without saved redirect', () => {
  const { HomePage, navigations } = createHomeSandbox({
    user: { id: 7, role: 'PATIENT' },
  });
  HomePage();
  assert.equal(navigations.length, 0, 'Normal browsing on homepage must not navigate away');
});

test('ProtectedRoute carries bookmarked patient deep-link to /login with encoded redirect query', () => {
  const target = '/patient?doctorId=42&specialtyId=1';
  const { ProtectedRoute } = createProtectedSandbox({
    user: null,
    location: { pathname: '/patient', search: '?doctorId=42&specialtyId=1' },
  });
  const vdom = ProtectedRoute({ children: 'protected content' });
  assert.equal(vdom.props.to, `/login?redirect=${encodeURIComponent(target)}`);
  assert.equal(vdom.props.replace, true);
});

test('ProtectedRoute redirects unauthenticated non-patient or invalid deep link to bare /login', () => {
  const { ProtectedRoute } = createProtectedSandbox({
    user: null,
    location: { pathname: '/patient.evil.com', search: '' },
  });
  const vdom = ProtectedRoute({ children: 'protected content' });
  assert.equal(vdom.props.to, '/login');
  assert.equal(vdom.props.replace, true);
});

test('ProtectedRoute clears residual oauth_patient_redirect in sessionStorage upon authenticated mount', () => {
  const storageMap = new Map([['oauth_patient_redirect', '/patient?doctorId=42']]);
  const { ProtectedRoute, storage } = createProtectedSandbox({
    user: { id: 7, role: 'PATIENT' },
    sessionStorageMap: storageMap,
  });
  ProtectedRoute({ children: 'protected content' });
  assert.equal(storage.getItem('oauth_patient_redirect'), null);
});

test('isValidPatientRedirect rejects percent-encoded control characters and malformed encodings', () => {
  assert.equal(isValidPatientRedirect('/patient%00admin'), false);
  assert.equal(isValidPatientRedirect('/patient%0d%0aSet-Cookie:evil'), false);
  assert.equal(isValidPatientRedirect('/patient%0D%0Atest'), false);
  assert.equal(isValidPatientRedirect('/patient%1ftest'), false);
  assert.equal(isValidPatientRedirect('/patient%7ftest'), false);
  assert.equal(isValidPatientRedirect('/patient%'), false);
  assert.equal(isValidPatientRedirect('/patient%2'), false);
  assert.equal(isValidPatientRedirect('/patient%G0'), false);
});

test('isValidPatientRedirect rejects surrounding Unicode whitespace', () => {
  assert.equal(isValidPatientRedirect('\u00A0/patient'), false);
  assert.equal(isValidPatientRedirect('/patient\u00A0'), false);
  assert.equal(isValidPatientRedirect('\u3000/patient'), false);
  assert.equal(isValidPatientRedirect('\u2000/patient'), false);
  assert.equal(isValidPatientRedirect('/patient\u2028'), false);
});

test('isValidPatientRedirect rejects double-encoded attacks and malformed UTF-8', () => {
  assert.equal(isValidPatientRedirect('/patient/%252e%252e/doctor'), false);
  assert.equal(isValidPatientRedirect('/patient/%255cadmin'), false);
  assert.equal(isValidPatientRedirect('/patient/%2500'), false);
  assert.equal(isValidPatientRedirect('/patient/%252fadmin'), false);
  assert.equal(isValidPatientRedirect('/patient?dest=%252e%252e%252fdoctor'), false);
  assert.equal(isValidPatientRedirect('/patient/%C0%AF'), false);
  assert.equal(isValidPatientRedirect('/patient/%FF'), false);
  assert.equal(isValidPatientRedirect('/patient/%E0%80%AF'), false);
});

test('isValidPatientRedirect rejects U+FEFF and U+FFFD (literal and encoded)', () => {
  assert.equal(isValidPatientRedirect('/patient\uFEFF'), false);
  assert.equal(isValidPatientRedirect('\uFEFF/patient'), false);
  assert.equal(isValidPatientRedirect('/patient?q=\uFEFF'), false);
  assert.equal(isValidPatientRedirect('/patient?q=%EF%BB%BF'), false);
  assert.equal(isValidPatientRedirect('/patient?q=%ef%bb%bf'), false);
  assert.equal(isValidPatientRedirect('/patient\uFFFD'), false);
  assert.equal(isValidPatientRedirect('\uFFFD/patient'), false);
  assert.equal(isValidPatientRedirect('/patient?q=\uFFFD'), false);
  assert.equal(isValidPatientRedirect('/patient?q=%EF%BF%BD'), false);
  assert.equal(isValidPatientRedirect('/patient?q=%ef%bf%bd'), false);
});

test('isValidPatientRedirect rejects fullwidth hex digits in percent escapes', () => {
  assert.equal(isValidPatientRedirect('/patient?q=%\uFF11\uFF12'), false);
  assert.equal(isValidPatientRedirect('/patient?q=%\uFF21\uFF22'), false);
  assert.equal(isValidPatientRedirect('/patient?q=%\uFF41\uFF42'), false);
  assert.equal(isValidPatientRedirect('/patient?q=%ZZ'), false);
});
