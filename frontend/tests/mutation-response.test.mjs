import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';
import {
  isDate,
  mutationErrorMessage,
  requireAppointmentResult,
  requireAppointmentsList,
  requireAvailabilityResult,
  requirePatientProfileResult,
  requireSlotGenerationResult,
  requireV2BookingResult,
  requireV2DiscoveryDoctor,
  requireV2DiscoveryDoctors,
  requireV2SlotOffers,
} from '../src/api/responseValidation.js';
import { createFormDrafts } from '../src/context/formDrafts.js';

const json = (data) => ({ status: 200, headers: { 'content-type': 'application/json' }, data });
const html = { status: 200, headers: { 'content-type': 'text/html' }, data: '<html>Sign In</html>' };
const availability = {
  id: 11, doctor: { id: 2 }, date: '2099-01-01', startTime: '09:00:00', endTime: '09:30:00',
};

function loadHandler(component, name, bindings) {
  // Exercise the dashboard callback itself without starting a browser or application server.
  const source = readFileSync(new URL(component, import.meta.url), 'utf8');
  const code = source.match(new RegExp(`const ${name} = (async [\\s\\S]+?\\n  \\});`))?.[1];
  assert.ok(code, `Missing ${name}`);
  return vm.runInNewContext(`(${code})`, bindings);
}

const OFFER_VERSION = '11111111-1111-4111-8111-111111111111';

test('booking rejects HTML and preserves the form for a manual retry', async () => {
  const values = {
    selectedSpecialtyId: 'all',
    selectedDoctorId: '2',
    selectedDate: '2099-01-01',
    selectedSlotId: 3,
    bookingReason: 'Fixture reason',
  };
  const initial = { ...values };
  const formDrafts = createFormDrafts();
  formDrafts.selectOwner(7);
  let success = '';
  let error = '';
  let busy;
  const submit = loadHandler('../src/pages/PatientDashboard.jsx', 'handleBookSubmit', {
    ...values, user: { id: 7 }, patientProfile: { id: 1 }, profileNotFound: false, formDrafts,
    doctors: [{
      doctorId: 2,
      consultationModes: ['VIDEO'],
      videoConsultationFee: 400,
      clinics: [],
    }],
    selectedModeRef: { current: 'VIDEO' },
    selectedLocationIdRef: { current: '' },
    bookingInProgress: { current: false }, isDate, getTodayIso: () => '2098-01-01',
    getCurrentSlot: () => ({
      slotId: values.selectedSlotId,
      date: values.selectedDate,
      locationId: null,
      consultationMode: 'VIDEO',
      fee: '400.00',
      currency: 'INR',
      offerVersion: OFFER_VERSION,
    }),
    api: { post: async () => html },
    requireV2BookingResult, mutationErrorMessage,
    formatConsultationFee: (v) => `₹${v}`,
    formatDate: (d) => d,
    setBookingError: (message) => { error = message; },
    setBookingSuccess: (message) => { success = message; },
    selectSlot: (value) => { values.selectedSlotId = value; },
    setBookingReason: (value) => { values.bookingReason = value; },
    setIsBooking: (value) => { busy = value; },
    fetchAppointments: () => assert.fail('unexpected refresh'),
    refreshSlots: () => assert.fail('unexpected refresh'),
  });
  await submit({ preventDefault() {} });

  assert.equal(success, '');
  assert.match(error, /unexpected response/);
  assert.equal(busy, false);
  assert.deepEqual(values, initial);
  assert.deepEqual({ ...formDrafts.get(7, 'booking') }, {
    ...initial,
    selectedMode: 'VIDEO',
    selectedLocationId: '',
    selectedOfferVersion: OFFER_VERSION,
  });
});

