import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';
import { transformWithOxc } from 'vite';
import { createApiClient } from '../src/api/axios.js';
import {
  UnexpectedApiResponse,
  mutationErrorMessage,
  requireAppointmentResult,
  requireAppointmentsList,
  requireDoctorLocation,
  requireDoctorLocationsList,
  requireDoctorManagementProfile,
  requireNoContentResponse,
  requirePracticeDistrictDirectory,
  requirePracticeDistrictUpdate,
} from '../src/api/responseValidation.js';
import { VERIFICATION_STATUS_META } from '../src/utils/doctorVerification.js';
import {
  EMPTY_CLINIC_FORM,
  buildClinicPatchPayload,
  buildClinicRequestPayload,
  canEditPracticeDistrict,
  canManagePracticeOfferings,
  clinicToFormValues,
  findDistrictByCode,
  findDistrictsForStateName,
  findStateOptionByCode,
  formatFeeInr,
  getApplicationStatusMeta,
  parsePracticeApiError,
  toFeeInputString,
  validateClinicFormCompleteness,
  validatePracticeDistrictCompleteness,
  validateVideoFeeCompleteness,
} from '../src/utils/doctorPractice.js';
import { RequestSequencer, executeSequencedRequest } from '../src/utils/requestSequencer.js';

function componentSource(relPath, fnName) {
  return readFileSync(new URL(relPath, import.meta.url), 'utf8')
    .replace(/^import\s+[\s\S]*?\s+from\s+['"][^'"]+['"];?\r?\n?/gm, '')
    .replace(/^import\s+['"][^'"]+['"];?\r?\n?/gm, '')
    .replace(`export default function ${fnName}`, `function ${fnName}`);
}

const { code: panelCode } = await transformWithOxc(
  componentSource('../src/components/DoctorPracticePanel.jsx', 'DoctorPracticePanel'),
  'DoctorPracticePanel.jsx',
  { jsx: { runtime: 'classic', pragma: 'h', pragmaFrag: 'Fragment' } },
);

const { code: dashboardCode } = await transformWithOxc(
  componentSource('../src/pages/DoctorDashboard.jsx', 'DoctorDashboard'),
  'DoctorDashboard.jsx',
  { jsx: { runtime: 'classic', pragma: 'h', pragmaFrag: 'Fragment' } },
);

const JSON_HEADERS = { 'content-type': 'application/json' };

const DIRECTORY_FIXTURE = [
  {
    code: 27,
    name: 'Maharashtra',
    districts: [
      { code: 490, name: 'Pune' },
      { code: 486, name: 'Mumbai Suburban' },
    ],
  },
  {
    code: 7,
    name: 'Delhi',
    districts: [
      { code: 77, name: 'Central Delhi' },
      { code: 81, name: 'South Delhi' },
    ],
  },
];

function makeProfile(overrides = {}) {
  return {
    id: 42,
    firstName: 'Aarav',
    lastName: 'Mehta',
    qualification: 'MBBS, MD',
    experience: 9,
    specialization: { id: 3, name: 'Cardiology', description: 'Heart care' },
    verificationStatus: 'VERIFIED',
    applicationStatus: 'APPROVED',
    practiceStateCode: 27,
    practiceStateName: 'Maharashtra',
    practiceDistrictCode: 490,
    practiceDistrictName: 'Pune',
    videoConsultationFee: 500,
    ...overrides,
  };
}

function makeClinic(overrides = {}) {
  return {
    id: 101,
    clinicName: 'Baner Heart Clinic',
    addressLine1: '101 High Street',
    addressLine2: '2nd Floor',
    locality: 'Baner',
    city: 'Pune',
    state: 'Maharashtra',
    postalCode: '411045',
    contactPhone: '+919876543210',
    inClinicFee: 700,
    active: true,
    lgdDistrictCode: 490,
    ...overrides,
  };
}

async function flush(turns = 6) {
  for (let i = 0; i < turns; i += 1) {
    await new Promise((resolve) => setImmediate(resolve));
  }
}

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}

function sameDeps(a, b) {
  return a?.length === b?.length && b.every((v, i) => Object.is(v, a[i]));
}

function nodes(tree) {
  if (Array.isArray(tree)) return tree.flatMap(nodes);
  return tree && typeof tree === 'object' ? [tree, ...nodes(tree.children)] : [];
}

function text(tree) {
  if (Array.isArray(tree)) return tree.map(text).join('');
  return tree && typeof tree === 'object' ? text(tree.children) : String(tree ?? '');
}

function makeElement(type, props, ...children) {
  const flatProps = props ?? {};
  if (typeof type === 'function') {
    return type({ ...flatProps, children });
  }
  return { type, props: flatProps, children };
}

function findButton(tree, label) {
  return nodes(tree).find((n) => n.type === 'button' && text(n).trim() === label);
}

function findById(tree, id) {
  return nodes(tree).find((n) => n.props?.id === id);
}

function findForm(tree, withinHeadingText) {
  const cards = nodes(tree).filter((n) => n.type === 'div' && n.props?.className === 'practice-card');
  if (withinHeadingText) {
    const match = cards.find((card) =>
      text(card).includes(withinHeadingText) && nodes(card).some((n) => n.type === 'form'),
    );
    if (match) return nodes(match).find((n) => n.type === 'form');
  }
  return nodes(tree).find((n) => n.type === 'form');
}

