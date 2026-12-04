import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';
import { transformWithOxc } from 'vite';
import {
  isDate,
  requirePracticeDistrictDirectory,
  requireV2DiscoveryDoctors,
  requireV2SlotOffers,
} from '../src/api/responseValidation.js';
import { RequestSequencer, executeSequencedRequest } from '../src/utils/requestSequencer.js';
import { getSchedulingTodayIso } from '../src/utils/schedulingDate.js';
import { LOCATION_FILTER_DEFAULTS, discoveryQuery, formatLocation, locationDraft, selectedLocationFilters } from '../src/utils/discoveryLocation.js';

function componentSource(path) {
  return readFileSync(new URL(path, import.meta.url), 'utf8')
    .replace(/^import .*\r?\n/gm, '')
    .replace('export default function', 'function');
}

const { code: discoveryCode } = await transformWithOxc(
  componentSource('../src/pages/DoctorDiscoveryPage.jsx'),
  'DoctorDiscoveryPage.jsx',
  { jsx: { runtime: 'classic', pragma: 'h', pragmaFrag: 'Fragment' } }
);

const flush = () => new Promise((resolve) => setImmediate(resolve));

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

const SAMPLE_DOCTOR = {
  doctorId: 101,
  firstName: 'Aarav',
  lastName: 'Sharma',
  displayName: 'Dr. Aarav Sharma',
  specialization: { id: 1, name: 'Cardiology' },
  experience: 12,
  qualification: 'MBBS, MD',
  bio: 'Experienced cardiologist specializing in preventive cardiology.',
  gender: 'MAN',
  profilePhotoUrl: null,
  consultationModes: ['IN_CLINIC', 'VIDEO'],
  videoConsultationFee: 500,
  startingInClinicFee: 800,
  currency: 'INR',
  clinics: [
    {
      id: 201,
      clinicName: 'Heart Care Clinic',
      address: '123 Civil Lines',
      locality: 'Civil Lines',
      city: 'Kanpur',
      state: 'Uttar Pradesh',
      postalCode: '208001',
      inClinicFee: 800,
    },
  ],
};

async function setup({
  user = null,
  searchParams = new URLSearchParams(),
  apiHandlers = {},
} = {}) {
  const hooks = [];
  let cursor = 0;
  let pendingEffects = [];
  const navigations = [];
  const apiCalls = [];

  let currentParams = searchParams;
  const setParams = (next) => {
    currentParams = typeof next === 'function' ? next(currentParams) : next;
  };

  const JSON_HEADERS = { 'content-type': 'application/json' };
  const wrapJson = (res) => {
    if (res && typeof res === 'object' && !res.headers && 'data' in res) {
      return { status: 200, headers: JSON_HEADERS, ...res };
    }
    return res;
  };

  const defaultApi = {
    get: async (url, config = {}) => {
      apiCalls.push({ url, config });
      if (apiHandlers.get) {
        return wrapJson(await apiHandlers.get(url, config));
      }
      if (url === '/specializations') {
        return { status: 200, headers: JSON_HEADERS, data: [{ id: 1, name: 'Cardiology' }, { id: 2, name: 'Dermatology' }] };
      }
      if (url === '/v2/discovery/doctors') {
        return { status: 200, headers: JSON_HEADERS, data: [SAMPLE_DOCTOR] };
      }
      if (url === '/v2/discovery/districts') {
        return {
          status: 200,
          headers: JSON_HEADERS,
          data: [{ code: 27, name: 'Maharashtra', districts: [{ code: 490, name: 'Pune' }] }],
        };
      }
      return { status: 200, headers: JSON_HEADERS, data: [] };
    },
  };

  const context = vm.createContext({
    h: (type, props, ...children) => (
      typeof type === 'function'
        ? type({ ...(props ?? {}), children })
        : { type, props: props ?? {}, children }
    ),
    Fragment: Symbol('Fragment'),
    useAuth: () => ({ user }),
    useNavigate: () => (target) => {
      navigations.push(target);
    },
    useSearchParams: () => [currentParams, setParams],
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
    useEffect(effect, deps) {
      const i = cursor++;
      if (!sameDeps(hooks[i]?.deps, deps)) {
        pendingEffects.push(() => {
          hooks[i]?.cleanup?.();
          hooks[i] = { deps, cleanup: effect() };
        });
      }
    },
    api: defaultApi,
    isDate,
    getSchedulingTodayIso,
    RequestSequencer,
    executeSequencedRequest,
    requirePracticeDistrictDirectory,
    requireV2DiscoveryDoctors,
    requireV2SlotOffers,
    LOCATION_FILTER_DEFAULTS,
    discoveryQuery,
    formatLocation,
    locationDraft,
    selectedLocationFilters,
    AbortController,
    URLSearchParams,
    PublicHeader: () => ({ type: 'header', props: { className: 'public-header' } }),
    PublicFooter: () => ({ type: 'footer', props: { className: 'public-footer' } }),
    DiscoverySearchForm: (props) => ({ type: 'form', props: { className: 'discovery-search' } }),
    LocationAutocomplete: (props) => ({ type: 'input', props }),
    SectionHeading: (props) => ({ type: 'div', props: { className: 'section-heading' }, children: [props.title] }),
  });

  const script = new vm.Script(`${discoveryCode}; DoctorDiscoveryPage;`);
  const Component = script.runInContext(context);

  async function render() {
    cursor = 0;
    const tree = Component();
    const effectsToRun = pendingEffects;
    pendingEffects = [];
    for (const run of effectsToRun) {
      run();
    }
    await flush();
    return tree;
  }

  function unmount() {
    hooks.forEach((h) => h?.cleanup?.());
  }

  // Initial render
  const initialTree = await render();

  return {
    render,
    unmount,
    getTree: () => initialTree,
    navigations,
    apiCalls,
    getParams: () => currentParams,
    setParams,
  };
}

