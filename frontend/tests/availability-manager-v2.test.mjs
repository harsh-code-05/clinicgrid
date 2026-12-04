import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';
import { transformWithOxc } from 'vite';
import {
  CONSULTATION_MODES,
  isDate,
  mutationErrorMessage,
  requireAppointmentsList,
  requireAvailabilityList,
  requireAvailabilityResult,
  requireAvailableSlots,
  requireDoctorLocationsList,
  requireDoctorsList,
  requireSlotGenerationResult,
  requireV2SlotOffers,
} from '../src/api/responseValidation.js';
import { formatFeeInr } from '../src/utils/doctorPractice.js';
import { createFormDrafts } from '../src/context/formDrafts.js';
import { RequestSequencer, executeSequencedRequest } from '../src/utils/requestSequencer.js';
import { addDaysIso, getSchedulingTodayIso } from '../src/utils/schedulingDate.js';

function componentSource(relPath, fnName) {
  return readFileSync(new URL(relPath, import.meta.url), 'utf8')
    .replace(/^import\s+[\s\S]*?\s+from\s+['"][^'"]+['"];?\r?\n?/gm, '')
    .replace(/^import\s+['"][^'"]+['"];?\r?\n?/gm, '')
    .replace(`export default function ${fnName}`, `function ${fnName}`);
}

const { code: amCode } = await transformWithOxc(
  componentSource('../src/components/AvailabilityManager.jsx', 'AvailabilityManager'),
  'AvailabilityManager.jsx',
  { jsx: { runtime: 'classic', pragma: 'h', pragmaFrag: 'Fragment' } },
);

const JSON_HEADERS = { 'content-type': 'application/json' };
const FUTURE_DATE = '2099-06-15';
const OFFER_UUID_1 = '11111111-1111-4111-8111-111111111111';
const OFFER_UUID_2 = '22222222-2222-4222-8222-222222222222';

function makeClinic(overrides = {}) {
  return {
    id: 101,
    clinicName: 'City Care Heart Clinic',
    addressLine1: '101 MG Road',
    addressLine2: null,
    locality: 'Camp',
    city: 'Pune',
    state: 'Maharashtra',
    postalCode: '411001',
    contactPhone: '+919876543210',
    inClinicFee: 700,
    active: true,
    lgdDistrictCode: 490,
    ...overrides,
  };
}