async function setupPracticePanel({
  doctorProfile = makeProfile(),
  apiHandlers = {},
  onProfileUpdated,
  onOfferingsChanged,
} = {}) {
  const hooks = [];
  let cursor = 0;
  let pendingLayoutEffects = [];
  let pendingEffects = [];
  const apiCalls = [];
  let currentDoctorProfileProp = doctorProfile;

  const mockApi = {
    async get(url, config) {
      apiCalls.push({ method: 'GET', url, config });
      if (apiHandlers.get) return apiHandlers.get(url, config);
      if (url === '/doctors/me') {
        return { status: 200, headers: JSON_HEADERS, data: makeProfile() };
      }
      if (url === '/v2/discovery/districts') {
        return { status: 200, headers: JSON_HEADERS, data: DIRECTORY_FIXTURE };
      }
      if (url.endsWith('/locations')) {
        return { status: 200, headers: JSON_HEADERS, data: [makeClinic()] };
      }
      if (/\/locations\/\d+$/.test(url)) {
        return { status: 200, headers: JSON_HEADERS, data: makeClinic() };
      }
      throw new Error(`Unhandled GET ${url}`);
    },
    async post(url, body, config) {
      apiCalls.push({ method: 'POST', url, body, config });
      if (apiHandlers.post) return apiHandlers.post(url, body, config);
      throw new Error(`Unhandled POST ${url}`);
    },
    async put(url, body, config) {
      apiCalls.push({ method: 'PUT', url, body, config });
      if (apiHandlers.put) return apiHandlers.put(url, body, config);
      throw new Error(`Unhandled PUT ${url}`);
    },
    async patch(url, body, config) {
      apiCalls.push({ method: 'PATCH', url, body, config });
      if (apiHandlers.patch) return apiHandlers.patch(url, body, config);
      throw new Error(`Unhandled PATCH ${url}`);
    },
    async delete(url, config) {
      apiCalls.push({ method: 'DELETE', url, config });
      if (apiHandlers.delete) return apiHandlers.delete(url, config);
      throw new Error(`Unhandled DELETE ${url}`);
    },
  };

  const context = vm.createContext({
    h: makeElement,
    Fragment: Symbol('Fragment'),
    useState(initial) {
      const cell = hooks[cursor++] ??= { value: typeof initial === 'function' ? initial() : initial };
      return [
        cell.value,
        (next) => {
          cell.value = typeof next === 'function' ? next(cell.value) : next;
        },
      ];
    },
    useRef(initial) {
      return hooks[cursor++] ??= { current: initial };
    },
    useCallback(fn, deps) {
      const i = cursor++;
      if (!sameDeps(hooks[i]?.deps, deps)) hooks[i] = { fn, deps };
      return hooks[i].fn;
    },
    useLayoutEffect(effect, deps) {
      const i = cursor++;
      if (!sameDeps(hooks[i]?.deps, deps)) {
        pendingLayoutEffects.push(() => {
          hooks[i]?.cleanup?.();
          hooks[i] = { deps, cleanup: effect() };
        });
      }
    },
    useEffect(effect, deps) {
      const i = cursor++;
      if (!sameDeps(hooks[i]?.deps, deps)) {
        pendingEffects.push(() => {
          hooks[i]?.cleanup?.();
          hooks[i] = { deps, cleanup: effect() };
        });
      }
    },
    api: mockApi,
    requireDoctorLocation,
    requireDoctorLocationsList,
    requireDoctorManagementProfile,
    requireNoContentResponse,
    requirePracticeDistrictDirectory,
    requirePracticeDistrictUpdate,
    VERIFICATION_STATUS_META,
    EMPTY_CLINIC_FORM,
    buildClinicPatchPayload,
    buildClinicRequestPayload,
    canEditPracticeDistrict,
    canManagePracticeOfferings,
    clinicToFormValues,
    findDistrictByCode,
    findDistrictsForStateName,
    findStateOptionByCode,
    formatFeeInr,
    getApplicationStatusMeta,
    parsePracticeApiError,
    toFeeInputString,
    validateClinicFormCompleteness,
    validatePracticeDistrictCompleteness,
    validateVideoFeeCompleteness,
    RequestSequencer,
    executeSequencedRequest,
  });

  const script = new vm.Script(`${panelCode}; DoctorPracticePanel;`);
  const Panel = script.runInContext(context);

  function renderSync() {
    cursor = 0;
    const tree = Panel({
      doctorProfile: currentDoctorProfileProp,
      onProfileUpdated,
      onOfferingsChanged,
    });
    const layoutEffects = pendingLayoutEffects;
    pendingLayoutEffects = [];
    layoutEffects.forEach((fn) => fn());
    const effects = pendingEffects;
    pendingEffects = [];
    effects.forEach((fn) => fn());
    return tree;
  }

  async function render(turns = 6) {
    renderSync();
    await flush(turns);
    return renderSync();
  }

  return {
    render,
    renderSync,
    apiCalls,
    setDoctorProfileProp(next) {
      currentDoctorProfileProp = next;
    },
    unmount() {
      hooks.forEach((h) => h?.cleanup?.());
    },
  };
}

test('response validators and sparse PATCH payload helper enforce Phase 1 contracts cleanly', () => {
  const validProfile = requireDoctorManagementProfile({
    status: 200,
    headers: JSON_HEADERS,
    data: makeProfile({ applicationStatus: null, videoConsultationFee: 0 }),
  });
  assert.equal(validProfile.id, 42);
  assert.equal(validProfile.videoConsultationFee, 0);

  assert.throws(
    () => requireDoctorManagementProfile({ status: 200, headers: { 'content-type': 'text/html' }, data: '<html/>' }),
    UnexpectedApiResponse,
  );
  assert.throws(
    () => requireDoctorLocationsList({ status: 200, headers: JSON_HEADERS, data: [{ id: 1 }] }),
    UnexpectedApiResponse,
  );
  assert.throws(
    () => requireDoctorLocation({ status: 200, headers: JSON_HEADERS, data: makeClinic() }, 201),
    UnexpectedApiResponse,
  );

  // Sparse PATCH preserves unchanged fields and omits lgdDistrictCode on fee-only updates
  const clinic = makeClinic({ lgdDistrictCode: 490 });
  const feeForm = { ...clinicToFormValues(clinic), inClinicFee: '950' };
  assert.deepEqual(buildClinicPatchPayload(clinic, feeForm), { inClinicFee: 950 });

  // Relocating within the same district retains lgdDistrictCode so backend does not null it out
  const relocatedKeepDistrict = { ...clinicToFormValues(clinic), locality: 'Kothrud' };
  assert.deepEqual(buildClinicPatchPayload(clinic, relocatedKeepDistrict), {
    locality: 'Kothrud',
    lgdDistrictCode: 490,
  });

  // Clearing lgdDistrictCode during relocation omits it so backend clears stale district association
  const relocatedClearDistrict = { ...clinicToFormValues(clinic), city: 'Pimpri', lgdDistrictCode: '' };
  assert.deepEqual(buildClinicPatchPayload(clinic, relocatedClearDistrict), { city: 'Pimpri' });

  // Eligibility and completeness checks stay lightweight
  assert.equal(canEditPracticeDistrict(makeProfile({ applicationStatus: 'PENDING' })).allowed, true);
  assert.equal(canEditPracticeDistrict(makeProfile({ applicationStatus: null })).code, 'PRACTICE_DISTRICT_UNSUPPORTED');
  assert.equal(canEditPracticeDistrict(makeProfile({ applicationStatus: 'REJECTED' })).code, 'REJECTED_APPLICATION');
  assert.equal(canManagePracticeOfferings(makeProfile({ applicationStatus: null })), true);
  assert.equal(canManagePracticeOfferings(makeProfile({ applicationStatus: 'REJECTED' })), false);
  assert.ok(validateClinicFormCompleteness(EMPTY_CLINIC_FORM).postalCode);
  assert.equal(validateVideoFeeCompleteness('0'), '');
  assert.ok(validateVideoFeeCompleteness('-1'));
});

