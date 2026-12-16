import assert from 'node:assert/strict';
import test from 'node:test';
import { createApiClient } from '../src/api/axios.js';
import { configureSchedulingZone, getSchedulingTodayIso, getSchedulingZone } from '../src/utils/schedulingDate.js';

test('API mutations obtain a session token while reads need no token', async () => {
  const requests = [];
  let tokenVersion = 0;
  const client = createApiClient(async (request) => {
    requests.push([request.url, request.headers.get('X-CSRF-TOKEN')]);
    const data = request.url === '/auth/csrf'
      ? { headerName: 'X-CSRF-TOKEN', token: `token-${++tokenVersion}` }
      : {};
    return { status: 200, data };
  });

  await client.get('/auth/me');
  await client.post('/auth/login', {});
  await client.patch('/appointments/42/cancel');
  await client.post('/auth/logout');

  assert.deepEqual(requests, [
    ['/auth/me', undefined],
    ['/auth/csrf', undefined],
    ['/auth/login', 'token-1'],
    ['/auth/csrf', undefined],
    ['/appointments/42/cancel', 'token-2'],
    ['/auth/csrf', undefined],
    ['/auth/logout', 'token-3'],
  ]);
});

test('a failed token bootstrap prevents sending the mutation', async () => {
  const requests = [];
  const client = createApiClient(async (request) => {
    requests.push(request.url);
    return { status: 200, data: { headerName: 'X-CSRF-TOKEN' } };
  });

  await assert.rejects(client.post('/auth/logout'), /Unable to obtain a CSRF token/);
  assert.deepEqual(requests, ['/auth/csrf']);
});

test('csrf interceptor rejects mutation before sending when cookie account switches before /auth/me settles', async () => {
  const sent = [];
  let expiredNotified = 0;
  const client = createApiClient(async (request) => {
    sent.push(request.url);
    if (request.url === '/auth/csrf') {
      return {
        status: 200,
        data: { headerName: 'X-CSRF-TOKEN', token: 'csrf-patient-b', accountId: 20 },
      };
    }
    return { status: 200, data: {} };
  });
  client.startSession(10);
  client.onSessionExpired(() => {
    expiredNotified += 1;
  });

  await assert.rejects(
    client.post('/v2/appointments', { slotId: 31, expectedPatientUserId: 10 }),
    /signed-in account changed/i,
  );
  assert.deepEqual(sent, ['/auth/csrf']);
  assert.equal(expiredNotified, 1);
});

test('startSession discards prior in-flight CSRF request and syncs backend scheduling zone', async () => {
  let resolvePriorCsrf;
  const priorCsrfPending = new Promise((resolve) => {
    resolvePriorCsrf = resolve;
  });
  let csrfCalls = 0;
  let expiredUserB = 0;
  const client = createApiClient(async (request) => {
    if (request.url === '/auth/csrf') {
      csrfCalls += 1;
      if (csrfCalls === 1) {
        return priorCsrfPending;
      }
      return {
        status: 200,
        data: {
          headerName: 'X-CSRF-TOKEN',
          token: 'csrf-user-b',
          accountId: 20,
          schedulingZoneId: 'America/New_York',
        },
      };
    }
    return { status: 200, headers: {}, data: {} };
  });

  try {
    client.startSession(10);
    const oldMutation = client.post('/v2/appointments', { slotId: 1 });
    await new Promise((resolve) => setImmediate(resolve));

    client.startSession(20);
    client.onSessionExpired(() => {
      expiredUserB += 1;
    });

    const newMutationRes = await client.post('/v2/appointments', { slotId: 2 });
    assert.equal(newMutationRes.status, 200);
    assert.equal(expiredUserB, 0);
    assert.equal(csrfCalls, 2);
    assert.equal(getSchedulingZone(), 'America/New_York');
    assert.equal(getSchedulingTodayIso(undefined, new Date('2099-06-11T02:00:00Z')), '2099-06-10');

    resolvePriorCsrf({
      status: 200,
      data: { headerName: 'X-CSRF-TOKEN', token: 'csrf-user-a', accountId: 10 },
    });
    await assert.rejects(oldMutation, /session changed/i);
  } finally {
    configureSchedulingZone('Asia/Kolkata');
  }
});