function makeDoctor(overrides = {}) {
  return {
    id: 42,
    firstName: 'Aarav',
    lastName: 'Mehta',
    qualification: 'MBBS, MD',
    experience: 10,
    specialization: { id: 3, name: 'Cardiology' },
    verificationStatus: 'VERIFIED',
    applicationStatus: 'APPROVED',
    videoConsultationFee: 500,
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

function findById(tree, id) {
  return nodes(tree).find((n) => n.props?.id === id);
}

function findButton(tree, label) {
  return nodes(tree).find((n) => n.type === 'button' && text(n).trim() === label);
}

async function setupAM({
  doctorId = 42,
  doctor = makeDoctor(),
  isAdmin = false,
  onSlotsGenerated,
  apiHandlers = {},
} = {}) {
  const formDrafts = createFormDrafts();
  formDrafts.selectOwner(9);
  const hooks = [];
  let cursor = 0;
  let pendingEffects = [];
  const apiCalls = [];

  const mockApi = {
    async get(url, config) {
      apiCalls.push({ method: 'GET', url, config });
      if (apiHandlers.get) return apiHandlers.get(url, config);
      if (/^\/doctors\/\d+\/locations$/.test(url)) {
        return { status: 200, headers: JSON_HEADERS, data: [makeClinic()] };
      }
      if (url === '/appointment-slots/available') {
        return { status: 200, headers: JSON_HEADERS, data: [] };
      }
      if (/^\/v2\/discovery\/doctors\/\d+\/slots$/.test(url)) {
        return { status: 200, headers: JSON_HEADERS, data: [] };
      }
      if (url === '/appointments') {
        return { status: 200, headers: JSON_HEADERS, data: [] };
      }
      return { status: 200, headers: JSON_HEADERS, data: [] };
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
    useMemo(fn, deps) {
      const i = cursor++;
      if (!sameDeps(hooks[i]?.deps, deps)) {
        hooks[i] = { value: fn(), deps };
      }
      return hooks[i].value;
    },
    useCallback(fn, deps) {
      const i = cursor++;
      if (!sameDeps(hooks[i]?.deps, deps)) hooks[i] = { fn, deps };
      return hooks[i].fn;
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
    useAuth: () => ({ user: { id: 9, email: 'doc@hms.test' }, formDrafts }),
    api: mockApi,
    CONSULTATION_MODES,
    isDate,
    mutationErrorMessage,
    requireAppointmentsList,
    requireAvailabilityList,
    requireAvailabilityResult,
    requireAvailableSlots,
    requireDoctorLocationsList,
    requireDoctorsList,
    requireSlotGenerationResult,
    requireV2SlotOffers,
    formatFeeInr,
    RequestSequencer,
    executeSequencedRequest,
    addDaysIso,
    getSchedulingTodayIso,
  });

  const script = new vm.Script(`${amCode}; AvailabilityManager;`);
  const Component = script.runInContext(context);

  function renderSync() {
    cursor = 0;
    const tree = Component({ doctorId, doctor, isAdmin, onSlotsGenerated });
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
    unmount() {
      hooks.forEach((h) => h?.cleanup?.());
    },
  };
}

test('creates IN_CLINIC availability tied to active owned clinic, generates slots, and displays V2 clinic schedule offers', async () => {
  const clinicA = makeClinic({ id: 101, clinicName: 'City Care', inClinicFee: 700 });
  const clinicB = makeClinic({ id: 102, clinicName: 'Baner Branch', inClinicFee: 850 });
  const inactiveFromApi = makeClinic({ id: 103, clinicName: 'Closed Clinic', active: false });
  let postedBody = null;
  let generatedV2 = [];

  const am = await setupAM({
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/doctors/42/locations') {
          assert.equal(config.params.includeInactive, false);
          return { status: 200, headers: JSON_HEADERS, data: [clinicA, clinicB, inactiveFromApi] };
        }
        if (url === '/v2/discovery/doctors/42/slots') {
          return { status: 200, headers: JSON_HEADERS, data: generatedV2 };
        }
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
      post: async (url, body) => {
        if (url === '/doctor-availability') {
          postedBody = body;
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: {
              id: 55,
              date: body.date,
              startTime: body.startTime,
              endTime: body.endTime,
              locationId: body.locationId,
              consultationMode: body.consultationMode,
              doctor: makeDoctor(),
            },
          };
        }
        if (url === '/appointment-slots/55/generate') {
          generatedV2 = [{
            slotId: 901,
            date: FUTURE_DATE,
            startTime: '09:00:00',
            endTime: '09:30:00',
            locationId: 102,
            consultationMode: 'IN_CLINIC',
            fee: '850.00',
            currency: 'INR',
            offerVersion: OFFER_UUID_1,
          }];
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [{
              id: 901,
              date: FUTURE_DATE,
              startTime: '09:00:00',
              endTime: '09:30:00',
              status: 'AVAILABLE',
              doctor: { id: 42 },
            }],
          };
        }
        throw new Error(`Unexpected POST ${url}`);
      },
    },
  });

  let tree = await am.render();
  // Active clinic dropdown excludes inactive clinics
  const clinicOptions = nodes(findById(tree, 'am-clinic-select')).filter((n) => n.type === 'option');
  assert.equal(clinicOptions.length, 2);
  assert.equal(clinicOptions.some((o) => text(o).includes('Closed Clinic')), false);

  // Select Clinic B and submit availability
  findById(tree, 'am-clinic-select').props.onChange({ target: { value: '102' } });
  findById(tree, 'am-avail-date').props.onChange({ target: { value: FUTURE_DATE } });
  tree = am.renderSync();

  const form = nodes(tree).find((n) => n.type === 'form');
  await form.props.onSubmit({ preventDefault() {} });
  await flush();
  tree = am.renderSync();

  assert.deepEqual({ ...postedBody }, {
    doctorId: 42,
    date: FUTURE_DATE,
    startTime: '09:00:00',
    endTime: '12:00:00',
    consultationMode: 'IN_CLINIC',
    locationId: 102,
  });
  assert.match(text(tree), /In-Clinic • Baner Branch/);

  // Generate 30-min slots and verify V2 schedule pill displays clinic name & INR fee
  findButton(tree, 'Generate 30-min Slots').props.onClick();
  await flush(8);
  tree = await am.render();
  assert.match(text(tree), /Baner Branch • ₹850\.00/);
  am.unmount();
});