test('standalone panel loads GET /doctors/me with loading and retry states and supports Refresh Profile', async () => {
  const profileDef = deferred();
  let calls = 0;

  const panel = await setupPracticePanel({
    doctorProfile: null,
    apiHandlers: {
      get: async (url) => {
        if (url === '/doctors/me') {
          calls += 1;
          if (calls === 1) return profileDef.promise;
          if (calls === 2) {
            return { status: 200, headers: JSON_HEADERS, data: makeProfile() };
          }
          if (calls === 3) {
            return { status: 200, headers: JSON_HEADERS, data: makeProfile({ videoConsultationFee: 850 }) };
          }
          const err = new Error('Server error');
          err.response = { status: 500, data: { message: 'Profile service temporarily unavailable' } };
          throw err;
        }
        if (url === '/v2/discovery/districts') {
          return { status: 200, headers: JSON_HEADERS, data: DIRECTORY_FIXTURE };
        }
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
    },
  });

  // Still waiting for /doctors/me
  let tree = panel.renderSync();
  assert.match(text(tree), /Loading doctor practice profile/);

  // Initial load failure shows error + Retry button
  profileDef.reject(Object.assign(new Error('Network fail'), {
    response: { status: 500, data: { message: 'Unable to fetch /doctors/me right now' } },
  }));
  await flush(8);
  tree = panel.renderSync();
  assert.match(text(tree), /Unable to fetch \/doctors\/me right now/);
  const retryProfileBtn = findButton(tree, 'Retry');
  assert.ok(retryProfileBtn);
  retryProfileBtn.props.onClick();
  await flush(8);
  tree = panel.renderSync();
  assert.match(text(tree), /Dr\. Aarav Mehta/);
  assert.match(text(tree), /Pune, Maharashtra/);
  assert.match(text(tree), /₹500\.00/);

  // Explicit Refresh Profile pulls updated server copy
  const refreshBtn = findButton(tree, 'Refresh Profile');
  assert.ok(refreshBtn);
  refreshBtn.props.onClick();
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /₹850\.00/);
  assert.match(text(tree), /Practice profile refreshed from server/);

  // Failed refresh shows error banner without wiping existing summary
  findButton(tree, 'Refresh Profile').props.onClick();
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Profile service temporarily unavailable/);
  assert.match(text(tree), /Dr\. Aarav Mehta/);
  panel.unmount();
});

test('gates practice district for admin-created null application and locks rejected doctors', async () => {
  // 1. Direct admin-created doctor (applicationStatus: null)
  const adminDoctorPanel = await setupPracticePanel({
    doctorProfile: makeProfile({ applicationStatus: null, practiceStateCode: null, practiceStateName: null, practiceDistrictCode: null, practiceDistrictName: null }),
  });
  let tree = await adminDoctorPanel.render();
  assert.match(text(tree), /Registered practice district editing is available only for profiles created through a doctor registration application/);
  const saveDistrictBtn = findButton(tree, 'Save Practice District');
  assert.equal(saveDistrictBtn.props.disabled, true);
  assert.equal(findById(tree, 'practice-state-select').props.disabled, true);
  // Video fee and Add Clinic still enabled for admin-created doctor
  assert.equal(findButton(tree, 'Save Video Fee').props.disabled, false);
  assert.equal(findButton(tree, '+ Add Clinic').props.disabled, false);
  assert.equal(adminDoctorPanel.apiCalls.some((c) => c.method === 'PUT' && c.url.includes('practice-district')), false);
  adminDoctorPanel.unmount();

  // 2. Rejected doctor profile: disables all management controls
  const rejectedPanel = await setupPracticePanel({
    doctorProfile: makeProfile({ applicationStatus: 'REJECTED' }),
  });
  tree = await rejectedPanel.render();
  assert.match(text(tree), /Rejected profiles cannot modify registered practice districts, physical clinics, or consultation fees/);
  assert.equal(findButton(tree, 'Save Practice District').props.disabled, true);
  assert.equal(findButton(tree, 'Save Video Fee').props.disabled, true);
  assert.equal(findButton(tree, '+ Add Clinic').props.disabled, true);
  assert.equal(findButton(tree, 'Edit Clinic').props.disabled, true);
  assert.equal(findButton(tree, 'Deactivate').props.disabled, true);
  assert.equal(findButton(tree, 'Archive').props.disabled, true);
  rejectedPanel.unmount();
});

test('supports directory failure retry, practice district update, 409/403/400 error surfacing, and video-only doctors', async () => {
  let directoryAttempts = 0;
  let updatedProfilePayload = null;
  let videoPutCalls = 0;

  const panel = await setupPracticePanel({
    doctorProfile: makeProfile({ applicationStatus: 'PENDING', videoConsultationFee: null }),
    onProfileUpdated: (next) => { updatedProfilePayload = next; },
    apiHandlers: {
      get: async (url) => {
        if (url === '/v2/discovery/districts') {
          directoryAttempts += 1;
          if (directoryAttempts === 1) {
            const err = new Error('Down');
            err.response = { status: 503, data: { message: 'District catalog unavailable' } };
            throw err;
          }
          return { status: 200, headers: JSON_HEADERS, data: DIRECTORY_FIXTURE };
        }
        // Zero clinics returned -> video-only doctor state
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
      put: async (url, body) => {
        if (url === '/doctors/42/practice-district') {
          if (body.practiceDistrictCode === 999) {
            const err = new Error('Conflict');
            err.response = {
              status: 409,
              data: { code: 'PRACTICE_DISTRICT_UNSUPPORTED', message: 'Not supported for legacy profile' },
            };
            throw err;
          }
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: {
              practiceStateCode: 7,
              practiceStateName: 'Delhi',
              practiceDistrictCode: 81,
              practiceDistrictName: 'South Delhi',
            },
          };
        }
        if (url === '/doctors/42/video-fee') {
          videoPutCalls += 1;
          if (videoPutCalls === 1) {
            const err = new Error('Validation');
            err.response = {
              status: 400,
              data: { message: 'Validation failed', errors: { fee: 'Fee must have at most 2 decimal places' } },
            };
            throw err;
          }
          return { status: 204, headers: {}, data: '' };
        }
        throw new Error(`Unexpected PUT ${url}`);
      },
    },
  });

  let tree = await panel.render();
  // Empty state + video-only friendly copy + directory retry
  assert.match(text(tree), /No active clinic locations found/);
  assert.match(text(tree), /Physical clinics are optional if you offer video-only consultations/);
  assert.match(text(tree), /District catalog unavailable/);

  findButton(tree, 'Retry Directory').props.onClick();
  await flush();
  tree = panel.renderSync();
  assert.doesNotMatch(text(tree), /District catalog unavailable/);

  // Change state to Delhi (7) and district to South Delhi (81)
  findById(tree, 'practice-state-select').props.onChange({ target: { value: '7' } });
  tree = panel.renderSync();
  findById(tree, 'practice-district-select').props.onChange({ target: { value: '81' } });
  tree = panel.renderSync();

  const districtForm = findForm(tree, 'Registered Practice State');
  await districtForm.props.onSubmit({ preventDefault() {} });
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Registered practice district updated to South Delhi, Delhi/);
  assert.equal(updatedProfilePayload.practiceDistrictName, 'South Delhi');

  // Video fee: test backend field error on decimals first, then 0 INR video-only save
  findById(tree, 'video-consultation-fee-input').props.onChange({ target: { value: '123.456' } });
  tree = panel.renderSync();
  await findForm(tree, 'Video Consultation Fee').props.onSubmit({ preventDefault() {} });
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Fee must have at most 2 decimal places/);

  findById(tree, 'video-consultation-fee-input').props.onChange({ target: { value: '0' } });
  tree = panel.renderSync();
  await findForm(tree, 'Video Consultation Fee').props.onSubmit({ preventDefault() {} });
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Video consultation fee saved as ₹0\.00/);
  assert.match(text(tree), /video-only consultations/);
  panel.unmount();
});