test('initial loading state is displayed before doctor results arrive', async () => {
  const pending = deferred();
  const { render } = await setup({
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/specializations') return { data: [] };
        if (url === '/v2/discovery/doctors') return pending.promise;
        return { data: [] };
      },
    },
  });

  const tree = await render();
  const allNodes = nodes(tree);
  const loadingNode = allNodes.find((n) => n.props?.className?.includes('discovery-loading'));
  assert.ok(loadingNode, 'discovery-loading element should be rendered while fetching');
  assert.equal(loadingNode.props.role, 'status');
  assert.match(text(loadingNode), /Searching for verified doctors/);
});

test('discovery API error displays error alert and retry button', async () => {
  let callCount = 0;
  const { render } = await setup({
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/specializations') return { data: [] };
        if (url === '/v2/discovery/doctors') {
          callCount += 1;
          throw new Error('Network error');
        }
        return { data: [] };
      },
    },
  });

  // Let effect settle
  await render();
  const tree = await render();
  const allNodes = nodes(tree);
  const errorNode = allNodes.find((n) => n.props?.className?.includes('discovery-error'));
  assert.ok(errorNode, 'discovery-error element should be rendered on failure');
  assert.equal(errorNode.props.role, 'alert');
  assert.match(text(errorNode), /Unable to load doctors/);

  // Verify retry button exists
  const retryBtn = nodes(errorNode).find((n) => n.type === 'button');
  assert.ok(retryBtn, 'Retry button should be present in error state');
  assert.match(text(retryBtn), /Try Again/);

  // Click retry button
  retryBtn.props.onClick();
  await render();
  assert.equal(callCount, 2, 'Clicking retry should invoke API again');
});

test('empty doctor response renders friendly empty state with clear filters button', async () => {
  const { render } = await setup({
    apiHandlers: {
      get: async (url) => {
        if (url === '/specializations') return { data: [] };
        if (url === '/v2/discovery/doctors') return { data: [] };
        return { data: [] };
      },
    },
  });

  await render();
  const tree = await render();
  const allNodes = nodes(tree);
  const emptyNode = allNodes.find((n) => n.props?.className?.includes('discovery-empty'));
  assert.ok(emptyNode, 'discovery-empty should be rendered when no doctors match');
  assert.match(text(emptyNode), /No doctors found/);

  const clearBtn = nodes(emptyNode).find((n) => n.type === 'button');
  assert.ok(clearBtn, 'Clear filters button should be present');
  assert.match(text(clearBtn), /Clear All Filters/);
});