test('supports VIDEO availability for video-only doctor without physical clinic and supports editing revision via PUT', async () => {
  let putBody = null;
  let v2Offers = [];

  const am = await setupAM({
    doctor: makeDoctor({ videoConsultationFee: 400 }),
    apiHandlers: {
      get: async (url) => {
        if (url === '/doctors/42/locations') {
          // Video-only doctor has zero active clinics
          return { status: 200, headers: JSON_HEADERS, data: [] };
        }
        if (url === '/v2/discovery/doctors/42/slots') {
          return { status: 200, headers: JSON_HEADERS, data: v2Offers };
        }
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
      post: async (url, body) => {
        if (url === '/doctor-availability') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: {
              id: 77,
              date: body.date,
              startTime: body.startTime,
              endTime: body.endTime,
              locationId: body.locationId,
              consultationMode: body.consultationMode,
              doctor: makeDoctor(),
            },
          };
        }
        if (url === '/appointment-slots/77/generate') {
          v2Offers = [{
            slotId: 991,
            date: FUTURE_DATE,
            startTime: '10:00:00',
            endTime: '10:30:00',
            locationId: null,
            consultationMode: 'VIDEO',
            fee: '400.00',
            currency: 'INR',
            offerVersion: OFFER_UUID_2,
          }];
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [{
              id: 991,
              date: FUTURE_DATE,
              startTime: '10:00:00',
              endTime: '10:30:00',
              status: 'AVAILABLE',
              doctor: { id: 42 },
            }],
          };
        }
        throw new Error(`Unexpected POST ${url}`);
      },
      put: async (url, body) => {
        assert.equal(url, '/doctor-availability/77');
        putBody = body;
        return {
          status: 200,
          headers: JSON_HEADERS,
          data: {
            id: 77,
            date: body.date,
            startTime: body.startTime,
            endTime: body.endTime,
            locationId: body.locationId,
            consultationMode: body.consultationMode,
            doctor: makeDoctor(),
          },
        };
      },
    },
  });

  let tree = await am.render();
  // With 0 clinics in default IN_CLINIC mode, submit is disabled and empty clinic guidance appears
  assert.match(text(tree), /No active clinics found for this doctor/);
  assert.equal(findButton(tree, 'Create Availability Window').props.disabled, true);

  // Switch to VIDEO mode -> enabled without any clinic!
  findById(tree, 'am-consultation-mode').props.onChange({ target: { value: 'VIDEO' } });
  findById(tree, 'am-avail-date').props.onChange({ target: { value: FUTURE_DATE } });
  findById(tree, 'am-start-time').props.onChange({ target: { value: '10:00' } });
  findById(tree, 'am-end-time').props.onChange({ target: { value: '11:00' } });
  tree = am.renderSync();
  assert.equal(findButton(tree, 'Create Availability Window').props.disabled, false);

  await nodes(tree).find((n) => n.type === 'form').props.onSubmit({ preventDefault() {} });
  await flush();
  tree = am.renderSync();
  const availCall = am.apiCalls.find((c) => c.method === 'POST' && c.url === '/doctor-availability');
  assert.equal(availCall.body.consultationMode, 'VIDEO');
  assert.equal(availCall.body.locationId, null);

  // Generate VIDEO slot
  findButton(tree, 'Generate 30-min Slots').props.onClick();
  await flush(8);
  tree = await am.render();
  assert.match(text(tree), /Video • ₹400\.00/);
  assert.match(text(tree), /Slots Generated/);

  // Edit availability via PUT clears "Slots Generated" badge so revised offers can be regenerated
  findButton(tree, 'Edit').props.onClick();
  tree = am.renderSync();
  findById(tree, 'am-end-time').props.onChange({ target: { value: '12:00' } });
  tree = am.renderSync();
  await nodes(tree).find((n) => n.type === 'form').props.onSubmit({ preventDefault() {} });
  await flush(8);
  tree = am.renderSync();
  assert.equal(putBody.endTime, '12:00:00');
  assert.equal(putBody.consultationMode, 'VIDEO');
  assert.ok(findButton(tree, 'Generate 30-min Slots'));
  am.unmount();
});