test('supports clinic includeInactive toggle, view details, create, edit, quick-fee PATCH, deactivate/activate, archive, and stale response protection', async () => {
  const activeClinic = makeClinic({ id: 101, clinicName: 'Alpha Clinic', inClinicFee: 600, active: true });
  const inactiveClinic = makeClinic({ id: 102, clinicName: 'Beta Branch', inClinicFee: 450, active: false, lgdDistrictCode: null });
  let store = [activeClinic, inactiveClinic];
  let postAttempts = 0;
  let offeringsChangedCount = 0;

  const panel = await setupPracticePanel({
    doctorProfile: makeProfile(),
    onOfferingsChanged: () => { offeringsChangedCount += 1; },
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/v2/discovery/districts') {
          return { status: 200, headers: JSON_HEADERS, data: DIRECTORY_FIXTURE };
        }
        if (url === '/doctors/42/locations') {
          const includeInactive = Boolean(config?.params?.includeInactive);
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: includeInactive ? [...store] : store.filter((c) => c.active),
          };
        }
        if (url === '/doctors/42/locations/101') {
          return { status: 200, headers: JSON_HEADERS, data: store.find((c) => c.id === 101) };
        }
        throw new Error(`Unexpected GET ${url}`);
      },
      post: async (url, body) => {
        postAttempts += 1;
        if (postAttempts === 1) {
          const err = new Error('Bad Request');
          err.response = {
            status: 400,
            data: {
              message: 'Validation failed',
              errors: {
                postalCode: 'Postal code must be a valid 6-digit Indian PIN code',
                contactPhone: 'Contact phone must be a valid phone number',
              },
            },
          };
          throw err;
        }
        const created = { ...body, id: 103 };
        store = [...store, created];
        return { status: 201, headers: JSON_HEADERS, data: created };
      },
      put: async (url, body) => {
        if (url === '/doctors/42/locations/101') {
          const updated = { ...body, id: 101 };
          store = store.map((c) => (c.id === 101 ? updated : c));
          return { status: 200, headers: JSON_HEADERS, data: updated };
        }
        throw new Error(`Unexpected PUT ${url}`);
      },
      patch: async (url, body) => {
        const id = Number(url.split('/').pop());
        store = store.map((c) => (c.id === id ? { ...c, ...body } : c));
        return { status: 200, headers: JSON_HEADERS, data: store.find((c) => c.id === id) };
      },
      delete: async (url) => {
        const id = Number(url.split('/').pop());
        store = store.filter((c) => c.id !== id);
        return { status: 204, headers: {}, data: '' };
      },
    },
  });

  // Initial load: active only
  let tree = await panel.render();
  assert.match(text(tree), /Alpha Clinic/);
  assert.doesNotMatch(text(tree), /Beta Branch/);

  // Toggle includeInactive=true -> shows Beta Branch
  findById(tree, 'include-inactive-clinics').props.onChange({ target: { checked: true } });
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Beta Branch/);
  assert.match(text(tree), /Inactive/);

  // Activate Beta Branch via PATCH
  const activateBtns = nodes(tree).filter((n) => n.type === 'button' && text(n).trim() === 'Activate');
  assert.equal(activateBtns.length, 1);
  activateBtns[0].props.onClick();
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Clinic "Beta Branch" activated/);

  // View details via GET /doctors/42/locations/101
  const viewBtn = nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'View Details');
  viewBtn.props.onClick();
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Clinic Details/);
  assert.match(text(tree), /101 High Street, 2nd Floor/);
  findButton(tree, 'Close').props.onClick();
  tree = panel.renderSync();

  // Create clinic -> client completeness check -> server validation error -> fixed submit (201)
  findButton(tree, '+ Add Clinic').props.onClick();
  tree = panel.renderSync();
  const modalForm = nodes(tree).find((n) => n.type === 'form' && findById(n, 'clinic-name-input'));
  await modalForm.props.onSubmit({ preventDefault() {} });
  tree = panel.renderSync();
  assert.match(text(tree), /Clinic name is required/);

  // Fill form with intentionally invalid PIN for server 400 display
  findById(tree, 'clinic-name-input').props.onChange({ target: { value: 'City Care' } });
  findById(tree, 'clinic-address1-input').props.onChange({ target: { value: '45 Main Road' } });
  findById(tree, 'clinic-locality-input').props.onChange({ target: { value: 'Kothrud' } });
  findById(tree, 'clinic-city-input').props.onChange({ target: { value: 'Pune' } });
  findById(tree, 'clinic-state-input').props.onChange({ target: { value: 'Maharashtra' } });
  tree = panel.renderSync();
  findById(tree, 'clinic-lgd-district-input').props.onChange({ target: { value: '490' } });
  findById(tree, 'clinic-pin-input').props.onChange({ target: { value: '00000' } });
  findById(tree, 'clinic-phone-input').props.onChange({ target: { value: 'bad-phone' } });
  findById(tree, 'clinic-fee-input').props.onChange({ target: { value: '800' } });
  tree = panel.renderSync();

  await nodes(tree).find((n) => n.type === 'form' && findById(n, 'clinic-name-input')).props.onSubmit({ preventDefault() {} });
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Postal code must be a valid 6-digit Indian PIN code/);
  assert.match(text(tree), /Contact phone must be a valid phone number/);

  // Fix PIN/phone and submit -> 201
  findById(tree, 'clinic-pin-input').props.onChange({ target: { value: '411038' } });
  findById(tree, 'clinic-phone-input').props.onChange({ target: { value: '+919811112222' } });
  tree = panel.renderSync();
  await nodes(tree).find((n) => n.type === 'form' && findById(n, 'clinic-name-input')).props.onSubmit({ preventDefault() {} });
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Clinic "City Care" added/);
  assert.match(text(tree), /City Care/);

  // Quick fee update PATCH on first clinic
  nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Update Fee').props.onClick();
  tree = panel.renderSync();
  findById(tree, 'quick-fee-101').props.onChange({ target: { value: '900' } });
  tree = panel.renderSync();
  findButton(tree, 'Save Fee').props.onClick();
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /In-clinic consultation fee for "Alpha Clinic" updated to ₹900\.00/);

  // Full edit modal PUT on first clinic
  nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Edit Clinic').props.onClick();
  tree = panel.renderSync();
  findById(tree, 'clinic-name-input').props.onChange({ target: { value: 'Alpha Heart Center' } });
  tree = panel.renderSync();
  await nodes(tree).find((n) => n.type === 'form' && findById(n, 'clinic-name-input')).props.onSubmit({ preventDefault() {} });
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Clinic "Alpha Heart Center" updated/);

  // Archive modal confirmation -> cancel then confirm DELETE
  nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Archive').props.onClick();
  tree = panel.renderSync();
  assert.match(text(tree), /Are you sure you want to archive/);
  findButton(tree, 'Confirm Archive').props.onClick();
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /has been archived/);
  const renderedClinicCards = nodes(tree).filter((n) => n.type === 'article');
  assert.equal(renderedClinicCards.some((card) => text(card).includes('Alpha Heart Center')), false);
  assert.ok(offeringsChangedCount >= 4);
  panel.unmount();
});