test('V2 discovery, slot offer, and booking validators enforce exact JSON schemas', () => {
  assert.throws(() => requireV2DiscoveryDoctors(html), /unexpected response/);
  assert.throws(
    () => requireV2SlotOffers(json([{ slotId: 1, date: '2099-01-01', startTime: '09:00', endTime: '09:30', consultationMode: 'VIDEO', locationId: 5, fee: '100', currency: 'INR', offerVersion: OFFER_VERSION }]), '2099-01-01'),
    /unexpected response/,
  );
  assert.throws(
    () => requireV2BookingResult(json({ appointmentId: 1, status: 'CONFIRMED', slotId: 2, date: '2099-01-01', offerVersion: 'bad', consultationMode: 'VIDEO', consultationFee: 100 }), { slotId: 2, expectedDate: '2099-01-01', offerVersion: OFFER_VERSION, expectedConsultationMode: 'VIDEO', expectedLocationId: null, expectedFee: '100.00' }),
    /unexpected response/,
  );

  // Decimal normalization accepts equivalent BigDecimal/number representations
  const normalizedOk = requireV2BookingResult(
    json({ appointmentId: 11, status: 'CONFIRMED', slotId: 2, date: '2099-01-01', offerVersion: OFFER_VERSION, consultationMode: 'VIDEO', locationId: null, consultationFee: 700 }),
    { slotId: 2, expectedDate: '2099-01-01', offerVersion: OFFER_VERSION, expectedConsultationMode: 'VIDEO', expectedLocationId: null, expectedFee: '700.00' },
  );
  assert.equal(normalizedOk.appointmentId, 11);

  // Conflicting consultation mode, clinic ID, or changed/missing fee fail closed
  const mismatchedCases = [
    // VIDEO response for IN_CLINIC expectation
    { payload: { appointmentId: 1, status: 'CONFIRMED', slotId: 2, date: '2099-01-01', offerVersion: OFFER_VERSION, consultationMode: 'VIDEO', locationId: null, consultationFee: 700 }, expected: { slotId: 2, expectedDate: '2099-01-01', offerVersion: OFFER_VERSION, expectedConsultationMode: 'IN_CLINIC', expectedLocationId: 10, expectedFee: '700.00' } },
    // Wrong clinic ID
    { payload: { appointmentId: 1, status: 'CONFIRMED', slotId: 2, date: '2099-01-01', offerVersion: OFFER_VERSION, consultationMode: 'IN_CLINIC', locationId: 99, consultationFee: 700 }, expected: { slotId: 2, expectedDate: '2099-01-01', offerVersion: OFFER_VERSION, expectedConsultationMode: 'IN_CLINIC', expectedLocationId: 10, expectedFee: '700.00' } },
    // Changed fee
    { payload: { appointmentId: 1, status: 'CONFIRMED', slotId: 2, date: '2099-01-01', offerVersion: OFFER_VERSION, consultationMode: 'IN_CLINIC', locationId: 10, consultationFee: 850 }, expected: { slotId: 2, expectedDate: '2099-01-01', offerVersion: OFFER_VERSION, expectedConsultationMode: 'IN_CLINIC', expectedLocationId: 10, expectedFee: '700.00' } },
    // Missing fee when expectedFee is provided
    { payload: { appointmentId: 1, status: 'CONFIRMED', slotId: 2, date: '2099-01-01', offerVersion: OFFER_VERSION, consultationMode: 'VIDEO', locationId: null, consultationFee: null }, expected: { slotId: 2, expectedDate: '2099-01-01', offerVersion: OFFER_VERSION, expectedConsultationMode: 'VIDEO', expectedLocationId: null, expectedFee: '400.00' } },
  ];
  for (const { payload, expected } of mismatchedCases) {
    assert.throws(() => requireV2BookingResult(json(payload), expected), /unexpected response/);
  }
});

test('HTML cannot mark slot generation complete or trigger a schedule refresh', async () => {
  let error;
  const generationLockRef = { current: false };
  const generate = loadHandler('../src/components/AvailabilityManager.jsx', 'handleGenerateSlots', {
    api: { post: async () => html },
    requireSlotGenerationResult, mutationErrorMessage,
    generationLockRef, generatedAvailabilityIds: new Set(),
    setIsGeneratingId: () => {},
    setGenerationError: (message) => { error = message; },
    setGenerationSuccess: (message) => assert.equal(message, ''),
    setGeneratedAvailabilityIds: () => assert.fail('marked generated'),
    setRefreshIndex: () => assert.fail('unexpected refresh'),
  });
  await generate(availability);

  assert.match(error, /unexpected response/);
  assert.equal(generationLockRef.current, false);
});

test('mutation validators reject HTML and incomplete or mismatched JSON', () => {
  const profile = {
    id: 8, user: { id: 7 }, firstName: 'Fixture', lastName: 'Patient',
    dateOfBirth: '2000-02-29', gender: 'OTHER', phone: '1234567890',
  };
  const slot = { ...availability, id: 12, status: 'AVAILABLE' };
  const request = { doctorId: 2, date: availability.date };
  const matchesAppointment = (data) => data.id === 9;
  for (const validate of [
    (response) => requireAppointmentResult(response, 'CONFIRMED', matchesAppointment),
    (response) => requirePatientProfileResult(response, 7),
    (response) => requireAvailabilityResult(response, request),
    (response) => requireSlotGenerationResult(response, availability),
  ]) {
    assert.throws(() => validate(html), /unexpected response/);
    assert.throws(() => validate(json({ id: '' })), /unexpected response/);
  }

  assert.throws(() => requireAppointmentResult(json({ id: 9, status: 'CANCELLED' }), 'CONFIRMED', matchesAppointment));
  assert.throws(() => requirePatientProfileResult(json(profile), 999));
  assert.throws(() => requireAvailabilityResult(json({ ...availability, startTime: '99:00' }), request));
  assert.throws(() => requireSlotGenerationResult(json([slot, null]), availability));
  assert.throws(() => requireAppointmentResult({ ...html, data: { id: 9, status: 'CONFIRMED' } },
    'CONFIRMED', matchesAppointment));

  assert.equal(requireAppointmentResult(json({ id: 9, status: 'CONFIRMED' }), 'CONFIRMED', matchesAppointment).id, 9);
  assert.equal(requirePatientProfileResult(json(profile), 7), profile);
  assert.equal(requireAvailabilityResult(json(availability), request), availability);
  assert.deepEqual(requireSlotGenerationResult(json([slot]), availability), [slot]);
  assert.deepEqual(requireSlotGenerationResult(json([]), availability), []);
});