test('prevents VIDEO creation without video fee on doctor profile and discards stale clinic list responses on Admin switch', async () => {
  // 1. Missing video fee on Doctor profile is caught cleanly before POST
  const noFeeAm = await setupAM({
    doctor: makeDoctor({ videoConsultationFee: null }),
    apiHandlers: {
      get: async () => ({ status: 200, headers: JSON_HEADERS, data: [] }),
    },
  });
  let tree = await noFeeAm.render();
  findById(tree, 'am-consultation-mode').props.onChange({ target: { value: 'VIDEO' } });
  findById(tree, 'am-avail-date').props.onChange({ target: { value: FUTURE_DATE } });
  tree = noFeeAm.renderSync();
  await nodes(tree).find((n) => n.type === 'form').props.onSubmit({ preventDefault() {} });
  tree = noFeeAm.renderSync();
  assert.match(text(tree), /Set your Video Consultation Fee/);
  assert.equal(noFeeAm.apiCalls.some((c) => c.method === 'POST'), false);
  noFeeAm.unmount();

  // 2. Stale clinic response when Admin switches selected doctor is ignored
  const doc1Def = deferred();
  const doc2Def = deferred();
  const adminAm = await setupAM({
    doctorId: null,
    doctor: null,
    isAdmin: true,
    apiHandlers: {
      get: async (url) => {
        if (url === '/doctors') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [
              { id: 1, firstName: 'First', lastName: 'Doc' },
              { id: 2, firstName: 'Second', lastName: 'Doc' },
            ],
          };
        }
        if (url === '/doctors/1/locations') return doc1Def.promise;
        if (url === '/doctors/2/locations') return doc2Def.promise;
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
    },
  });

  await adminAm.render(4);
  tree = adminAm.renderSync();
  findById(tree, 'am-doctor-select').props.onChange({ target: { value: '2' } });
  adminAm.renderSync();

  doc2Def.resolve({ status: 200, headers: JSON_HEADERS, data: [makeClinic({ id: 222, clinicName: 'Doctor 2 Clinic' })] });
  doc1Def.resolve({ status: 200, headers: JSON_HEADERS, data: [makeClinic({ id: 111, clinicName: 'Doctor 1 Stale Clinic' })] });
  await flush(8);
  tree = adminAm.renderSync();
  const clinicText = text(findById(tree, 'am-clinic-select'));
  assert.match(clinicText, /Doctor 2 Clinic/);
  assert.doesNotMatch(clinicText, /Doctor 1 Stale Clinic/);
  adminAm.unmount();
});