test('discards stale includeInactive list responses when toggled rapidly and surfaces 401/403 auth errors', async () => {
  const firstDef = deferred();
  const secondDef = deferred();
  let callIndex = 0;

  const panel = await setupPracticePanel({
    doctorProfile: makeProfile(),
    apiHandlers: {
      get: async (url) => {
        if (url === '/v2/discovery/districts') {
          return { status: 200, headers: JSON_HEADERS, data: DIRECTORY_FIXTURE };
        }
        if (url === '/doctors/42/locations') {
          callIndex += 1;
          return callIndex === 1 ? firstDef.promise : secondDef.promise;
        }
        throw new Error(`Unexpected GET ${url}`);
      },
      patch: async () => {
        const err = new Error('Unauthorized');
        err.response = { status: 401, data: { message: 'Unauthorized' } };
        throw err;
      },
    },
  });

  // Trigger second request (includeInactive=true) before first request resolves
  let tree = panel.renderSync();
  findById(tree, 'include-inactive-clinics').props.onChange({ target: { checked: true } });

  // Newer request resolves first with Inactive clinic, older request resolves later with Old Stale Clinic
  secondDef.resolve({
    status: 200,
    headers: JSON_HEADERS,
    data: [makeClinic({ id: 202, clinicName: 'Latest With Inactive', active: false })],
  });
  firstDef.resolve({
    status: 200,
    headers: JSON_HEADERS,
    data: [makeClinic({ id: 201, clinicName: 'Old Stale Active', active: true })],
  });
  await flush(8);
  tree = panel.renderSync();
  assert.match(text(tree), /Latest With Inactive/);
  assert.doesNotMatch(text(tree), /Old Stale Active/);

  // 401 on mutation surfaces clean session-expired notice
  findButton(tree, 'Activate').props.onClick();
  await flush();
  tree = panel.renderSync();
  assert.match(text(tree), /Your session has expired\. Please sign in again/);
  panel.unmount();
});

