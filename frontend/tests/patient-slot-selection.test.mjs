import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';
import { transformWithOxc } from 'vite';
import { createFormDrafts } from '../src/context/formDrafts.js';
import { createApiClient } from '../src/api/axios.js';
import * as validation from '../src/api/responseValidation.js';
import { RequestSequencer, executeSequencedRequest } from '../src/utils/requestSequencer.js';
import { getSchedulingTodayIso } from '../src/utils/schedulingDate.js';
import * as cancellationHelpers from '../src/utils/appointmentCancellation.js';

function componentSource(path) {
  return readFileSync(new URL(path, import.meta.url), 'utf8')
    .replace(/^import .*\r?\n/gm, '')
    .replace('export default function', 'function');
}

// Run the dashboard JSX and its V2 slot hook with explicit renders and controlled API promises.
const { code: dashboard } = await transformWithOxc(componentSource('../src/pages/PatientDashboard.jsx'),
  'PatientDashboard.jsx', { jsx: { runtime: 'classic', pragma: 'h', pragmaFrag: 'Fragment' } });
const slotHook = componentSource('../src/hooks/usePatientSlots.js');

const A = '2099-06-10';
const B = '2099-06-11';
const OFFER_UUID_A = '11111111-1111-4111-8111-111111111111';
const OFFER_UUID_B = '22222222-2222-4222-8222-222222222222';
const OFFER_UUID_CLINIC2 = '33333333-3333-4333-8333-333333333333';
const OFFER_UUID_VIDEO = '44444444-4444-4444-8444-444444444444';

function offer(slotId, date, startTime, {
  locationId = 201,
  consultationMode = 'IN_CLINIC',
  fee = '700.00',
  offerVersion = OFFER_UUID_A,
} = {}) {
  return {
    slotId,
    date,
    startTime,
    endTime: startTime.replace(':00:00', ':30:00'),
    locationId,
    consultationMode,
    fee,
    currency: 'INR',
    offerVersion,
  };
}

const SLOT_A = offer(31, A, '09:00:00', { locationId: 201, consultationMode: 'IN_CLINIC', fee: '700.00', offerVersion: OFFER_UUID_A });
const SLOT_B = offer(41, B, '14:00:00', { locationId: 201, consultationMode: 'IN_CLINIC', fee: '700.00', offerVersion: OFFER_UUID_B });
const OTHER_CLINIC_SLOT = offer(32, A, '10:00:00', { locationId: 202, consultationMode: 'IN_CLINIC', fee: '950.00', offerVersion: OFFER_UUID_CLINIC2 });
const OTHER_DOCTOR_SLOT = offer(51, A, '16:00:00', { locationId: null, consultationMode: 'VIDEO', fee: '450.00', offerVersion: OFFER_UUID_VIDEO });

const V2_DOCTORS = [
  {
    doctorId: 2,
    firstName: 'Aarav',
    lastName: 'Mehta',
    displayName: 'Dr. Aarav Mehta',
    specialization: { id: 1, name: 'Cardiology' },
    experience: 10,
    qualification: 'MBBS, MD',
    consultationModes: ['IN_CLINIC', 'VIDEO'],
    videoConsultationFee: 500,
    startingInClinicFee: 700,
    currency: 'INR',
    clinics: [
      { id: 201, clinicName: 'Baner Heart Clinic', address: '11 Baner Rd, Pune', locality: 'Baner', city: 'Pune', state: 'Maharashtra', postalCode: '411045', inClinicFee: 700 },
      { id: 202, clinicName: 'Camp Branch', address: '22 MG Rd, Pune', locality: 'Camp', city: 'Pune', state: 'Maharashtra', postalCode: '411001', inClinicFee: 950 },
    ],
  },
  {
    doctorId: 3,
    firstName: 'Neha',
    lastName: 'Rao',
    displayName: 'Dr. Neha Rao',
    specialization: { id: 2, name: 'Dermatology' },
    experience: 7,
    qualification: 'MBBS, DDVL',
    consultationModes: ['VIDEO'],
    videoConsultationFee: 450,
    startingInClinicFee: null,
    currency: 'INR',
    clinics: [],
  },
];

const profile = { id: 7, firstName: 'Test', lastName: 'Patient' };
const user = { id: 1, email: 'patient@test.invalid' };
const json = (data, status = 200) => ({ status, data, headers: { 'content-type': 'application/json' } });
const flush = () => new Promise((resolve) => setImmediate(resolve));
const submitEvent = { preventDefault() {} };

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}

function sameDeps(previous, next) {
  return previous?.length === next.length && next.every((value, i) => Object.is(value, previous[i]));
}

function nodes(tree) {
  if (Array.isArray(tree)) return tree.flatMap(nodes);
  if (!tree || typeof tree !== 'object') return [];
  return [tree, ...nodes(tree.children)];
}

function text(tree) {
  if (Array.isArray(tree)) return tree.map(text).join('');
  if (typeof tree === 'string' || typeof tree === 'number') return String(tree);
  return tree && typeof tree === 'object' ? text(tree.children) : '';
}