test('cancellation response validator enforces metadata types and bounds', () => {
  const cancelled = {
    id: 9,
    status: 'CANCELLED',
    cancellationReason: '  Doctor unavailable ',
    cancelledAt: '2099-01-01T10:00:00Z',
    cancelledByRole: 'DOCTOR',
    cancellationSlotOutcome: 'RELEASED',
  };
  const match = (data) => data.id === 9;

  assert.deepEqual(requireAppointmentResult(json(cancelled), 'CANCELLED', match), cancelled);
  assert.equal(requireAppointmentResult(json({ id: 9, status: 'CANCELLED' }), 'CANCELLED', match).id, 9);
  assert.throws(() => requireAppointmentResult(html, 'CANCELLED', match), /unexpected response/);
  assert.throws(() => requireAppointmentResult(json({
    ...cancelled,
    cancellationReason: 'x'.repeat(501),
  }), 'CANCELLED', match), /unexpected response/);
  assert.throws(() => requireAppointmentResult(json({
    ...cancelled,
    cancelledAt: 'not-a-timestamp',
  }), 'CANCELLED', match), /unexpected response/);
  assert.throws(() => requireAppointmentResult(json({
    ...cancelled,
    cancelledByRole: 'SUPERUSER',
  }), 'CANCELLED', match), /unexpected response/);
  assert.throws(() => requireAppointmentResult(json({
    ...cancelled,
    cancellationSlotOutcome: 'DELETED',
  }), 'CANCELLED', match), /unexpected response/);

  assert.deepEqual(requireAppointmentsList(json([cancelled])), [cancelled]);
  assert.deepEqual(
    requireAppointmentsList(json([{
      id: 10,
      status: 'CANCELLED',
      cancellationReason: null,
      cancelledAt: null,
      cancelledByRole: null,
      cancellationSlotOutcome: null,
    }])),
    [{
      id: 10,
      status: 'CANCELLED',
      cancellationReason: null,
      cancelledAt: null,
      cancelledByRole: null,
      cancellationSlotOutcome: null,
    }],
  );
  assert.throws(() => requireAppointmentsList(html), /unexpected response/);
  assert.throws(() => requireAppointmentsList(json([{ id: 11, status: 'CANCELLED', cancellationReason: {} }])),
    /unexpected response/);
  assert.throws(() => requireAppointmentsList(json([{ status: 'CONFIRMED' }])), /unexpected response/);
});

test('V2 booking and discovery validators reject HTTP 202, mismatched doctorId, and malformed doctor fields', () => {
  const OFFER_VERSION = '11111111-1111-4111-8111-111111111111';
  const expected = {
    slotId: 2,
    expectedDate: '2099-01-01',
    offerVersion: OFFER_VERSION,
    expectedConsultationMode: 'VIDEO',
    expectedLocationId: null,
    expectedFee: '700.00',
  };
  assert.throws(() => requireV2BookingResult(
    {
      status: 202,
      headers: { 'content-type': 'application/json' },
      data: {
        appointmentId: 11,
        status: 'CONFIRMED',
        slotId: 2,
        date: '2099-01-01',
        offerVersion: OFFER_VERSION,
        consultationMode: 'VIDEO',
        locationId: null,
        consultationFee: 700,
      },
    },
    expected,
  ), /unexpected response/);

  const validDoc = {
    doctorId: 12,
    displayName: 'Dr. Test',
    qualification: 'MBBS',
    experience: 8,
    specialization: { id: 1, name: 'Cardiology' },
    consultationModes: ['VIDEO'],
    videoConsultationFee: 500,
    clinics: [],
  };
  assert.equal(requireV2DiscoveryDoctor(json(validDoc), 12).doctorId, 12);
  assert.throws(() => requireV2DiscoveryDoctor(json(validDoc), 99), /unexpected response/);
  assert.throws(() => requireV2DiscoveryDoctors(json([{ ...validDoc, specialization: 'Cardiology' }])), /unexpected response/);
  assert.throws(() => requireV2DiscoveryDoctors(json([{ ...validDoc, experience: {} }])), /unexpected response/);
  assert.throws(() => requireV2DiscoveryDoctors(json([{ ...validDoc, gender: 123 }])), /unexpected response/);
});