test('DoctorDashboard loads /doctors/me, renders Practice & Clinics tab, and api client enforces CSRF header', async () => {
  // 1. Verify DoctorDashboard wiring
  const hooks = [];
  let cursor = 0;
  let pendingLayoutEffects = [];
  let pendingEffects = [];
  let capturedPracticeProps = null;

  const context = vm.createContext({
    h: makeElement,
    Fragment: Symbol('Fragment'),
    useState(initial) {
      const cell = hooks[cursor++] ??= { value: typeof initial === 'function' ? initial() : initial };
      return [
        cell.value,
        (next) => {
          cell.value = typeof next === 'function' ? next(cell.value) : next;
        },
      ];
    },
    useRef(initial) {
      return hooks[cursor++] ??= { current: initial };
    },
    useCallback(fn, deps) {
      const i = cursor++;
      if (!sameDeps(hooks[i]?.deps, deps)) hooks[i] = { fn, deps };
      return hooks[i].fn;
    },
    useLayoutEffect(effect, deps) {
      const i = cursor++;
      if (!sameDeps(hooks[i]?.deps, deps)) {
        pendingLayoutEffects.push(() => {
          hooks[i]?.cleanup?.();
          hooks[i] = { deps, cleanup: effect() };
        });
      }
    },
    useEffect(effect, deps) {
      const i = cursor++;
      if (!sameDeps(hooks[i]?.deps, deps)) {
        pendingEffects.push(() => {
          hooks[i]?.cleanup?.();
          hooks[i] = { deps, cleanup: effect() };
        });
      }
    },
    useAuth: () => ({
      user: { id: 9, email: 'doc@hms.test', role: 'DOCTOR' },
      logout: async () => {},
      formDrafts: { get: () => null },
    }),
    useNavigate: () => () => {},
    api: {
      get: async (url) => {
        if (url === '/doctors/me') return { status: 200, headers: JSON_HEADERS, data: makeProfile() };
        if (url === '/appointments') return { status: 200, headers: JSON_HEADERS, data: [] };
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
    },
    AvailabilityManager: () => ({ type: 'div', props: {}, children: [] }),
    DoctorPracticePanel: (props) => {
      capturedPracticeProps = props;
      return { type: 'section', props: { 'data-testid': 'practice-panel' }, children: [] };
    },
    DoctorVerificationPanel: () => ({ type: 'section', props: {}, children: [] }),
    AppointmentListState: (props) => ({ type: 'div', props: {}, children: props.children }),
    AppointmentMetricsState: () => ({ type: 'div', props: {}, children: [] }),
    VideoRoomModal: () => null,
    requireAppointmentResult,
    requireAppointmentsList,
    requireDoctorManagementProfile,
    mutationErrorMessage,
    MAX_CANCELLATION_REASON_LENGTH: 500,
    buildCancelRequestPayload: () => ({}),
    validateCancellationReason: () => ({ valid: true }),
    formatCancellationNotice: () => '',
    formatCancelledByRole: () => '',
    formatSlotOutcomeLabel: () => '',
    formatCancelledAt: () => '',
    shouldRefreshAfterCancelError: () => false,
    formatFeeInr,
    RequestSequencer,
    executeSequencedRequest,
  });

  const script = new vm.Script(`${dashboardCode}; DoctorDashboard;`);
  const Dashboard = script.runInContext(context);
  const runRender = () => {
    cursor = 0;
    const tree = Dashboard();
    const layoutEffects = pendingLayoutEffects;
    pendingLayoutEffects = [];
    layoutEffects.forEach((fn) => fn());
    const effects = pendingEffects;
    pendingEffects = [];
    effects.forEach((fn) => fn());
    return tree;
  };

  runRender();
  await flush(8);
  let tree = runRender();
  await flush(4);
  tree = runRender();

  const practiceTabBtn = findButton(tree, 'Practice & Clinics');
  assert.ok(practiceTabBtn, 'Practice & Clinics tab button should render');
  practiceTabBtn.props.onClick();
  tree = runRender();
  assert.ok(capturedPracticeProps);
  assert.equal(capturedPracticeProps.doctorProfile.id, 42);
  assert.equal(typeof capturedPracticeProps.onProfileUpdated, 'function');

  // Verify DoctorDashboard rejects mismatched doctor ID updates and accepts matching ID updates
  capturedPracticeProps.onProfileUpdated(makeProfile({ id: 99, videoConsultationFee: 999 }));
  tree = runRender();
  assert.equal(capturedPracticeProps.doctorProfile.id, 42);
  capturedPracticeProps.onProfileUpdated(makeProfile({ id: 42, videoConsultationFee: 775 }));
  tree = runRender();
  assert.equal(capturedPracticeProps.doctorProfile.videoConsultationFee, 775);

  hooks.forEach((h) => h?.cleanup?.());

  // 2. Verify axios client injects CSRF token and sends credentials for practice mutations
  const requests = [];
  const client = createApiClient(async (config) => {
    requests.push({
      method: config.method,
      url: config.url,
      withCredentials: config.withCredentials,
      csrf: config.headers?.get?.('X-CSRF-TOKEN') ?? config.headers?.['X-CSRF-TOKEN'],
    });
    if (config.url === '/auth/csrf') {
      return { status: 200, data: { headerName: 'X-CSRF-TOKEN', token: 'csrf-practice-1' }, headers: {}, config };
    }
    return { status: 204, data: '', headers: {}, config };
  });

  await client.put('/doctors/42/video-fee', { fee: 600 });
  await client.patch('/doctors/42/locations/101', { active: false });
  await client.delete('/doctors/42/locations/101');
  const mutationCalls = requests.filter((r) => r.url !== '/auth/csrf');
  assert.equal(mutationCalls.length, 3);
  mutationCalls.forEach((req) => {
    assert.equal(req.withCredentials, true);
    assert.equal(req.csrf, 'csrf-practice-1');
  });
});

test('unchanged clinic edit skips network, material relocation clears carried district, and unchanged district clear sends clearLgdDistrict', async () => {
  const puneClinic = makeClinic({
    id: 301,
    clinicName: 'Pune Heart Clinic',
    locality: 'Camp',
    city: 'Pune',
    state: 'Maharashtra',
    postalCode: '411001',
    lgdDistrictCode: 490,
  });
  const patches = [];
  const puts = [];
  const panel = await setupPracticePanel({
    doctorProfile: makeProfile({ practiceStateCode: 27, practiceStateName: 'Maharashtra', practiceDistrictCode: 490, practiceDistrictName: 'Pune' }),
    apiHandlers: {
      get: async (url) => {
        if (url === '/v2/discovery/districts') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [{
              code: 27,
              name: 'Maharashtra',
              districts: [
                { code: 490, name: 'Pune' },
                { code: 482, name: 'Mumbai' },
              ],
            }],
          };
        }
        if (url === '/doctors/42/locations') return { status: 200, headers: JSON_HEADERS, data: [puneClinic] };
        throw new Error(`Unexpected GET ${url}`);
      },
      put: async (url, body) => {
        puts.push({ url, body });
        return { status: 200, headers: JSON_HEADERS, data: puneClinic };
      },
      patch: async (url, body) => {
        patches.push({ url, body });
        return {
          status: 200,
          headers: JSON_HEADERS,
          data: { ...puneClinic, ...body, lgdDistrictCode: body.clearLgdDistrict ? null : (body.lgdDistrictCode ?? puneClinic.lgdDistrictCode) },
        };
      },
    },
  });

  let tree = await panel.render();

  // 1. Unchanged edit save does not hit PUT or PATCH
  nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Edit Clinic').props.onClick();
  tree = panel.renderSync();
  await nodes(tree).find((n) => n.type === 'form' && findById(n, 'clinic-name-input')).props.onSubmit({ preventDefault() {} });
  await flush();
  tree = panel.renderSync();
  assert.equal(puts.length, 0);
  assert.equal(patches.length, 0);
  assert.match(text(tree), /No changes to save/);

  // 2. Selecting "Not specified" on unchanged clinic sends clearLgdDistrict: true
  nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Edit Clinic').props.onClick();
  tree = panel.renderSync();
  findById(tree, 'clinic-lgd-district-input').props.onChange({ target: { value: '' } });
  tree = panel.renderSync();
  await nodes(tree).find((n) => n.type === 'form' && findById(n, 'clinic-name-input')).props.onSubmit({ preventDefault() {} });
  await flush();
  assert.deepEqual(patches.at(-1).body, { clearLgdDistrict: true });

  // 3. Changing city to Mumbai clears carried Pune LGD district code automatically in modal state
  tree = panel.renderSync();
  nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Edit Clinic').props.onClick();
  tree = panel.renderSync();
  assert.equal(findById(tree, 'clinic-lgd-district-input').props.value, '490');
  findById(tree, 'clinic-city-input').props.onChange({ target: { value: 'Mumbai' } });
  tree = panel.renderSync();
  assert.equal(findById(tree, 'clinic-lgd-district-input').props.value, '');
  panel.unmount();
});