test('successful doctor response renders doctor card with verified badge, modes, clinics, fees', async () => {
  const { render } = await setup();
  await render();
  const tree = await render();

  const allNodes = nodes(tree);
  const doctorCards = allNodes.filter((n) => n.props?.className === 'doctor-card');
  assert.equal(doctorCards.length, 1, 'Should render 1 doctor card');

  const card = doctorCards[0];
  const cardText = text(card);

  assert.match(cardText, /Dr\. Aarav Sharma/, 'Doctor name rendered');
  assert.match(cardText, /Verified/, 'Verified badge rendered');
  assert.match(cardText, /Cardiology/, 'Specialization rendered');
  assert.match(cardText, /12 yrs exp/, 'Experience rendered');
  assert.match(cardText, /MBBS, MD/, 'Qualification rendered');
  assert.match(cardText, /In-Clinic · ₹800/, 'In-clinic fee rendered');
  assert.match(cardText, /Video Consult · ₹500/, 'Video consultation fee rendered');
  assert.match(cardText, /Heart Care Clinic/, 'Clinic name rendered');
  assert.match(cardText, /Kanpur/, 'Clinic city rendered');
  assert.match(cardText, /Book Appointment/, 'Book CTA rendered');

  // Verify contactPhone is NOT rendered
  assert.doesNotMatch(cardText, /contactPhone|9876543210/, 'Clinic phone number must not be exposed');
});

test('clicking Book Appointment redirects unauthenticated user to login with redirect param', async () => {
  const { render, navigations } = await setup({ user: null });
  await render();
  const tree = await render();

  const allNodes = nodes(tree);
  const bookBtn = allNodes.find(
    (n) => n.type === 'button' && n.props?.className?.includes('doctor-card__book-button')
  );
  assert.ok(bookBtn, 'Book Appointment button should exist');

  bookBtn.props.onClick();
  assert.equal(navigations.length, 1);
  assert.equal(
    navigations[0],
    `/login?redirect=${encodeURIComponent('/patient?doctorId=101&specialtyId=1')}`
  );
});

test('clicking Book Appointment navigates authenticated patient directly to /patient', async () => {
  const { render, navigations } = await setup({
    user: { id: 7, role: 'PATIENT' },
  });
  await render();
  const tree = await render();

  const allNodes = nodes(tree);
  const bookBtn = allNodes.find(
    (n) => n.type === 'button' && n.props?.className?.includes('doctor-card__book-button')
  );
  assert.ok(bookBtn, 'Book Appointment button should exist');

  bookBtn.props.onClick();
  assert.equal(navigations.length, 1);
  assert.equal(navigations[0], '/patient?doctorId=101&specialtyId=1');
});

test('URL query parameters are forwarded to backend discovery API', async () => {
  const params = new URLSearchParams('specializationId=1&city=Kanpur&mode=IN_CLINIC');
  const { apiCalls, render } = await setup({ searchParams: params });

  await render();

  const discoveryCall = apiCalls.find((call) => call.url === '/v2/discovery/doctors');
  assert.ok(discoveryCall, 'Should have made a call to /v2/discovery/doctors');
  assert.equal(discoveryCall.config.params.specializationId, '1');
  assert.equal(discoveryCall.config.params.city, 'Kanpur');
  assert.equal(discoveryCall.config.params.mode, 'IN_CLINIC');
});

test('a canonical district reaches doctor discovery and gets a distinct empty state', async () => {
  const location = {
    locationId: '479',
    locationType: 'DISTRICT',
    locationName: 'Mumbai',
    locationState: 'Maharashtra',
  };
  let query;
  const { render } = await setup({
    searchParams: new URLSearchParams({ ...location, city: 'Legacy city' }),
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/v2/discovery/doctors') query = config.params;
        return { data: [] };
      },
    },
  });

  const tree = await render();
  assert.deepEqual({ ...query }, location);
  assert.match(text(tree), /No verified doctors found in this location\./);
});

test('canonical location heading displays selected location name with specialty', async () => {
  const params = new URLSearchParams({
    specializationId: '1',
    locationId: 'mock-mumbai',
    locationType: 'CITY',
    locationName: 'Mumbai',
    locationState: 'Maharashtra',
  });
  const { render } = await setup({ searchParams: params });
  await render();
  const tree = await render();
  const headingNode = nodes(tree).find((n) => n.type === 'h1');
  assert.equal(text(headingNode), 'Cardiology doctors in Mumbai');
});