test('admin switch clears prior doctor availability rows and prevents cross-doctor edit transfer', async () => {
  const adminPutBodies = [];
  const doc1Avail = {
    id: 501,
    date: FUTURE_DATE,
    startTime: '09:00:00',
    endTime: '10:00:00',
    locationId: null,
    consultationMode: 'VIDEO',
    hasRetiredOffers: false,
    doctor: makeDoctor({ id: 1, firstName: 'First', lastName: 'Doc' }),
  };

  const adminAm = await setupAM({
    doctorId: null,
    doctor: null,
    isAdmin: true,
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/doctors') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [
              { id: 1, firstName: 'First', lastName: 'Doc' },
              { id: 2, firstName: 'Second', lastName: 'Doc' },
            ],
          };
        }
        if (url === '/doctors/1/locations' || url === '/doctors/2/locations') {
          return { status: 200, headers: JSON_HEADERS, data: [] };
        }
        if (url === '/doctor-availability') {
          const targetId = String(config?.params?.doctorId ?? '');
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: targetId === '1' ? [doc1Avail] : [],
          };
        }
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
      put: async (url, body) => {
        adminPutBodies.push({ url, body });
        return { status: 200, headers: JSON_HEADERS, data: { ...doc1Avail, ...body } };
      },
    },
  });

  await adminAm.render();
  let tree = await adminAm.render();
  assert.match(text(tree), /Availability ID: #501/);

  // Enter edit mode on Doctor 1's window, then switch selector to Doctor 2
  findButton(tree, 'Edit').props.onClick();
  tree = adminAm.renderSync();
  assert.ok(findButton(tree, 'Save Availability Changes'));

  findById(tree, 'am-doctor-select').props.onChange({ target: { value: '2' } });
  tree = await adminAm.render();

  assert.doesNotMatch(text(tree), /Availability ID: #501/);
  assert.equal(findButton(tree, 'Save Availability Changes'), undefined);
  assert.equal(adminPutBodies.length, 0);
  adminAm.unmount();
});

test('reloads persisted availability windows with retired offers after remount and allows republishing', async () => {
  const clinic = makeClinic({ id: 101, clinicName: 'City Care', inClinicFee: 800 });
  let regenerated = false;

  const am = await setupAM({
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/doctors/42/locations') {
          return { status: 200, headers: JSON_HEADERS, data: [clinic] };
        }
        if (url === '/doctor-availability') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [{
              id: 88,
              date: FUTURE_DATE,
              startTime: '09:00:00',
              endTime: '10:00:00',
              locationId: 101,
              consultationMode: 'IN_CLINIC',
              hasRetiredOffers: !regenerated,
              doctor: makeDoctor(),
            }],
          };
        }
        if (url === '/v2/discovery/doctors/42/slots') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: regenerated && config?.params?.date === FUTURE_DATE ? [{
              slotId: 910,
              date: FUTURE_DATE,
              startTime: '09:00:00',
              endTime: '09:30:00',
              locationId: 101,
              consultationMode: 'IN_CLINIC',
              fee: '800.00',
              currency: 'INR',
              offerVersion: OFFER_UUID_2,
            }] : [],
          };
        }
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
      post: async (url) => {
        if (url === '/appointment-slots/88/generate') {
          regenerated = true;
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [{
              id: 910,
              date: FUTURE_DATE,
              startTime: '09:00:00',
              endTime: '09:30:00',
              status: 'AVAILABLE',
              doctor: { id: 42 },
            }],
          };
        }
        throw new Error(`Unexpected POST ${url}`);
      },
    },
  });

  let tree = await am.render();
  assert.match(text(tree), /Availability ID: #88/);
  const republishBtn = findButton(tree, 'Republish Retired Slots');
  assert.ok(republishBtn, 'Expected Republish Retired Slots button after tab-return remount');
  republishBtn.props.onClick();
  await flush(8);
  tree = await am.render();
  assert.match(text(tree), /City Care • ₹800\.00/);
  assert.match(text(tree), /Slots Generated/);
  am.unmount();
});