test('concurrent practice district and video fee saves do not roll back each other in either completion order', async () => {
  for (const feeResolvesFirst of [true, false]) {
    const districtDef = deferred();
    const feeDef = deferred();
    let latestProfile = makeProfile({
      practiceStateCode: 9,
      practiceStateName: 'Uttar Pradesh',
      practiceDistrictCode: 157,
      practiceDistrictName: 'Kanpur Nagar',
      videoConsultationFee: 500,
    });

    const panel = await setupPracticePanel({
      doctorProfile: latestProfile,
      onProfileUpdated: (next) => { latestProfile = next; },
      apiHandlers: {
        get: async (url) => {
          if (url === '/v2/discovery/districts') return { status: 200, headers: JSON_HEADERS, data: DIRECTORY_FIXTURE };
          if (url === '/doctors/42/locations') return { status: 200, headers: JSON_HEADERS, data: [] };
          return { status: 200, headers: JSON_HEADERS, data: [] };
        },
        put: async (url) => {
          if (url === '/doctors/42/practice-district') return districtDef.promise;
          if (url === '/doctors/42/video-fee') return feeDef.promise;
          throw new Error(`Unexpected PUT ${url}`);
        },
      },
    });

    let tree = await panel.render();
    findById(tree, 'practice-district-select').props.onChange({ target: { value: '158' } });
    findById(tree, 'video-consultation-fee-input').props.onChange({ target: { value: '850' } });
    tree = panel.renderSync();

    const districtForm = findForm(tree, 'Registered Practice State');
    const feeForm = findForm(tree, 'Video Consultation Fee');
    const p1 = districtForm.props.onSubmit({ preventDefault() {} });
    const p2 = feeForm.props.onSubmit({ preventDefault() {} });

    const resolveDistrict = () => districtDef.resolve({
      status: 200,
      headers: JSON_HEADERS,
      data: {
        practiceStateCode: 9,
        practiceStateName: 'Uttar Pradesh',
        practiceDistrictCode: 158,
        practiceDistrictName: 'Lucknow',
      },
    });
    const resolveFee = () => feeDef.resolve({ status: 204, headers: {}, data: '' });

    if (feeResolvesFirst) {
      resolveFee();
      await flush();
      resolveDistrict();
    } else {
      resolveDistrict();
      await flush();
      resolveFee();
    }
    await Promise.all([p1, p2]);
    tree = panel.renderSync();

    assert.equal(latestProfile.practiceDistrictCode, 158);
    assert.equal(latestProfile.videoConsultationFee, 850);
    assert.equal(findById(tree, 'video-consultation-fee-input').props.value, '850');
    assert.equal(findById(tree, 'practice-district-select').props.value, '158');
    panel.unmount();
  }
});

test('state-only clinic edit sends clearLgdDistrict, refresh never reverts saved fees, and toggle updates reload filter', async () => {
  // 1. State change clearing district must include clearLgdDistrict: true in PATCH
  const clinic = makeClinic({ state: 'Maharashtra', lgdDistrictCode: 490 });
  const formWithStateChange = { ...clinicToFormValues(clinic), state: 'Delhi', lgdDistrictCode: '' };
  assert.deepEqual(buildClinicPatchPayload(clinic, formWithStateChange), {
    state: 'Delhi',
    clearLgdDistrict: true,
  });

  // 2. Late Refresh Profile & Refresh Clinics cannot revert newly saved fee, and mutation reload respects toggled filter
  const slowProfileDef = deferred();
  const slowClinicsDef = deferred();
  const quickFeeRefreshDef = deferred();
  const toggleClinicsDef = deferred();
  let getLocationsCount = 0;

  const panel = await setupPracticePanel({
    doctorProfile: makeProfile({ videoConsultationFee: 500 }),
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/doctors/me') {
          return slowProfileDef.promise;
        }
        if (url === '/v2/discovery/districts') {
          return { status: 200, headers: JSON_HEADERS, data: DIRECTORY_FIXTURE };
        }
        if (url === '/doctors/42/locations') {
          getLocationsCount += 1;
          if (getLocationsCount === 1) {
            return { status: 200, headers: JSON_HEADERS, data: [makeClinic({ inClinicFee: 700 })] };
          }
          if (getLocationsCount >= 4) {
            return quickFeeRefreshDef.promise;
          }
          if (config?.params?.includeInactive) {
            return {
              status: 200,
              headers: JSON_HEADERS,
              data: [makeClinic({ inClinicFee: 700 }), makeClinic({ id: 102, clinicName: 'Archived Branch', active: false, inClinicFee: 600 })],
            };
          }
          return slowClinicsDef.promise;
        }
        throw new Error(`Unexpected GET ${url}`);
      },
      put: async (url) => {
        if (url === '/doctors/42/video-fee') {
          return { status: 204, headers: {}, data: '' };
        }
        throw new Error(`Unexpected PUT ${url}`);
      },
      patch: async (url, body) => {
        if (url === '/doctors/42/locations/101' && body.active === false) {
          return toggleClinicsDef.promise;
        }
        return {
          status: 200,
          headers: JSON_HEADERS,
          data: makeClinic({ inClinicFee: body.inClinicFee ?? 700, active: body.active ?? true }),
        };
      },
    },
  });

  let tree = await panel.render();

  // Start slow Refresh Profile, then save Video Fee 950; slow Refresh Profile resolves late with 500 -> ignored
  findButton(tree, 'Refresh Profile').props.onClick();
  tree = panel.renderSync();
  findById(tree, 'video-consultation-fee-input').props.onChange({ target: { value: '950' } });
  tree = panel.renderSync();
  await findForm(tree, 'Video Consultation Fee').props.onSubmit({ preventDefault() {} });
  await flush();
  slowProfileDef.resolve({ status: 200, headers: JSON_HEADERS, data: makeProfile({ videoConsultationFee: 500 }) });
  await flush(6);
  tree = panel.renderSync();
  assert.equal(findById(tree, 'video-consultation-fee-input').props.value, '950');

  // Start Deactivate PATCH, toggle Include inactive clinics while PATCH is in-flight, then finish PATCH -> reload keeps includeInactive=true
  findButton(tree, 'Deactivate').props.onClick();
  tree = panel.renderSync();
  const checkbox = nodes(tree).find((n) => n.type === 'input' && n.props?.type === 'checkbox');
  assert.ok(checkbox);
  checkbox.props.onChange({ target: { checked: true } });
  tree = panel.renderSync();

  toggleClinicsDef.resolve({
    status: 200,
    headers: JSON_HEADERS,
    data: makeClinic({ active: false }),
  });
  slowClinicsDef.resolve({ status: 200, headers: JSON_HEADERS, data: [makeClinic({ inClinicFee: 700 })] });
  await flush(8);
  tree = panel.renderSync();
  const lastLocationsCall = panel.apiCalls.filter((c) => c.method === 'GET' && c.url === '/doctors/42/locations').at(-1);
  assert.equal(lastLocationsCall.config?.params?.includeInactive, true);
  assert.match(text(tree), /Archived Branch/);

  // External parent doctorProfile update supersedes earlier Refresh Profile snapshot without shadowing
  panel.setDoctorProfileProp(makeProfile({ verificationStatus: 'SUBMITTED', videoConsultationFee: 950 }));
  tree = panel.renderSync();
  assert.match(text(tree), /SUBMITTED/);

  // Overlapping Refresh Clinics + Quick Fee save clears clinicsLoading so Refresh Clinics & clinic cards stay usable
  findButton(tree, 'Update Fee').props.onClick();
  tree = panel.renderSync();
  const quickInput = findById(tree, 'quick-fee-101');
  assert.ok(quickInput);
  quickInput.props.onChange({ target: { value: '880' } });
  tree = panel.renderSync();
  const saveFeeHandler = findButton(tree, 'Save Fee').props.onClick;

  findButton(tree, 'Refresh Clinics').props.onClick();
  tree = panel.renderSync();
  assert.equal(findButton(tree, 'Loading...')?.props?.disabled, true);

  await saveFeeHandler();
  await flush(4);
  tree = panel.renderSync();
  assert.equal(findButton(tree, 'Refresh Clinics')?.props?.disabled, false);
  assert.match(text(tree), /880/);
  quickFeeRefreshDef.resolve({ status: 200, headers: JSON_HEADERS, data: [makeClinic({ inClinicFee: 700 })] });
  await flush(4);
  tree = panel.renderSync();
  assert.match(text(tree), /880/);
  panel.unmount();
});