test('the resolved parent city is forwarded with an area search', async () => {
  const location = {
    locationId: 'mock-mumbai-central',
    locationType: 'AREA',
    locationName: 'Mumbai Central',
    locationState: 'Maharashtra',
    locationParentCity: 'Mumbai',
  };
  const { apiCalls } = await setup({ searchParams: new URLSearchParams(location) });
  const call = apiCalls.find(({ url }) => url === '/v2/discovery/doctors');
  assert.deepEqual({ ...call.config.params }, location);
});

test('rapid filter changes prevent an older slow response from overwriting newer results', async () => {
  const slowRequest = deferred();
  const fastDoctor = { ...SAMPLE_DOCTOR, doctorId: 999, displayName: 'Dr. Fast Doctor' };

  let requestCount = 0;

  const { render, setParams } = await setup({
    apiHandlers: {
      get: async (url, config = {}) => {
        if (url === '/specializations') return { data: [] };
        if (url === '/v2/discovery/doctors') {
          requestCount += 1;
          const currentCount = requestCount;
          if (currentCount === 1) {
            // First search request is slow
            return slowRequest.promise;
          }
          // Second search request finishes immediately
          return { data: [fastDoctor] };
        }
        return { data: [] };
      },
    },
  });

  // Request 1 is started (slow)
  await render();

  // Change search filter to trigger request 2 (fast)
  setParams(new URLSearchParams('city=Pune'));
  await render();
  const tree2 = await render();
  const cardText2 = text(nodes(tree2).find((n) => n.props?.className === 'doctor-card'));
  assert.match(cardText2, /Dr\. Fast Doctor/);

  // Now settle the first (older, slow) request with an older doctor
  slowRequest.resolve({ data: [{ ...SAMPLE_DOCTOR, doctorId: 101, displayName: 'Dr. Old Stale Doctor' }] });
  await flush();

  // Verify that Dr. Fast Doctor remains displayed and was not overwritten by the older response
  const tree3 = await render();
  const cardText3 = text(nodes(tree3).find((n) => n.props?.className === 'doctor-card'));
  assert.match(cardText3, /Dr\. Fast Doctor/, 'Newer fast doctor remains displayed');
  assert.doesNotMatch(cardText3, /Dr\. Old Stale Doctor/, 'Older stale response must be ignored');
});

test('component unmount cancels active in-flight request without errors', async () => {
  const pending = deferred();
  const { unmount } = await setup({
    apiHandlers: {
      get: async (url) => {
        if (url === '/specializations') return { data: [] };
        if (url === '/v2/discovery/doctors') return pending.promise;
        return { data: [] };
      },
    },
  });

  // Unmount component
  unmount();

  // Resolve pending request after unmount
  pending.resolve({ data: [SAMPLE_DOCTOR] });
  await flush();
  // No error thrown
});