async function setup(draft = { bookingReason: 'Routine visit' }, options = {}) {
  const formDrafts = createFormDrafts();
  formDrafts.selectOwner(user.id);
  if (draft && !options.urlSearch) {
    formDrafts.save(user.id, 'booking', draft);
  }
  const hooks = [];
  let cursor = 0;
  let stateWrites = 0;
  let pendingEffects = [];
  const reads = [];
  const posts = [];
  const postPaths = [];
  const getPaths = [];
  let bookingResponse = deferred();
  const appointmentsRefresh = deferred();
  let holdAppointmentsRefresh = false;
  const navigations = [];

  const context = vm.createContext({
    h: (type, props, ...children) => ({ type, props: props ?? {}, children }),
    Fragment: Symbol('fragment'),
    useAuth: () => ({ user, formDrafts, logout: async () => {} }),
    useNavigate: () => (target) => { navigations.push(target); },
    useSearchParams: () => [new URLSearchParams(options.urlSearch ?? '')],
    useLocation: () => ({ search: options.urlSearch ?? '', state: null }),
    useState(initial) {
      const cell = hooks[cursor++] ??= { value: typeof initial === 'function' ? initial() : initial };
      return [cell.value, (next) => {
        stateWrites += 1;
        cell.value = typeof next === 'function' ? next(cell.value) : next;
      }];
    },
    useRef(initial) {
      return hooks[cursor++] ??= { current: initial };
    },
    useCallback(fn, deps) {
      const index = cursor++;
      if (!sameDeps(hooks[index]?.deps, deps)) hooks[index] = { fn, deps };
      return hooks[index].fn;
    },
    useEffect(effect, deps) {
      const index = cursor++;
      if (!sameDeps(hooks[index]?.deps, deps)) {
        pendingEffects.push(() => {
          hooks[index]?.cleanup?.();
          hooks[index] = { deps, cleanup: effect() };
        });
      }
    },
    api: {
      get(path, config) {
        getPaths.push(path);
        if (options.onGet) {
          const override = options.onGet(path, config);
          if (override !== undefined) return override;
        }
        const slotMatch = path.match(/^\/v2\/discovery\/doctors\/(\d+)\/slots$/);
        if (slotMatch) {
          const pending = deferred();
          reads.push({ ...pending, doctorId: slotMatch[1], params: config.params, signal: config.signal });
          // Deliberately settle even after abort to exercise the latest-request check.
          return pending.promise;
        }
        if (path === '/patients/me') return Promise.resolve(json(profile));
        if (path === '/appointments' && holdAppointmentsRefresh) return appointmentsRefresh.promise;
        if (path === '/v2/discovery/doctors') return Promise.resolve(json(V2_DOCTORS));
        if (path === '/appointments/video-status') return Promise.resolve(json({ enabled: false }));
        if (path === '/specializations') return Promise.resolve(json([{ id: 1, name: 'Cardiology' }, { id: 2, name: 'Dermatology' }]));
        if (path === '/appointments') return Promise.resolve(json(options.initialAppointments ?? []));
        assert.fail(`Unexpected GET ${path}`);
      },
      post(path, payload) {
        postPaths.push(path);
        assert.equal(path, '/v2/appointments');
        posts.push(payload);
        return bookingResponse.promise;
      },
    },
    PatientAIAssistant: () => ({ type: 'div', props: {}, children: [] }),
    PatientBillsPanel: () => ({ type: 'div', props: {}, children: [] }),
    VideoRoomModal: () => null,
    ...validation,
    ...cancellationHelpers,
    RequestSequencer,
    executeSequencedRequest,
    getSchedulingTodayIso,
    URLSearchParams,
  });

  const Dashboard = vm.runInContext(slotHook + '\n' + dashboard + '\nPatientDashboard', context);
  function render() {
    cursor = 0;
    pendingEffects = [];
    const view = Dashboard();
    pendingEffects.forEach((effect) => effect());
    return view;
  }
  function find(predicate) {
    const match = nodes(render()).find(predicate);
    assert.ok(match, 'Expected dashboard control');
    return match;
  }
  const byId = (id) => find((node) => node.props.id === id);
  const pick = (id, value) => byId(id).props.onChange({ target: { value } });
  const slots = () => nodes(render()).filter((node) => node.props.className?.startsWith('slot-pill'));
  const settle = async (index, offers) => {
    reads[index].resolve(json(offers));
    await flush();
  };
  const submit = () => find((node) => node.type === 'form').props.onSubmit;
  const confirm = () => find((node) => node.type === 'button' && node.props.type === 'submit');

  render();
  await flush();
  return {
    reads, posts, postPaths, getPaths, navigations, formDrafts,
    getBookingDeferred: () => bookingResponse,
    resetBookingDeferred: () => { bookingResponse = deferred(); },
    appointmentsRefresh, byId, pick, slots, settle, submit, confirm, find,
    show: () => text(render()),
    times: () => slots().map(text),
    writes: () => stateWrites,
    unmount: () => hooks.forEach((cell) => cell?.cleanup?.()),
    startA: () => { pick('appointment-date', A); pick('doctor-select', '2'); },
    holdAppointmentsRefresh: () => { holdAppointmentsRefresh = true; },
  };
}

const chooseB = (dashboardInstance) => dashboardInstance.pick('appointment-date', B);
const v2Confirmation = (selected = SLOT_A, mode = 'IN_CLINIC') => json({
  appointmentId: 91,
  status: 'CONFIRMED',
  slotId: selected.slotId,
  date: selected.date,
  locationId: selected.locationId,
  consultationMode: mode,
  clinicName: mode === 'IN_CLINIC' ? 'Baner Heart Clinic' : null,
  clinicAddress: mode === 'IN_CLINIC' ? '11 Baner Rd, Pune' : null,
  consultationFee: Number(selected.fee),
  offerVersion: selected.offerVersion,
});