test('partial dates skip V2 query and non-JSON legacy/appointment payloads fail closed', async () => {
  const htmlAm = await setupAM({
    apiHandlers: {
      get: async (url) => {
        if (url === '/doctors/42/locations') return { status: 200, headers: JSON_HEADERS, data: [makeClinic()] };
        if (url === '/appointment-slots/available') {
          return { status: 200, headers: { 'content-type': 'text/html' }, data: '<html>Sign in</html>' };
        }
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
    },
  });
  let tree = await htmlAm.render();
  assert.match(text(tree), /unexpected response/i);
  htmlAm.unmount();

  const partialDateAm = await setupAM({
    apiHandlers: {
      get: async (url) => {
        if (url === '/doctors/42/locations') return { status: 200, headers: JSON_HEADERS, data: [makeClinic()] };
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
    },
  });
  tree = await partialDateAm.render();
  const initialV2Calls = partialDateAm.apiCalls.filter((c) => c.url.includes('/v2/discovery/')).length;
  findById(tree, 'am-avail-date').props.onChange({ target: { value: '2099-' } });
  tree = await partialDateAm.render();
  const afterPartialV2Calls = partialDateAm.apiCalls.filter((c) => c.url.includes('/v2/discovery/')).length;
  assert.equal(afterPartialV2Calls, initialV2Calls);
  assert.doesNotMatch(text(tree), /Failed to load schedule/);
  partialDateAm.unmount();
});

test('server hasRetiredOffers overrides stale local flag, queries 365-day horizon, and drops late generate notices on admin switch', async () => {
  let returnRetiredFromServer = false;
  const generateDef = deferred();
  const avail88 = {
    id: 88,
    date: FUTURE_DATE,
    startTime: '09:00:00',
    endTime: '10:00:00',
    locationId: 101,
    consultationMode: 'IN_CLINIC',
    hasRetiredOffers: false,
    doctor: makeDoctor({ id: 1, firstName: 'First', lastName: 'Doc' }),
  };

  const am = await setupAM({
    doctorId: null,
    doctor: null,
    isAdmin: true,
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/doctors') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [
              { id: 1, firstName: 'First', lastName: 'Doc' },
              { id: 2, firstName: 'Second', lastName: 'Doc' },
            ],
          };
        }
        if (url === '/doctors/1/locations' || url === '/doctors/2/locations') {
          return { status: 200, headers: JSON_HEADERS, data: [makeClinic()] };
        }
        if (url === '/doctor-availability') {
          const targetId = String(config?.params?.doctorId ?? '');
          if (targetId === '1') {
            return {
              status: 200,
              headers: JSON_HEADERS,
              data: [{ ...avail88, hasRetiredOffers: returnRetiredFromServer }],
            };
          }
          return { status: 200, headers: JSON_HEADERS, data: [] };
        }
        if (url === '/appointments') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [{ id: 901, status: 'CONFIRMED', doctor: { id: 1 } }],
          };
        }
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
      post: async (url) => {
        if (url === '/appointment-slots/88/generate') {
          return generateDef.promise;
        }
        return { status: 200, headers: JSON_HEADERS, data: { ...avail88, hasRetiredOffers: false } };
      },
    },
  });

  let tree = await am.render();
  // Horizon query requests >= 365 days via explicit fromDate/toDate params
  const availCall = am.apiCalls.find((c) => c.method === 'GET' && c.url === '/doctor-availability');
  assert.ok(availCall.config?.params?.fromDate && availCall.config?.params?.toDate);
  const diffDays = (Date.parse(`${availCall.config.params.toDate}T00:00:00Z`)
    - Date.parse(`${availCall.config.params.fromDate}T00:00:00Z`)) / 86400000;
  assert.ok(diffDays >= 365);

  // Create local window (hasRetiredOffers: false), then simulate server returning hasRetiredOffers: true on refresh
  findById(tree, 'am-avail-date').props.onChange({ target: { value: FUTURE_DATE } });
  tree = am.renderSync();
  await nodes(tree).find((n) => n.type === 'form').props.onSubmit({ preventDefault() {} });
  tree = await am.render();

  returnRetiredFromServer = true;
  findButton(tree, 'Refresh Schedule').props.onClick();
  tree = await am.render();
  const republishBtn = findButton(tree, 'Republish Retired Slots');
  assert.ok(republishBtn, 'Fresh server hasRetiredOffers=true must override stale local row');

  // Start slow slot generation for Doctor 1, then switch Admin selector to Doctor 2
  const genBtn = republishBtn;
  assert.ok(genBtn);
  const genPromise = genBtn.props.onClick();
  tree = am.renderSync();

  // Switch A -> B -> A while A's generation is still in-flight; returning to A must STILL ignore stale notice
  findById(tree, 'am-doctor-select').props.onChange({ target: { value: '2' } });
  tree = am.renderSync();
  assert.equal(findButton(tree, 'Generate Slots'), undefined);
  assert.doesNotMatch(text(tree), /Confirmed Bookings:\s*1/);

  // Filter cleared on doctor switch
  findById(tree, 'am-schedule-date-filter')?.props?.onChange?.({ target: { value: '2099-07-01' } });
  tree = am.renderSync();
  findById(tree, 'am-doctor-select').props.onChange({ target: { value: '1' } });
  tree = am.renderSync();
  assert.equal(findById(tree, 'am-schedule-date-filter')?.props?.value ?? '', '');

  generateDef.resolve({
    status: 200,
    headers: JSON_HEADERS,
    data: [{
      id: 700,
      date: FUTURE_DATE,
      startTime: '09:00:00',
      endTime: '09:30:00',
      status: 'AVAILABLE',
      doctor: { id: 1 },
    }],
  });
  await genPromise;
  await flush(8);
  tree = am.renderSync();
  assert.doesNotMatch(text(tree), /Successfully generated/);
  am.unmount();
});