test('quick-fee preserves fresher overlapping GET fields, unmount stops late GET, and committed video fee notifies parent', async () => {
  const updatedProfiles = [];
  let offeringsCount = 0;
  const lateMeDef = deferred();

  // Synchronous unmount stops late /doctors/me GET from calling onProfileUpdated
  const panelC = await setupPracticePanel({
    doctorProfile: null,
    onProfileUpdated: (p) => updatedProfiles.push(p),
    onOfferingsChanged: () => { offeringsCount += 1; },
    apiHandlers: {
      get: async (url) => {
        if (url === '/doctors/me') return lateMeDef.promise;
        if (url === '/v2/discovery/districts') return { status: 200, headers: JSON_HEADERS, data: DIRECTORY_FIXTURE };
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
    },
  });
  await flush(2);
  panelC.unmount();
  lateMeDef.resolve({ status: 200, headers: JSON_HEADERS, data: makeProfile({ id: 99 }) });
  await flush(6);
  assert.equal(updatedProfiles.length, 0);

  // Partial quick-fee merge + committed video fee propagation on unmount (tab switch)
  let clinicsFetchCount = 0;
  const freshGetDef = deferred();
  const freshPatchDef = deferred();
  const videoPutDef = deferred();

  const panelD = await setupPracticePanel({
    doctorProfile: makeProfile({ videoConsultationFee: null }),
    onProfileUpdated: (p) => updatedProfiles.push(p),
    onOfferingsChanged: () => { offeringsCount += 1; },
    apiHandlers: {
      get: async (url) => {
        if (url === '/v2/discovery/districts') return { status: 200, headers: JSON_HEADERS, data: DIRECTORY_FIXTURE };
        if (url === '/doctors/42/locations') {
          clinicsFetchCount += 1;
          if (clinicsFetchCount === 1) {
            return { status: 200, headers: JSON_HEADERS, data: [makeClinic()] };
          }
          return freshGetDef.promise;
        }
        throw new Error(`Unhandled GET ${url}`);
      },
      patch: async () => freshPatchDef.promise,
      put: async () => videoPutDef.promise,
    },
  });
  let dTree = await panelD.render();
  findButton(dTree, 'Update Fee').props.onClick();
  dTree = panelD.renderSync();
  findById(dTree, 'quick-fee-101').props.onChange({ target: { value: '910' } });
  dTree = panelD.renderSync();
  const saveD = findButton(dTree, 'Save Fee').props.onClick();
  findButton(dTree, 'Refresh Clinics').props.onClick();
  freshPatchDef.resolve({
    status: 200,
    headers: JSON_HEADERS,
    data: makeClinic({ clinicName: 'Stale Name', addressLine1: 'Stale Addr', inClinicFee: 910 }),
  });
  freshGetDef.resolve({
    status: 200,
    headers: JSON_HEADERS,
    data: [makeClinic({ clinicName: 'Fresher Branch', addressLine1: 'New Road 9', inClinicFee: 700 })],
  });
  await saveD;
  await flush(4);
  dTree = panelD.renderSync();
  assert.match(text(dTree), /Fresher Branch/);
  assert.match(text(dTree), /New Road 9/);
  assert.match(text(dTree), /910/);

  // Switching tabs during first Video Fee PUT still delivers committed fee & offerings change to parent
  findById(dTree, 'video-consultation-fee-input').props.onChange({ target: { value: '650' } });
  dTree = panelD.renderSync();
  const videoPromise = findForm(dTree, 'Video Consultation Fee').props.onSubmit({ preventDefault() {} });
  panelD.unmount();
  videoPutDef.resolve({ status: 204, headers: {} });
  await videoPromise;
  await flush(4);
  assert.equal(updatedProfiles.at(-1)?.videoConsultationFee, 650);
  assert.ok(offeringsCount >= 2);
});

test('DoctorPracticePanel preserves unsaved sibling draft when saving district or video fee updates doctorProfile reference', async () => {
  let currentProfile = makeProfile({ id: 42, practiceStateCode: 27, practiceDistrictCode: 490, videoConsultationFee: 500 });
  const updatedProfiles = [];
  const panel = await setupPracticePanel({
    doctorProfile: currentProfile,
    onProfileUpdated: (next) => {
      currentProfile = { ...next };
      updatedProfiles.push(currentProfile);
    },
    apiHandlers: {
      get: async (url) => {
        if (url === '/v2/discovery/districts') return { status: 200, headers: JSON_HEADERS, data: DIRECTORY_FIXTURE };
        if (url === '/doctors/42/locations') return { status: 200, headers: JSON_HEADERS, data: [makeClinic()] };
        throw new Error(`Unhandled GET ${url}`);
      },
      put: async (url, body) => {
        if (url === '/doctors/42/practice-district') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: {
              doctorId: 42,
              practiceStateCode: body.practiceStateCode,
              practiceStateName: 'Maharashtra',
              practiceDistrictCode: body.practiceDistrictCode,
              practiceDistrictName: 'Mumbai Suburban',
            },
          };
        }
        return { status: 204, headers: {} };
      },
    },
  });

  let tree = await panel.render();
  // Edit unsaved video fee, then save practice district (emits new doctorProfile object ref)
  findById(tree, 'video-consultation-fee-input').props.onChange({ target: { value: '875' } });
  tree = panel.renderSync();
  findById(tree, 'practice-district-select').props.onChange({ target: { value: '486' } });
  tree = panel.renderSync();

  await findForm(tree, 'Registered Practice District').props.onSubmit({ preventDefault() {} });
  await flush(4);
  panel.setDoctorProfileProp(currentProfile);
  tree = panel.renderSync();

  assert.equal(updatedProfiles.at(-1)?.practiceDistrictCode, 486);
  assert.equal(findById(tree, 'video-consultation-fee-input').props.value, '875');
  panel.unmount();
});