test('only date B slots render when B resolves before date A', async () => {
  const dashboard = await setup();
  dashboard.startA();
  chooseB(dashboard);
  assert.deepEqual(dashboard.reads.map((request) => request.params.date), [A, B]);
  assert.equal(dashboard.reads[0].signal.aborted, true);
  await dashboard.settle(1, [SLOT_B]);
  await dashboard.settle(0, [SLOT_A]);
  assert.equal(dashboard.byId('appointment-date').props.value, B);
  assert.deepEqual(dashboard.times(), ['2:00 PM – 2:30 PM · ₹700.00']);
  assert.equal(dashboard.getPaths.includes('/appointment-slots/available'), false);
  dashboard.unmount();
});

test('a late failure preserves the newer results and selection', async () => {
  const dashboard = await setup();
  dashboard.startA();
  chooseB(dashboard);
  await dashboard.settle(1, [SLOT_B]);
  dashboard.slots()[0].props.onClick();
  dashboard.reads[0].reject(new Error('Old request failed'));
  await flush();
  assert.match(dashboard.slots()[0].props.className, /active/);
  assert.equal(dashboard.confirm().props.disabled, false);
  assert.doesNotMatch(dashboard.show(), /Unable to load available slots/);
  dashboard.unmount();
});

test('an older response cannot stop loading while the latest request is pending', async () => {
  const dashboard = await setup();
  dashboard.startA();
  chooseB(dashboard);
  await dashboard.settle(0, [SLOT_A]);
  assert.match(dashboard.show(), /Loading available slots/);
  assert.doesNotMatch(dashboard.show(), /No available slots/);
  assert.deepEqual(dashboard.times(), []);
  await dashboard.settle(1, [SLOT_B]);
  assert.deepEqual(dashboard.times(), ['2:00 PM – 2:30 PM · ₹700.00']);
  dashboard.unmount();
});

test('changing doctors invalidates the pending request for the same date and switches mode to VIDEO doctor', async () => {
  const dashboard = await setup();
  dashboard.startA();
  dashboard.pick('doctor-select', '3');
  assert.equal(dashboard.reads[0].signal.aborted, true);
  assert.equal(dashboard.reads[1].doctorId, '3');
  assert.equal(dashboard.reads[1].params.date, A);
  await dashboard.settle(1, [OTHER_DOCTOR_SLOT]);
  await dashboard.settle(0, [SLOT_A]);
  assert.equal(dashboard.byId('consultation-mode-select').props.value, 'VIDEO');
  assert.deepEqual(dashboard.times(), ['4:00 PM – 4:30 PM · ₹450.00']);
  dashboard.unmount();
});

for (const field of ['appointment-date', 'doctor-select']) {
  test('clearing ' + field + ' cancels the pending request without an unfiltered GET', async () => {
    const dashboard = await setup();
    dashboard.startA();
    dashboard.pick(field, '');
    assert.equal(dashboard.reads.length, 1);
    assert.equal(dashboard.reads[0].signal.aborted, true);
    await dashboard.settle(0, [SLOT_A]);
    assert.deepEqual(dashboard.times(), []);
    assert.doesNotMatch(dashboard.show(), /Loading available slots|No available slots/);
    assert.equal(dashboard.confirm().props.disabled, true);
    dashboard.unmount();
  });
}

test('unmount aborts a pending request and ignores its late response', async () => {
  const dashboard = await setup();
  dashboard.startA();
  dashboard.unmount();
  const writes = dashboard.writes();
  assert.equal(dashboard.reads[0].signal.aborted, true);
  await dashboard.settle(0, [SLOT_A]);
  assert.equal(dashboard.writes(), writes);
});

test('changing the date clears old slots and blocks an old submit before React renders', async () => {
  const dashboard = await setup();
  dashboard.startA();
  await dashboard.settle(0, [SLOT_A]);
  dashboard.slots()[0].props.onClick();
  assert.equal(dashboard.confirm().props.disabled, false);
  const oldSubmit = dashboard.submit();
  const changeDate = dashboard.byId('appointment-date').props.onChange;
  changeDate({ target: { value: B } });
  await oldSubmit(submitEvent);
  assert.deepEqual(dashboard.posts, []);
  assert.deepEqual(dashboard.times(), []);
  assert.equal(dashboard.confirm().props.disabled, true);
  await dashboard.settle(1, [SLOT_B]);
  assert.doesNotMatch(dashboard.slots()[0].props.className, /active/);
  assert.equal(dashboard.confirm().props.disabled, true);
  dashboard.unmount();
});

test('draft restoration cannot put back a stale date or selected slot', async () => {
  const dashboard = await setup({ selectedDoctorId: '2', selectedDate: A, selectedSlotId: SLOT_A.slotId, bookingReason: 'Checkup' });
  assert.equal(dashboard.reads[0].params.date, A);
  chooseB(dashboard);
  await dashboard.settle(1, [SLOT_B]);
  await dashboard.settle(0, [SLOT_A]);
  assert.equal(dashboard.byId('appointment-date').props.value, B);
  assert.deepEqual(dashboard.times(), ['2:00 PM – 2:30 PM · ₹700.00']);
  assert.doesNotMatch(dashboard.slots()[0].props.className, /active/);
  dashboard.unmount();
});