test('queries V2 offers across more than 30 dates and guards editing an availability linked to an inactive clinic', async () => {
  const manyDates = Array.from({ length: 32 }, (_, idx) => ({
    id: 500 + idx,
    date: addDaysIso('2099-07-01', idx),
    startTime: '09:00:00',
    endTime: '09:30:00',
    locationId: idx === 0 ? 102 : 101,
    consultationMode: 'IN_CLINIC',
    hasRetiredOffers: false,
    doctor: makeDoctor({ id: 42 }),
  }));

  const am = await setupAM({
    doctorId: 42,
    doctor: makeDoctor({ id: 42 }),
    apiHandlers: {
      get: async (url) => {
        if (url === '/doctors/42/locations') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [
              makeClinic({ id: 101, clinicName: 'Active Heart Clinic', active: true }),
              makeClinic({ id: 102, clinicName: 'Paused Clinic', active: false }),
            ],
          };
        }
        if (url === '/doctor-availability') {
          return { status: 200, headers: JSON_HEADERS, data: manyDates };
        }
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
    },
  });

  let tree = await am.render();
  await flush(16);
  tree = am.renderSync();
  const queriedDates = new Set(
    am.apiCalls
      .filter((c) => c.method === 'GET' && c.url === '/v2/discovery/doctors/42/slots')
      .map((c) => c.config?.params?.date),
  );
  assert.equal(queriedDates.size, 32);
  assert.equal(queriedDates.has(addDaysIso('2099-07-01', 31)), true);

  // Edit the first window whose clinic (102) is inactive
  const editButtons = nodes(tree).filter((n) => n.type === 'button' && text(n).trim() === 'Edit');
  assert.ok(editButtons.length > 0);
  editButtons[0].props.onClick();
  tree = am.renderSync();

  const clinicSelect = findById(tree, 'am-clinic-select');
  assert.equal(clinicSelect.props.value, '');
  assert.match(text(tree), /clinic originally linked to this schedule is inactive/i);
  assert.match(text(clinicSelect), /-- Select an active clinic --/);
  const submitBtn = nodes(tree).find((n) => n.type === 'button' && n.props?.type === 'submit');
  assert.equal(submitBtn.props.disabled, true);

  clinicSelect.props.onChange({ target: { value: '101' } });
  tree = am.renderSync();
  assert.equal(findById(tree, 'am-clinic-select').props.value, '101');
  am.unmount();
});

