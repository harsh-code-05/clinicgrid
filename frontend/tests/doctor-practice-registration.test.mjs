import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';
import { transformWithOxc } from 'vite';
import { mutationErrorMessage, requirePracticeDistrictDirectory } from '../src/api/responseValidation.js';

const UP = { code: 9, name: 'Uttar Pradesh', districts: [{ code: 157, name: 'Kanpur Nagar' }] };
const MH = { code: 27, name: 'Maharashtra', districts: [{ code: 490, name: 'Pune' }] };

const source = readFileSync(new URL('../src/pages/DoctorRegisterPage.jsx', import.meta.url), 'utf8')
  .replace(/^import .*\r?\n/gm, '')
  .replace('export default function', 'function');
const { code } = await transformWithOxc(source, 'DoctorRegisterPage.jsx', {
  jsx: { runtime: 'classic', pragma: 'h', pragmaFrag: 'Fragment' },
});
const script = new vm.Script(code + '\nDoctorRegisterPage;');

function nodes(tree) {
  if (Array.isArray(tree)) return tree.flatMap(nodes);
  if (tree === null || typeof tree !== 'object') return [];
  return [tree, ...tree.children.flatMap(nodes)];
}

function mount({ initialDirectoryError = false } = {}) {
  const state = [];
  const effects = [];
  const submissions = [];
  const navigation = [];
  let stateIndex;
  let effectIndex;
  let directoryRequests = 0;
  const context = vm.createContext({
    h: (type, props, ...children) => ({ type, props: props ?? {}, children }),
    useState(initial) {
      const index = stateIndex++;
      if (!(index in state)) state[index] = initial;
      return [state[index], (value) => {
        state[index] = typeof value === 'function' ? value(state[index]) : value;
      }];
    },
    useEffect(effect, dependencies) {
      const index = effectIndex++;
      const previous = effects[index];
      if (!previous || dependencies.some((value, i) => value !== previous.dependencies[i])) {
        previous?.cleanup?.();
        effects[index] = { dependencies, cleanup: effect() };
      }
    },
    useAuth: () => ({ user: null, loading: false }),
    useNavigate: () => (url) => navigation.push(url),
    Link: Symbol('Link'),
    Navigate: Symbol('Navigate'),
    AbortController,
    requirePracticeDistrictDirectory,
    mutationErrorMessage,
    api: {
      async get(path) {
        if (path === '/specializations') return { data: [{ id: 2, name: 'Cardiology' }] };
        assert.equal(path, '/v2/discovery/districts');
        directoryRequests += 1;
        if (initialDirectoryError && directoryRequests === 1) throw new Error('Offline');
        return { headers: { 'content-type': 'application/json' }, data: [UP, MH] };
      },
      async post(path, payload) {
        submissions.push({ path, payload });
        return { status: 201 };
      },
    },
  });
  const render = script.runInContext(context);

  return {
    submissions,
    navigation,
    tree() {
      stateIndex = 0;
      effectIndex = 0;
      return nodes(render());
    },
    field(id) {
      return this.tree().find((node) => node.props.id === id);
    },
    change(name, value) {
      this.field(name).props.onChange({ target: { name, value } });
    },
    submit() {
      return this.tree().find((node) => node.type === 'form').props.onSubmit({ preventDefault() {} });
    },
  };
}

test('registration requires district membership and clears the prior district when the state changes', async () => {
  const page = mount();
  assert.equal(page.field('practiceStateCode').props.disabled, true);
  await new Promise(setImmediate);
  assert.equal(page.field('practiceDistrictCode').props.disabled, true);
  assert.equal(page.field('practiceStateCode').props.required, true);
  assert.equal(page.field('practiceDistrictCode').props.required, true);

  for (const [field, value] of Object.entries({
    firstName: 'Priya', lastName: 'Rao', email: 'doctor@example.invalid',
    password: 'Test-Password-123', qualification: 'MBBS', experience: '5',
  })) page.change(field, value);

  page.change('practiceStateCode', '9');
  assert.deepEqual(nodes(page.field('practiceDistrictCode')).filter((node) => node.type === 'option')
    .map((node) => node.props.value), ['', 157]);
  page.change('practiceDistrictCode', '157');
  page.change('practiceStateCode', '27');
  assert.equal(page.field('practiceDistrictCode').props.value, '');
  assert.deepEqual(nodes(page.field('practiceDistrictCode')).filter((node) => node.type === 'option')
    .map((node) => node.props.value), ['', 490]);
  page.change('practiceDistrictCode', '157');
  await page.submit();
  assert.equal(page.submissions.length, 0);
  assert.ok(page.tree().some((node) => node.props.role === 'alert'
    && node.children.includes('Please select a practice district in your chosen state.')));

  page.change('practiceDistrictCode', '490');
  await page.submit();
  assert.equal(page.submissions[0].path, '/auth/register/doctor');
  assert.equal(page.submissions[0].payload.practiceStateCode, 27);
  assert.equal(page.submissions[0].payload.practiceDistrictCode, 490);
  assert.equal(page.submissions[0].payload.specializationId, 2);
  assert.deepEqual(page.navigation, ['/login?registered=doctor']);
});

test('registration can retry the directory request while retaining entered form fields', async () => {
  const page = mount({ initialDirectoryError: true });
  page.change('firstName', 'Priya');
  await new Promise(setImmediate);
  assert.equal(page.field('practiceStateCode').props.disabled, true);
  const retry = page.tree().find((node) => node.type === 'button' && node.children.includes('Retry'));
  retry.props.onClick();
  page.tree();
  await new Promise(setImmediate);
  assert.equal(page.field('practiceStateCode').props.disabled, false);
  assert.equal(page.field('firstName').props.value, 'Priya');
});