test('multi-clinic fees, video-only doctors, state/district browse, HTML rejection, and slot preview handoff work cleanly', async () => {
  const videoOnlyDoc = {
    doctorId: 202,
    firstName: 'Neha',
    lastName: 'Kulkarni',
    displayName: 'Dr. Neha Kulkarni',
    specialization: { id: 2, name: 'Dermatology' },
    experience: 6,
    qualification: 'MBBS, DDVL',
    consultationModes: ['VIDEO'],
    videoConsultationFee: 350,
    startingInClinicFee: null,
    currency: 'INR',
    clinics: [],
  };
  const multiClinicDoc = {
    ...SAMPLE_DOCTOR,
    startingInClinicFee: 600,
    clinics: [
      { id: 301, clinicName: 'Baner Polyclinic', address: '11 Baner Rd', locality: 'Baner', city: 'Pune', state: 'Maharashtra', postalCode: '411045', inClinicFee: 600 },
      { id: 302, clinicName: 'Camp Heart Care', address: '22 MG Rd', locality: 'Camp', city: 'Pune', state: 'Maharashtra', postalCode: '411001', inClinicFee: 950 },
    ],
  };

  const OFFER_1 = '11111111-1111-4111-8111-111111111111';
  const OFFER_2 = '22222222-2222-4222-8222-222222222222';
  const { render, navigations, getParams } = await setup({
    user: { id: 8, role: 'PATIENT' },
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/specializations') return { data: [{ id: 1, name: 'Cardiology' }, { id: 2, name: 'Dermatology' }] };
        if (url === '/v2/discovery/districts') {
          return { data: [{ code: 27, name: 'Maharashtra', districts: [{ code: 490, name: 'Pune' }] }] };
        }
        if (url === '/v2/discovery/doctors') return { data: [multiClinicDoc, videoOnlyDoc] };
        if (url === '/v2/discovery/doctors/101/slots') {
          const d = config.params.date;
          return {
            data: [
              { slotId: 501, date: d, startTime: '09:00:00', endTime: '09:30:00', locationId: 301, consultationMode: 'IN_CLINIC', fee: '600.00', currency: 'INR', offerVersion: OFFER_1 },
              { slotId: 502, date: d, startTime: '11:00:00', endTime: '11:30:00', locationId: 302, consultationMode: 'IN_CLINIC', fee: '950.00', currency: 'INR', offerVersion: OFFER_2 },
            ],
          };
        }
        return { data: [] };
      },
    },
  });

  await render();
  let tree = await render();
  const fullText = text(tree);
  assert.match(fullText, /Baner Polyclinic.*₹600/);
  assert.match(fullText, /Camp Heart Care.*₹950/);
  assert.match(fullText, /Video-only consultations available/);

  // State/District filter selector populates and updates search params to canonical DISTRICT
  const stateSelect = nodes(tree).find((n) => n.props?.['aria-label'] === 'Browse State');
  assert.ok(stateSelect);
  stateSelect.props.onChange({ target: { value: '27' } });
  tree = await render();
  const districtSelect = nodes(tree).find((n) => n.props?.['aria-label'] === 'Browse LGD District');
  districtSelect.props.onChange({ target: { value: '490' } });
  tree = await render();
  nodes(tree).find((n) => n.props?.className === 'filter-panel').props.onSubmit({ preventDefault() {} });
  assert.equal(getParams().get('locationType'), 'DISTRICT');
  assert.equal(getParams().get('locationId'), '490');

  // Expand details drawer, pick clinic 302 and slot 502, and verify booking handoff params
  const detailsBtn = nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Select Clinic & Slots');
  detailsBtn.props.onClick();
  await render();
  tree = await render();
  const selects = nodes(tree).filter((n) => n.type === 'select' && nodes(n).some((o) => text(o).includes('Camp Heart Care')));
  assert.ok(selects.length > 0);
  selects[0].props.onChange({ target: { value: '302' } });
  tree = await render();
  const slotBtns = nodes(tree).filter((n) => n.props?.className?.includes('discovery-slot-btn'));
  assert.equal(slotBtns.length, 1);
  assert.match(text(slotBtns[0]), /₹950/);
  slotBtns[0].props.onClick();
  tree = await render();
  const continueBtn = nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Continue with Selected Slot');
  continueBtn.props.onClick();
  assert.equal(navigations.length, 1);
  assert.match(navigations[0], /doctorId=101/);
  assert.match(navigations[0], /mode=IN_CLINIC/);
  assert.match(navigations[0], /locationId=302/);
  assert.match(navigations[0], /slotId=502/);
  assert.match(navigations[0], new RegExp(`offerVersion=${OFFER_2}`));

  // Non-JSON HTML payload is rejected fail-closed
  const htmlErr = await setup({
    apiHandlers: {
      get: async (url) => {
        if (url === '/specializations') return { status: 200, headers: { 'content-type': 'application/json' }, data: [] };
        if (url === '/v2/discovery/doctors') return { status: 200, headers: { 'content-type': 'text/html' }, data: '<html/>' };
        return { status: 200, headers: { 'content-type': 'application/json' }, data: [] };
      },
    },
  });
  await htmlErr.render();
  const htmlTree = await htmlErr.render();
  assert.match(text(htmlTree), /Unable to load doctors/);
});