test('formDate changes skip availability refetch, V2 errors preserve booked appointments, inactive-clinic republish disables, and booked pills show offerSnapshot', async () => {
  let availabilityFetches = 0;
  const am = await setupAM({
    doctorId: 42,
    doctor: makeDoctor({ id: 42 }),
    apiHandlers: {
      get: async (url) => {
        if (url === '/doctors/42/locations') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [makeClinic({ id: 101, clinicName: 'Active Heart Clinic', inClinicFee: 800, active: true })],
          };
        }
        if (url === '/doctor-availability') {
          availabilityFetches += 1;
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [
              {
                id: 901,
                date: '2099-07-10',
                startTime: '09:00:00',
                endTime: '09:30:00',
                locationId: 102, // Inactive clinic not in activeClinics
                consultationMode: 'IN_CLINIC',
                hasRetiredOffers: true,
                doctor: makeDoctor({ id: 42 }),
              },
              {
                id: 902,
                date: '2099-07-11',
                startTime: '10:00:00',
                endTime: '10:30:00',
                locationId: 102, // Inactive clinic even before retired offers exist
                consultationMode: 'IN_CLINIC',
                hasRetiredOffers: false,
                doctor: makeDoctor({ id: 42 }),
              },
            ],
          };
        }
        if (url === '/v2/discovery/doctors/42/slots') {
          const err = new Error('Temporary V2 outage');
          err.response = { status: 503, data: { message: 'V2 slot preview unavailable' } };
          return Promise.reject(err);
        }
        if (url === '/appointments') {
          return {
            status: 200,
            headers: JSON_HEADERS,
            data: [
              {
                id: 7001,
                status: 'CONFIRMED',
                reason: 'Follow-up',
                doctor: { id: 42 },
                patient: { firstName: 'Asha', lastName: 'Nair' },
                slot: { date: '2099-07-10', startTime: '09:00:00', endTime: '09:30:00' },
                offerSnapshot: {
                  consultationMode: 'IN_CLINIC',
                  locationId: 101,
                  clinicName: 'Active Heart Clinic',
                  consultationFee: 800,
                },
              },
            ],
          };
        }
        return { status: 200, headers: JSON_HEADERS, data: [] };
      },
    },
  });

  let tree = await am.render();
  await flush(12);
  tree = am.renderSync();

  const fetchesBeforeTyping = availabilityFetches;
  const v2CallsBeforeTyping = am.apiCalls.filter((c) => c.method === 'GET' && c.url.includes('/v2/discovery/doctors/42/slots')).length;
  findById(tree, 'am-avail-date').props.onChange({ target: { value: '2099-07-20' } });
  tree = await am.render();
  await flush(8);
  assert.equal(availabilityFetches, fetchesBeforeTyping);
  assert.equal(
    am.apiCalls.filter((c) => c.method === 'GET' && c.url.includes('/v2/discovery/doctors/42/slots')).length,
    v2CallsBeforeTyping,
  );

  // V2 offer error must show warning without wiping booked appointments + offerSnapshot subtitle
  const renderedText = text(tree);
  assert.match(renderedText, /V2 slot preview unavailable/);
  assert.match(renderedText, /Active Heart Clinic • ₹800\.00/);
  assert.match(renderedText, /Confirmed/);

  // Inactive-clinic availability must keep both Republish Retired Slots and Generate 30-min Slots disabled
  const republishBtn = findButton(tree, 'Republish Retired Slots');
  assert.ok(republishBtn);
  assert.equal(republishBtn.props.disabled, true);
  const generateBtn = findButton(tree, 'Generate 30-min Slots');
  assert.ok(generateBtn);
  assert.equal(generateBtn.props.disabled, true);
  am.unmount();
});