test('V2 slot books with exact offerVersion payload, refreshes slots, and confirms clinic/fee details', async () => {
  const dashboard = await setup();
  dashboard.startA();
  await dashboard.settle(0, [SLOT_A, OTHER_CLINIC_SLOT]);
  // Default clinic 201 only shows clinic 201 slots; switching to 202 shows clinic 202 slots
  assert.deepEqual(dashboard.times(), ['9:00 AM – 9:30 AM · ₹700.00']);
  dashboard.pick('clinic-select', '202');
  assert.deepEqual(dashboard.times(), ['10:00 AM – 10:30 AM · ₹950.00']);

  dashboard.slots()[0].props.onClick();
  const booking = dashboard.submit()(submitEvent);
  const [{ slotId, expectedDate, offerVersion, reason }] = dashboard.posts;
  assert.deepEqual([slotId, expectedDate, offerVersion, reason], [32, A, OFFER_UUID_CLINIC2, 'Routine visit']);
  dashboard.getBookingDeferred().resolve(v2Confirmation(OTHER_CLINIC_SLOT, 'IN_CLINIC'));
  await booking;
  const output = dashboard.show();
  assert.match(output, /Appointment #91 confirmed \(In-Clinic at Baner Heart Clinic\) for .*950\.00/);
  assert.equal(dashboard.reads[1].params.date, A);
  assert.equal(dashboard.byId('appointment-reason').props.value, '');
  await dashboard.settle(1, []);
  assert.match(dashboard.show(), /No available slots for this doctor/);
  dashboard.unmount();
});

test('409 OFFER_CHANGED clears stale selection, refreshes V2 slots, and never falls back to V1 /appointments', async () => {
  const dashboard = await setup();
  dashboard.startA();
  await dashboard.settle(0, [SLOT_A]);
  dashboard.slots()[0].props.onClick();

  const booking = dashboard.submit()(submitEvent);
  dashboard.getBookingDeferred().reject({
    response: {
      status: 409,
      data: { code: 'OFFER_CHANGED', message: 'This appointment offer changed. Refresh the available slots' },
    },
  });
  await booking;

  assert.deepEqual(dashboard.postPaths, ['/v2/appointments']);
  assert.equal(dashboard.getPaths.includes('/appointment-slots/available'), false);
  assert.match(dashboard.show(), /This appointment offer changed\. Refresh the available slots/);
  assert.equal(dashboard.reads.length, 2, 'Should immediately re-fetch V2 slots after 409 OFFER_CHANGED');
  await dashboard.settle(1, []);
  dashboard.unmount();
});

test('deep-link query params preselect doctor, mode, clinic, date, and slot and renders offerSnapshot in My Appointments', async () => {
  const dashboard = await setup(null, {
    urlSearch: `doctorId=3&specialtyId=2&mode=VIDEO&date=${A}&slotId=51&offerVersion=${OFFER_UUID_VIDEO}`,
    initialAppointments: [{
      id: 77,
      status: 'CONFIRMED',
      reason: 'Follow-up video consult',
      createdAt: '2099-06-09T10:00:00',
      doctor: { id: 3, firstName: 'Neha', lastName: 'Rao', verificationStatus: 'VERIFIED', specialization: { name: 'Dermatology' } },
      slot: { id: 51, date: A, startTime: '16:00:00', endTime: '16:30:00' },
      offerSnapshot: {
        locationId: null,
        consultationMode: 'VIDEO',
        clinicName: null,
        clinicAddress: null,
        consultationFee: 450,
        offerVersion: OFFER_UUID_VIDEO,
      },
    }],
  });

  await dashboard.settle(0, [OTHER_DOCTOR_SLOT]);
  assert.equal(dashboard.byId('doctor-select').props.value, '3');
  assert.equal(dashboard.byId('consultation-mode-select').props.value, 'VIDEO');
  assert.match(dashboard.slots()[0].props.className, /active/);

  // Switch to My Appointments tab and verify offerSnapshot renders cleanly
  const apptsTabBtn = dashboard.find((node) => node.type === 'button' && text(node).includes('My Appointments'));
  apptsTabBtn.props.onClick();
  const apptsText = dashboard.show();
  assert.match(apptsText, /Video Consultation/);
  assert.match(apptsText, /₹450\.00/);
  assert.doesNotMatch(apptsText, /Join Video Call/);
  dashboard.unmount();
});

test('a date change supersedes a post-booking refresh already in flight', async () => {
  const dashboard = await setup();
  dashboard.startA();
  await dashboard.settle(0, [SLOT_A]);
  dashboard.slots()[0].props.onClick();
  const booking = dashboard.submit()(submitEvent);
  dashboard.getBookingDeferred().resolve(v2Confirmation(SLOT_A, 'IN_CLINIC'));
  await booking;
  chooseB(dashboard);
  await dashboard.settle(2, [SLOT_B]);
  await dashboard.settle(1, [SLOT_A]);
  assert.deepEqual(dashboard.times(), ['2:00 PM – 2:30 PM · ₹700.00']);
  dashboard.unmount();
});

test('a delayed post-booking handler refreshes the current selection rather than its captured date', async () => {
  const dashboard = await setup();
  dashboard.startA();
  await dashboard.settle(0, [SLOT_A]);
  dashboard.slots()[0].props.onClick();
  const changeDate = dashboard.byId('appointment-date').props.onChange;
  dashboard.holdAppointmentsRefresh();
  const booking = dashboard.submit()(submitEvent);
  dashboard.getBookingDeferred().resolve(v2Confirmation(SLOT_A, 'IN_CLINIC'));
  await flush();
  changeDate({ target: { value: B } });
  dashboard.appointmentsRefresh.resolve(json([]));
  await booking;
  assert.deepEqual(dashboard.reads.map((request) => request.params.date), [A, B, B]);
  await dashboard.settle(2, [SLOT_B]);
  assert.deepEqual(dashboard.times(), ['2:00 PM – 2:30 PM · ₹700.00']);
  dashboard.unmount();
});

test('slots for a different date in the latest response cannot be selected or booked', async () => {
  const dashboard = await setup();
  dashboard.startA();
  await dashboard.settle(0, [SLOT_B]);
  assert.deepEqual(dashboard.times(), []);
  await dashboard.submit()(submitEvent);
  assert.deepEqual(dashboard.posts, []);
  dashboard.unmount();
});

test('a synchronous second submit cannot issue a duplicate V2 booking POST', async () => {
  const dashboard = await setup();
  dashboard.startA();
  await dashboard.settle(0, [SLOT_A]);
  dashboard.slots()[0].props.onClick();
  const submit = dashboard.submit();
  const booking = submit(submitEvent);
  await submit(submitEvent);
  assert.equal(dashboard.posts.length, 1);
  dashboard.getBookingDeferred().resolve(v2Confirmation(SLOT_A, 'IN_CLINIC'));
  await booking;
  dashboard.unmount();
});

test('no silent fallback to /doctors if /v2/discovery/doctors fails', async () => {
  const dashboard = await setup({ bookingReason: '' }, {
    onGet(path) {
      if (path === '/v2/discovery/doctors') {
        return Promise.reject({ response: { status: 503, data: { message: 'Discovery temporarily unavailable' } } });
      }
      return undefined;
    },
  });
  assert.equal(dashboard.getPaths.includes('/doctors'), false);
  dashboard.byId('doctor-select'); // confirms form renders cleanly with error banner + retry
  assert.match(dashboard.show(), /Discovery temporarily unavailable/);
  assert.match(dashboard.show(), /Retry Loading Doctors/);
  dashboard.unmount();
});

test('createApiClient injects X-CSRF-TOKEN and credentials on V2 booking and availability mutations', async () => {
  const seen = [];
  const client = createApiClient(async (request) => {
    seen.push({
      method: request.method,
      url: request.url,
      withCredentials: request.withCredentials,
      csrf: request.headers.get('X-CSRF-TOKEN'),
    });
    if (request.url === '/auth/csrf') {
      return { status: 200, data: { headerName: 'X-CSRF-TOKEN', token: 'csrf-v2-99' }, headers: {}, request };
    }
    return { status: 200, data: {}, headers: {}, request };
  });

  await client.post('/v2/appointments', {
    slotId: 31,
    expectedDate: A,
    offerVersion: OFFER_UUID_A,
    reason: 'Checkup',
  });
  await client.post('/doctor-availability', {
    doctorId: 2,
    date: A,
    startTime: '09:00:00',
    endTime: '10:00:00',
    consultationMode: 'IN_CLINIC',
    locationId: 201,
  });
  await client.put('/doctor-availability/15', {
    doctorId: 2,
    date: B,
    startTime: '10:00:00',
    endTime: '11:00:00',
    consultationMode: 'VIDEO',
    locationId: null,
  });

  const mutations = seen.filter((r) => r.url !== '/auth/csrf');
  assert.equal(mutations.length, 3);
  mutations.forEach((req) => {
    assert.equal(req.withCredentials, true);
    assert.equal(req.csrf, 'csrf-v2-99');
  });
});

test('replaced offerVersion with same slotId is not preselected and 409 clears draft slot intent while preserving reason', async () => {
  const NEW_VERSION = '99999999-9999-4999-8999-999999999999';
  const replacedSlot = offer(31, A, '09:00:00', { locationId: 201, consultationMode: 'IN_CLINIC', fee: '999.00', offerVersion: NEW_VERSION });

  // 1. Deep-link carrying old OFFER_UUID_A must NOT preselect slot 31 now at fee 999 with NEW_VERSION
  const dashReplaced = await setup(null, {
    urlSearch: `doctorId=2&specialtyId=1&mode=IN_CLINIC&locationId=201&date=${A}&slotId=31&offerVersion=${OFFER_UUID_A}`,
  });
  await dashReplaced.settle(0, [replacedSlot]);
  assert.doesNotMatch(dashReplaced.slots()[0].props.className, /active/);
  assert.equal(dashReplaced.confirm().props.disabled, true);
  assert.match(dashReplaced.show(), /previously selected slot offer was updated or replaced/i);
  dashReplaced.unmount();

  // 2. 409 OFFER_CHANGED clears selectedSlotId & selectedOfferVersion from draft and URL while preserving reason
  const dash409 = await setup(
    { bookingReason: 'Persistent headache notes' },
    { urlSearch: `doctorId=2&mode=IN_CLINIC&locationId=201&date=${A}&slotId=31&offerVersion=${OFFER_UUID_A}` },
  );
  dash409.byId('appointment-reason').props.onChange({ target: { value: 'Persistent headache notes' } });
  await dash409.settle(0, [SLOT_A]);
  assert.match(dash409.slots()[0].props.className, /active/);
  const booking = dash409.submit()(submitEvent);
  assert.equal(dash409.posts[0].expectedPatientUserId, 1);
  dash409.getBookingDeferred().reject({
    response: { status: 409, data: { code: 'OFFER_CHANGED', message: 'Offer replaced' } },
  });
  await booking;

  const savedDraft = dash409.formDrafts.get(1, 'booking');
  assert.equal(savedDraft.bookingReason, 'Persistent headache notes');
  assert.equal(savedDraft.selectedSlotId, null);
  assert.equal(savedDraft.selectedOfferVersion, null);
  assert.equal(dash409.navigations.length, 1);
  assert.doesNotMatch(dash409.navigations[0], /slotId=/);
  assert.doesNotMatch(dash409.navigations[0], /offerVersion=/);
  await dash409.settle(1, [replacedSlot]);
  assert.doesNotMatch(dash409.slots()[0].props.className, /active/);
  dash409.unmount();
});

test('deep link for eligible doctor beyond first 50 resolves via single-doctor lookup and missing 404 fails closed', async () => {
  const DOCTOR_99 = {
    doctorId: 99,
    firstName: 'Meera',
    lastName: 'Nair',
    displayName: 'Dr. Meera Nair',
    specialization: { id: 4, name: 'Neurology' },
    experience: 14,
    qualification: 'DM',
    consultationModes: ['VIDEO'],
    videoConsultationFee: 800,
    startingInClinicFee: null,
    currency: 'INR',
    clinics: [],
  };
  const dashFound = await setup(null, {
    urlSearch: `doctorId=99&mode=VIDEO&date=${A}`,
    onGet(path) {
      if (path === '/v2/discovery/doctors/99') return Promise.resolve(json(DOCTOR_99));
      return undefined;
    },
  });
  assert.equal(dashFound.getPaths.includes('/v2/discovery/doctors/99'), true);
  assert.equal(dashFound.byId('doctor-select').props.value, '99');
  assert.equal(dashFound.byId('consultation-mode-select').props.value, 'VIDEO');
  dashFound.unmount();

  const dashMissing = await setup(null, {
    urlSearch: `doctorId=999&mode=VIDEO&date=${A}`,
    onGet(path) {
      if (path === '/v2/discovery/doctors/999') {
        const err = new Error('Not found');
        err.response = { status: 404, data: { message: 'Doctor not found' } };
        return Promise.reject(err);
      }
      return undefined;
    },
  });
  assert.match(dashMissing.show(), /not verified or unavailable/);
  dashMissing.unmount();
});

test('booking reason enforces 255-char boundary and scheduling date uses Asia/Kolkata across midnight', async () => {
  assert.equal(getSchedulingTodayIso('Asia/Kolkata', new Date('2099-06-10T20:00:00Z')), '2099-06-11');

  const dash = await setup({ bookingReason: 'a'.repeat(256) });
  dash.startA();
  await dash.settle(0, [SLOT_A]);
  dash.slots()[0].props.onClick();
  assert.equal(dash.byId('appointment-reason').props.maxLength, 255);
  assert.equal(dash.confirm().props.disabled, true);
  await dash.submit()(submitEvent);
  assert.equal(dash.posts.length, 0);
  assert.match(dash.show(), /cannot exceed 255 characters/);

  // 255 chars is allowed and backend errors.reason is surfaced
  dash.byId('appointment-reason').props.onChange({ target: { value: 'a'.repeat(255) } });
  const booking = dash.submit()(submitEvent);
  assert.equal(dash.posts.length, 1);
  dash.getBookingDeferred().reject({
    response: { status: 400, data: { message: 'Validation failed', errors: { reason: 'Reason size invalid' } } },
  });
  await booking;
  assert.match(dash.show(), /Reason size invalid/);
  dash.unmount();
});

test('selecting a specialization queries filtered discovery doctors and merges doctors beyond initial page', async () => {
  const ORTHO_DOC = {
    doctorId: 88,
    firstName: 'Kabir',
    lastName: 'Sen',
    displayName: 'Dr. Kabir Sen',
    specialization: { id: 3, name: 'Orthopedics' },
    experience: 12,
    qualification: 'MS Ortho',
    consultationModes: ['VIDEO'],
    videoConsultationFee: 650,
    startingInClinicFee: null,
    currency: 'INR',
    clinics: [],
  };

  const dash = await setup({ bookingReason: 'Checkup' }, {
    onGet(path, config) {
      if (path === '/specializations') {
        return Promise.resolve(json([
          { id: 1, name: 'Cardiology' },
          { id: 2, name: 'Dermatology' },
          { id: 3, name: 'Orthopedics' },
        ]));
      }
      if (path === '/v2/discovery/doctors' && config?.params?.specializationId === 3) {
        return Promise.resolve(json([ORTHO_DOC]));
      }
      return undefined;
    },
  });

  dash.pick('specialty-filter', '3');
  await flush();

  assert.match(dash.show(), /Kabir Sen/);
  assert.equal(dash.byId('doctor-select').props.value, '');
  dash.pick('doctor-select', '88');
  await flush();
  assert.equal(dash.byId('doctor-select').props.value, '88');
  dash.unmount();

  // Initial URL/deep-link specialtyId fetches beyond first 50 on mount, and rapid switches ignore stale slow specialty GETs
  const urlSpecDash = await setup(null, {
    urlSearch: 'specialtyId=3&doctorId=88',
    onGet(path, config) {
      if (path === '/specializations') {
        return Promise.resolve(json([
          { id: 1, name: 'Cardiology' },
          { id: 2, name: 'Dermatology' },
          { id: 3, name: 'Orthopedics' },
        ]));
      }
      if (path === '/v2/discovery/doctors' && config?.params?.specializationId === 3) {
        return Promise.resolve(json([ORTHO_DOC]));
      }
      if (path === '/v2/discovery/doctors/88') {
        assert.fail('Should resolve doctor 88 directly via specializationId=3 merge without extra fallback lookup');
      }
      return undefined;
    },
  });
  assert.equal(urlSpecDash.byId('specialty-filter').props.value, '3');
  assert.equal(urlSpecDash.byId('doctor-select').props.value, '88');
  urlSpecDash.unmount();

  const slowOrthoDef = deferred();
  const STALE_DOC = { ...ORTHO_DOC, doctorId: 188, displayName: 'Dr. Stale Ortho' };
  const raceDash = await setup({ bookingReason: 'Checkup' }, {
    onGet(path, config) {
      if (path === '/specializations') {
        return Promise.resolve(json([
          { id: 1, name: 'Cardiology' },
          { id: 2, name: 'Dermatology' },
          { id: 3, name: 'Orthopedics' },
        ]));
      }
      if (path === '/v2/discovery/doctors' && config?.params?.specializationId === 3) {
        return slowOrthoDef.promise;
      }
      if (path === '/v2/discovery/doctors' && config?.params?.specializationId === 1) {
        return Promise.resolve(json([V2_DOCTORS[0]]));
      }
      return undefined;
    },
  });
  raceDash.pick('specialty-filter', '3');
  raceDash.pick('specialty-filter', '1');
  await flush();
  slowOrthoDef.resolve(json([STALE_DOC]));
  await flush();
  raceDash.pick('specialty-filter', '3');
  // Do not settle new request: stale response from aborted earlier request must NOT have polluted doctors list!
  assert.doesNotMatch(raceDash.show(), /Dr\. Stale Ortho/);
  raceDash.unmount();
});

test('vanished deep-linked/drafted slot triggers offerReplaced warning and clears stale slotId/offerVersion while doctor list supports search and 50+ pagination', async () => {
  const vanishedDash = await setup(
    {
      selectedSpecialtyId: '1',
      selectedDoctorId: '2',
      selectedMode: 'IN_CLINIC',
      selectedLocationId: '201',
      selectedDate: A,
      selectedSlotId: 999,
      selectedOfferVersion: OFFER_UUID_A,
      bookingReason: 'Annual exam',
    },
    {
      urlSearch: `doctorId=2&specialtyId=1&mode=IN_CLINIC&locationId=201&date=${A}&slotId=999&offerVersion=${OFFER_UUID_A}`,
    },
  );
  vanishedDash.pick('appointment-reason', 'Annual exam');
  // Server returns only SLOT_A (slot 999 vanished)
  await vanishedDash.settle(0, [SLOT_A]);
  await flush(6);
  const rendered = vanishedDash.show();
  assert.match(rendered, /previously selected slot offer was updated or replaced/i);
  assert.equal(vanishedDash.confirm().props.disabled, true);
  assert.equal(vanishedDash.navigations.at(-1), `/patient?doctorId=2&specialtyId=1&mode=IN_CLINIC&locationId=201&date=${A}`);
  assert.equal(vanishedDash.byId('appointment-reason').props.value, 'Annual exam');
  vanishedDash.unmount();

  // Also verify pure persisted-draft restore clears stale selectedSlotId & selectedOfferVersion when slot vanishes
  const draftVanishedDash = await setup({
    selectedSpecialtyId: '1',
    selectedDoctorId: '2',
    selectedMode: 'IN_CLINIC',
    selectedLocationId: '201',
    selectedDate: A,
    selectedSlotId: 999,
    selectedOfferVersion: OFFER_UUID_A,
    bookingReason: 'Persisted checkup',
  });
  await draftVanishedDash.settle(0, [SLOT_A]);
  await flush(6);
  assert.match(draftVanishedDash.show(), /previously selected slot offer was updated or replaced/i);
  const cleanedDraft = draftVanishedDash.formDrafts.get(user.id, 'booking');
  assert.equal(cleanedDraft?.selectedSlotId ?? null, null);
  assert.equal(cleanedDraft?.selectedOfferVersion ?? null, null);
  assert.equal(draftVanishedDash.byId('appointment-reason').props.value, 'Persisted checkup');
  draftVanishedDash.unmount();

  const pageZeroDocs = Array.from({ length: 50 }, (_, idx) => ({
    ...V2_DOCTORS[0],
    doctorId: 200 + idx,
    displayName: `Dr. Bulk ${idx}`,
  }));
  const pageOneDoc = {
    ...V2_DOCTORS[0],
    doctorId: 999,
    displayName: 'Dr. PageTwo Cardiology',
  };
  const searchedDoc = {
    ...V2_DOCTORS[0],
    doctorId: 777,
    displayName: 'Dr. Searched Match',
  };
  const seenParams = [];
  const pagedDash = await setup({ bookingReason: 'Checkup' }, {
    onGet(path, config) {
      if (path === '/v2/discovery/doctors') {
        seenParams.push(config?.params ?? {});
        if (config?.params?.q === 'Searched') return Promise.resolve(json([searchedDoc]));
        if (config?.params?.page === 1) return Promise.resolve(json([pageOneDoc]));
        return Promise.resolve(json(pageZeroDocs));
      }
      return undefined;
    },
  });

  const loadMoreBtn = pagedDash.find((n) => n.type === 'button' && text(n).trim() === 'Load more doctors');
  assert.ok(loadMoreBtn, 'Expected Load more doctors button when 50 doctors are fetched');
  // Uncommitted typing in search input must not mix into Load more pagination until Search is submitted
  pagedDash.pick('doctor-search-input', 'Uncommitted');
  await loadMoreBtn.props.onClick();
  await flush(6);
  const pageOneCall = seenParams.find((p) => p.page === 1);
  assert.ok(pageOneCall);
  assert.equal(pageOneCall.q ?? undefined, undefined);
  assert.match(pagedDash.show(), /Dr\. PageTwo Cardiology/);

  pagedDash.pick('doctor-search-input', 'Searched');
  const searchBtn = pagedDash.find((n) => n.type === 'button' && text(n).trim() === 'Search');
  assert.ok(searchBtn);
  await searchBtn.props.onClick();
  await flush(6);
  assert.equal(seenParams.some((p) => p.q === 'Searched'), true);
  assert.match(pagedDash.show(), /Dr\. Searched Match/);
  pagedDash.unmount();

  // Replacement search excluding previously selected doctor clears selection and switching back to All resets scope
  const switchedDocs = Array.from({ length: 50 }, (_, idx) => ({
    ...V2_DOCTORS[0],
    doctorId: 2000 + idx,
    displayName: `Dr. Spec1 ${idx}`,
  }));
  const searchOtherDocs = [
    {
      ...V2_DOCTORS[1],
      doctorId: 3001,
      displayName: 'Dr. Other Only',
    },
  ];
  const seenScopeParams = [];
  const scopeDash = await setup({ bookingReason: 'Checkup' }, {
    onGet(path, config) {
      if (path === '/v2/discovery/doctors') {
        seenScopeParams.push(config?.params ?? {});
        if (config?.params?.q === 'OtherOnly') return Promise.resolve(json(searchOtherDocs));
        if (config?.params?.specializationId === 1) return Promise.resolve(json(switchedDocs));
        return Promise.resolve(json(pageZeroDocs));
      }
      return undefined;
    },
  });

  // Select doctor 1 (from pageZeroDocs / V2_DOCTORS), then search for OtherOnly which excludes doctor 1
  scopeDash.pick('doctor-select', '1');
  await flush(4);
  scopeDash.pick('doctor-search-input', 'OtherOnly');
  const scopeSearchBtn = scopeDash.find((n) => n.type === 'button' && text(n).trim() === 'Search');
  assert.ok(scopeSearchBtn);
  await scopeSearchBtn.props.onClick();
  await flush(6);
  assert.equal(scopeDash.byId('doctor-select').props.value, '');

  // Filter to specialty 1 then return to 'all' (empty search) -> must reload 'all' and paginate with no specializationId
  // Filter to specialty 1 then return to 'all' (empty search) -> disables Load more while specialty fetch is pending and resets scope
  let releaseDelayedSpec;
  const delayedSpecDash = await setup({ bookingReason: 'Checkup' }, {
    onGet(path, config) {
      if (path === '/v2/discovery/doctors') {
        if (config?.params?.specializationId === 1) {
          return new Promise((resolve) => {
            releaseDelayedSpec = () => resolve(json(switchedDocs));
          });
        }
        return Promise.resolve(json(pageZeroDocs));
      }
      return undefined;
    },
  });
  assert.ok(delayedSpecDash.find((n) => n.type === 'button' && text(n).trim() === 'Load more doctors'));
  delayedSpecDash.pick('specialty-filter', '1');
  await flush(2);
  const loadMoreDuringSpec = delayedSpecDash.find((n) => n.type === 'button' && text(n).trim() === 'Load more doctors');
  assert.ok(loadMoreDuringSpec);
  assert.equal(loadMoreDuringSpec.props.disabled, true);
  releaseDelayedSpec();
  await flush(4);
  delayedSpecDash.unmount();

  scopeDash.pick('specialty-filter', '1');
  await flush(6);
  scopeDash.pick('specialty-filter', 'all');
  await flush(6);
  const loadMoreAfterAll = scopeDash.find((n) => n.type === 'button' && text(n).trim() === 'Load more doctors');
  assert.ok(loadMoreAfterAll);
  await loadMoreAfterAll.props.onClick();
  await flush(6);
  const lastPagedCall = seenScopeParams.filter((p) => p.page === 1).pop();
  assert.ok(lastPagedCall);
  assert.equal(lastPagedCall.specializationId ?? undefined, undefined);
  scopeDash.unmount();
});