test('clearing public preview date before and after resolution cancels request and clears stale slot selection', async () => {
  const OFFER_A = '33333333-3333-4333-8333-333333333333';
  const doc = {
    doctorId: 201,
    firstName: 'Kiran',
    lastName: 'Das',
    displayName: 'Dr. Kiran Das',
    specialization: { id: 1, name: 'Cardiology' },
    consultationModes: ['VIDEO'],
    videoConsultationFee: 500,
    startingInClinicFee: null,
    clinics: [],
  };
  let pendingSlots = [];
  const { render, navigations } = await setup({
    user: { id: 8, role: 'PATIENT' },
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/specializations') return { status: 200, headers: { 'content-type': 'application/json' }, data: [] };
        if (url === '/v2/discovery/districts') return { status: 200, headers: { 'content-type': 'application/json' }, data: [] };
        if (url === '/v2/discovery/doctors') return { status: 200, headers: { 'content-type': 'application/json' }, data: [doc] };
        if (url === '/v2/discovery/doctors/201/slots') {
          const d = config.params.date;
          const p = deferred();
          pendingSlots.push({ date: d, signal: config.signal, ...p });
          return p.promise;
        }
        return { status: 200, headers: { 'content-type': 'application/json' }, data: [] };
      },
    },
  });

  await render();
  let tree = await render();

  // Open drawer -> starts initial slot fetch -> resolve it and select a slot
  nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Select Clinic & Slots').props.onClick();
  await render();
  tree = await render();
  assert.equal(pendingSlots.length, 1);
  pendingSlots[0].resolve({
    status: 200,
    headers: { 'content-type': 'application/json' },
    data: [{
      slotId: 801,
      date: pendingSlots[0].date,
      startTime: '10:00:00',
      endTime: '10:30:00',
      locationId: null,
      consultationMode: 'VIDEO',
      fee: '500.00',
      currency: 'INR',
      offerVersion: OFFER_A,
    }],
  });
  await render();
  tree = await render();
  nodes(tree).find((n) => n.props?.className?.includes('discovery-slot-btn')).props.onClick();
  tree = await render();
  assert.ok(nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Continue with Selected Slot'));

  // Change date to another valid date (leaves request in-flight) then clear date before resolving
  const dateInput = nodes(tree).find((n) => n.type === 'input' && n.props?.type === 'date');
  dateInput.props.onChange({ target: { value: '2099-07-01' } });
  await render();
  tree = await render();
  assert.equal(pendingSlots.length, 2);

  const dateInput2 = nodes(tree).find((n) => n.type === 'input' && n.props?.type === 'date');
  dateInput2.props.onChange({ target: { value: '' } });
  await render();
  tree = await render();
  assert.equal(pendingSlots[1].signal.aborted, true);
  pendingSlots[1].resolve({
    status: 200,
    headers: { 'content-type': 'application/json' },
    data: [{
      slotId: 802,
      date: '2099-07-01',
      startTime: '11:00:00',
      endTime: '11:30:00',
      locationId: null,
      consultationMode: 'VIDEO',
      fee: '500.00',
      currency: 'INR',
      offerVersion: OFFER_A,
    }],
  });
  tree = await render();

  // Stale slots and selection must be gone, and continuing omits date/slotId/offerVersion
  assert.equal(nodes(tree).filter((n) => n.props?.className?.includes('discovery-slot-btn')).length, 0);
  const contBtn = nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Continue to Booking');
  assert.ok(contBtn);
  contBtn.props.onClick();
  assert.equal(navigations.length, 1);
  assert.doesNotMatch(navigations[0], /slotId=/);
  assert.doesNotMatch(navigations[0], /offerVersion=/);
  assert.doesNotMatch(navigations[0], /date=/);
});

test('switching browse state clears previously selected district before submitting discovery search', async () => {
  const { render, getParams } = await setup({
    apiHandlers: {
      get: async (url) => {
        if (url === '/specializations') return { data: [] };
        if (url === '/v2/discovery/districts') {
          return {
            data: [
              { code: 27, name: 'Maharashtra', districts: [{ code: 490, name: 'Pune' }] },
              { code: 29, name: 'Karnataka', districts: [{ code: 525, name: 'Bengaluru Urban' }] },
            ],
          };
        }
        return { data: [] };
      },
    },
  });

  await render();
  let tree = await render();

  nodes(tree).find((n) => n.props?.['aria-label'] === 'Browse State').props.onChange({ target: { value: '27' } });
  tree = await render();
  nodes(tree).find((n) => n.props?.['aria-label'] === 'Browse LGD District').props.onChange({ target: { value: '490' } });
  tree = await render();
  nodes(tree).find((n) => n.props?.className === 'filter-panel').props.onSubmit({ preventDefault() {} });
  assert.equal(getParams().get('locationType'), 'DISTRICT');
  assert.equal(getParams().get('locationId'), '490');

  // Switch state to 29: district selection must clear immediately and not submit previous state's 490
  nodes(tree).find((n) => n.props?.['aria-label'] === 'Browse State').props.onChange({ target: { value: '29' } });
  tree = await render();
  assert.equal(nodes(tree).find((n) => n.props?.['aria-label'] === 'Browse LGD District').props.value, '');
  nodes(tree).find((n) => n.props?.className === 'filter-panel').props.onSubmit({ preventDefault() {} });
  assert.equal(getParams().get('locationType'), null);
  assert.equal(getParams().get('locationId'), null);
});

test('discovery page offers Load more doctors when first page reaches 50 results and appends page 1', async () => {
  const firstPage = Array.from({ length: 50 }, (_, idx) => ({
    ...SAMPLE_DOCTOR,
    doctorId: 100 + idx,
    displayName: `Dr. PageZero ${idx}`,
  }));
  const secondPage = [{
    ...SAMPLE_DOCTOR,
    doctorId: 250,
    displayName: 'Dr. PageOne Specialist',
  }];

  const { render, apiCalls } = await setup({
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/specializations') return { data: [] };
        if (url === '/v2/discovery/districts') return { data: [] };
        if (url === '/v2/discovery/doctors') {
          return { data: config?.params?.page === 1 ? secondPage : firstPage };
        }
        return { data: [] };
      },
    },
  });

  await render();
  let tree = await render();
  const loadMoreBtn = nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Load more doctors');
  assert.ok(loadMoreBtn, 'Expected Load more doctors button when 50 doctors are returned');
  await loadMoreBtn.props.onClick();
  tree = await render();

  assert.equal(
    apiCalls.some((c) => c.url === '/v2/discovery/doctors' && c.config?.params?.page === 1),
    true,
  );
  assert.match(text(tree), /Dr\. PageOne Specialist/);
  assert.equal(nodes(tree).some((n) => n.type === 'button' && text(n).trim() === 'Load more doctors'), false);
});

test('discovery page discards stale Load more doctors response if filters change while in flight', async () => {
  const firstPage = Array.from({ length: 50 }, (_, idx) => ({
    ...SAMPLE_DOCTOR,
    doctorId: 100 + idx,
    displayName: `Dr. InitialPageZero ${idx}`,
  }));
  let resolvePageOne;
  const slowPageOne = new Promise((resolve) => {
    resolvePageOne = resolve;
  });
  const filteredPageZero = [{
    ...SAMPLE_DOCTOR,
    doctorId: 401,
    displayName: 'Dr. FilteredResult Only',
  }];

  const { render } = await setup({
    apiHandlers: {
      get: async (url, config) => {
        if (url === '/specializations') return { data: [] };
        if (url === '/v2/discovery/districts') {
          return { data: [{ code: 27, name: 'Maharashtra', districts: [{ code: 490, name: 'Pune' }] }] };
        }
        if (url === '/v2/discovery/doctors') {
          if (config?.params?.page === 1) return slowPageOne;
          if (String(config?.params?.locationId) === '490') return { data: filteredPageZero };
          return { data: firstPage };
        }
        return { data: [] };
      },
    },
  });

  await render();
  let tree = await render();
  const loadMoreBtn = nodes(tree).find((n) => n.type === 'button' && text(n).trim() === 'Load more doctors');
  assert.ok(loadMoreBtn);
  const pendingLoadMore = loadMoreBtn.props.onClick();

  nodes(tree).find((n) => n.props?.['aria-label'] === 'Browse State').props.onChange({ target: { value: '27' } });
  tree = await render();
  nodes(tree).find((n) => n.props?.['aria-label'] === 'Browse LGD District').props.onChange({ target: { value: '490' } });
  tree = await render();
  nodes(tree).find((n) => n.props?.className === 'filter-panel').props.onSubmit({ preventDefault() {} });
  tree = await render();
  await flush(8);
  tree = await render();
  assert.match(text(tree), /Dr\. FilteredResult Only/);

  resolvePageOne({
    data: [{ ...SAMPLE_DOCTOR, doctorId: 999, displayName: 'Dr. StalePageOne Polluter' }],
  });
  await pendingLoadMore;
  await flush(6);
  tree = await render();
  assert.doesNotMatch(text(tree), /Dr\. StalePageOne Polluter/);
  assert.match(text(tree), /Dr\. FilteredResult Only/);
});
