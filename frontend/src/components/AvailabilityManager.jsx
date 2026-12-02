import { useEffect, useState, useCallback, useRef, useMemo } from 'react';
import api from '../api/axios';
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
} from '../api/responseValidation';
import { formatFeeInr } from '../utils/doctorPractice';
import { RequestSequencer, executeSequencedRequest } from '../utils/requestSequencer';
import { addDaysIso, getSchedulingTodayIso } from '../utils/schedulingDate';
import { useAuth } from '../context/useAuth';
import './AvailabilityManager.css';

/**
 * Format ISO date (YYYY-MM-DD) to friendly string (e.g., Dec 11, 2026)
 */
function formatDate(dateStr) {
  if (!dateStr) return 'N/A';
  try {
    const [year, month, day] = dateStr.split('-');
    if (!year || !month || !day) return dateStr;
    const date = new Date(Number(year), Number(month) - 1, Number(day));
    return date.toLocaleDateString(undefined, {
      year: 'numeric',
      month: 'short',
      day: 'numeric',
    });
  } catch {
    return dateStr;
  }
}

/**
 * Format 24-hr time (HH:mm or HH:mm:ss) to 12-hr AM/PM format
 */
function formatTime(timeStr) {
  if (!timeStr) return '';
  const parts = timeStr.split(':');
  if (parts.length < 2) return timeStr;
  const hours = parseInt(parts[0], 10);
  const minutes = parts[1];
  const ampm = hours >= 12 ? 'PM' : 'AM';
  const displayHours = hours % 12 || 12;
  return `${displayHours}:${minutes} ${ampm}`;
}

/**
 * Returns today's date formatted as YYYY-MM-DD
 */
const getTodayIso = () => getSchedulingTodayIso();

/**
 * Convert time string (HH:mm or HH:mm:ss) to total minutes
 */
function parseTimeToMinutes(timeStr) {
  if (!timeStr) return 0;
  const parts = timeStr.split(':');
  const h = parseInt(parts[0], 10) || 0;
  const m = parseInt(parts[1], 10) || 0;
  return h * 60 + m;
}

function toTimeInputValue(timeStr) {
  if (!timeStr) return '09:00';
  return String(timeStr).slice(0, 5);
}

/**
 * AvailabilityManager component
 *
 * Props:
 *   doctorId: (optional) number/string. In Doctor mode, locks management to this doctor.
 *   doctor: (optional) Doctor object or display name for the locked doctor.
 *   isAdmin: (optional, default false) boolean. If true (or if doctorId is omitted),
 *            enables doctor selection from GET /api/doctors.
 *   onSlotsGenerated: (optional) callback function invoked after slot generation.
 */
export default function AvailabilityManager({
  doctorId,
  doctor,
  isAdmin = false,
  onSlotsGenerated,
}) {
  const { user, formDrafts } = useAuth();
  const [formDraft] = useState(() => formDrafts.get(user.id, 'availability'));
  const isDoctorMode = Boolean(doctorId) && !isAdmin;

  // Doctors list (for Admin mode)
  const [doctorsList, setDoctorsList] = useState([]);
  const [doctorsLoading, setDoctorsLoading] = useState(false);
  const [selectedDoctorId, setSelectedDoctorId] = useState(
    formDraft?.doctorId ?? (doctorId ? String(doctorId) : ''),
  );

  const activeDoctorId = isDoctorMode ? String(doctorId) : selectedDoctorId;
  const activeDoctorIdRef = useRef(activeDoctorId);
  const doctorContextEpochRef = useRef(0);
  useEffect(() => {
    activeDoctorIdRef.current = activeDoctorId;
    doctorContextEpochRef.current += 1;
  }, [activeDoctorId]);

  // Active clinic locations owned by activeDoctorId (only active non-archived locations)
  const [activeClinics, setActiveClinics] = useState([]);
  const [clinicsLoading, setClinicsLoading] = useState(false);
  const [clinicsError, setClinicsError] = useState('');
  const [clinicsReloadTick, setClinicsReloadTick] = useState(0);

  // Availability creation / edit form state
  const [formDate, setFormDate] = useState(formDraft?.date ?? getTodayIso());
  const [formStartTime, setFormStartTime] = useState(formDraft?.startTime ?? '09:00');
  const [formEndTime, setFormEndTime] = useState(formDraft?.endTime ?? '12:00');
  const [consultationMode, setConsultationMode] = useState(
    formDraft?.consultationMode && CONSULTATION_MODES.includes(formDraft.consultationMode)
      ? formDraft.consultationMode
      : 'IN_CLINIC',
  );
  const [selectedLocationId, setSelectedLocationId] = useState(
    formDraft?.locationId ? String(formDraft.locationId) : '',
  );
  const [editingAvailabilityId, setEditingAvailabilityId] = useState(null);
  const [editingAvailabilityOwnerId, setEditingAvailabilityOwnerId] = useState(null);
  const [formSubmitting, setFormSubmitting] = useState(false);
  const [formError, setFormError] = useState('');
  const [formSuccess, setFormSuccess] = useState('');
  const submitLockRef = useRef(false);

  // Track persisted and session availability records for the active doctor
  const [persistedAvailabilities, setPersistedAvailabilities] = useState([]);
  const [availabilityLoadError, setAvailabilityLoadError] = useState('');
  const [recentAvailabilities, setRecentAvailabilities] = useState([]);

  // Slot generation state & guards
  const [isGeneratingId, setIsGeneratingId] = useState(null);
  const [generationError, setGenerationError] = useState('');
  const [generationSuccess, setGenerationSuccess] = useState('');
  const [generatedAvailabilityIds, setGeneratedAvailabilityIds] = useState(
    () => new Set(),
  );
  const generationLockRef = useRef(false);

  // Schedule viewer state (supports both V2 offers and legacy V1 slots)
  const [availableSlots, setAvailableSlots] = useState([]);
  const [v2Offers, setV2Offers] = useState([]);
  const [bookedAppointments, setBookedAppointments] = useState([]);
  const [appointmentsSupported, setAppointmentsSupported] = useState(false);
  const [scheduleLoading, setScheduleLoading] = useState(false);
  const [scheduleError, setScheduleError] = useState('');
  const [scheduleDateFilter, setScheduleDateFilter] = useState('');
  const [refreshIndex, setRefreshIndex] = useState(0);

  const clinicsSequencerRef = useRef(null);
  const availabilitiesSequencerRef = useRef(null);
  const scheduleSequencerRef = useRef(null);

  // Load doctors list in Admin mode
  useEffect(() => {
    if (!isDoctorMode) {
      let ignore = false;
      async function fetchDoctors() {
        setDoctorsLoading(true);
        try {
          const res = await api.get('/doctors');
          const list = requireDoctorsList(res);
          if (!ignore) {
            setDoctorsList(list);
            setSelectedDoctorId((prev) => prev || (list.length > 0 ? String(list[0].id) : ''));
          }
        } catch (err) {
          if (!ignore) {
            console.error('Failed to load doctors list:', err);
          }
        } finally {
          if (!ignore) {
            setDoctorsLoading(false);
          }
        }
      }
      fetchDoctors();
      return () => {
        ignore = true;
      };
    }
  }, [isDoctorMode]);

  // Load persisted availabilities for the selected doctor so returning across tabs preserves windows
  useEffect(() => {
    const seq = new RequestSequencer();
    seq.mount();
    availabilitiesSequencerRef.current = seq;

    if (!activeDoctorId) {
      return () => {
        seq.dispose();
      };
    }

    const targetDoctorId = activeDoctorId;
    const todayIso = getTodayIso();
    const horizonTo = addDaysIso(todayIso, 365);
    const focusDate = isDate(scheduleDateFilter) ? scheduleDateFilter : null;
    executeSequencedRequest(
      seq,
      async (signal) => {
        const requests = [
          api.get('/doctor-availability', {
            params: { doctorId: targetDoctorId, fromDate: todayIso, toDate: horizonTo },
            signal,
          }).then((res) => requireAvailabilityList(res, targetDoctorId)),
        ];
        if (focusDate && (focusDate < todayIso || focusDate > horizonTo)) {
          requests.push(
            api.get('/doctor-availability', {
              params: { doctorId: targetDoctorId, fromDate: focusDate, toDate: addDaysIso(focusDate, 90) },
              signal,
            }).then((res) => requireAvailabilityList(res, targetDoctorId)),
          );
        }
        const lists = await Promise.all(requests);
        const deduped = new Map();
        lists.flat().forEach((item) => {
          deduped.set(item.id, item);
        });
        return Array.from(deduped.values());
      },
      {
        onSuccess: (items) => {
          setPersistedAvailabilities(items);
          setAvailabilityLoadError('');
        },
        onError: (err) => {
          if (err?.response?.status === 404) {
            // Keep session records visible if an older endpoint mock returns 404
            setPersistedAvailabilities([]);
            setAvailabilityLoadError('');
            return;
          }
          setAvailabilityLoadError(
            mutationErrorMessage(err, 'Unable to refresh persisted availability windows right now.'),
          );
        },
      },
    );

    return () => {
      seq.dispose();
    };
  }, [activeDoctorId, refreshIndex, scheduleDateFilter]);

  // Load active non-archived clinics for the selected doctor
  useEffect(() => {
    const seq = new RequestSequencer();
    seq.mount();
    clinicsSequencerRef.current = seq;

    if (!activeDoctorId) {
      return () => {
        seq.dispose();
      };
    }

    const targetDoctorId = activeDoctorId;
    executeSequencedRequest(
      seq,
      async (signal) => {
        const res = await api.get(`/doctors/${targetDoctorId}/locations`, {
          params: { includeInactive: false },
          signal,
        });
        const items = requireDoctorLocationsList(res);
        return items.filter((clinic) => clinic.active !== false);
      },
      {
        onStart: () => {
          setClinicsLoading(true);
          setClinicsError('');
        },
        onSuccess: (loadedClinics) => {
          setActiveClinics(loadedClinics);
          setSelectedLocationId((prev) => {
            if (prev && loadedClinics.some((c) => String(c.id) === String(prev))) {
              return String(prev);
            }
            return loadedClinics.length > 0 ? String(loadedClinics[0].id) : '';
          });
          setClinicsLoading(false);
        },
        onError: (err) => {
          setClinicsError(
            mutationErrorMessage(err, 'Unable to load active clinics for this doctor.'),
          );
          setActiveClinics([]);
          setSelectedLocationId('');
          setClinicsLoading(false);
        },
      },
    );

    return () => {
      seq.dispose();
    };
  }, [activeDoctorId, clinicsReloadTick]);

  const displayedAvailabilities = useMemo(() => {
    if (!activeDoctorId) {
      return [];
    }
    const byId = new Map();
    persistedAvailabilities.forEach((avail) => {
      const ownerId = avail?.doctor?.id;
      if (ownerId == null || String(ownerId) === String(activeDoctorId)) {
        byId.set(avail.id, avail);
      }
    });
    recentAvailabilities.forEach((avail) => {
      const ownerId = avail?.doctor?.id;
      if (ownerId == null || String(ownerId) === String(activeDoctorId)) {
        const existing = byId.get(avail.id);
        byId.set(avail.id, existing ? { ...avail, ...existing } : avail);
      }
    });
    return Array.from(byId.values()).sort((a, b) =>
      String(a.date || '').localeCompare(String(b.date || ''))
      || String(a.startTime || '').localeCompare(String(b.startTime || '')),
    );
  }, [activeDoctorId, persistedAvailabilities, recentAvailabilities]);

  // Candidate dates to query V2 offers when viewing schedule (bounded to valid ISO dates)
  const v2QueryDates = useMemo(() => {
    if (scheduleDateFilter) {
      return isDate(scheduleDateFilter) ? [scheduleDateFilter] : [];
    }
    const set = new Set();
    displayedAvailabilities.forEach((avail) => {
      if (isDate(avail?.date)) {
        set.add(avail.date);
      }
    });
    return Array.from(set).sort();
  }, [displayedAvailabilities, scheduleDateFilter]);

  // Load schedule (booked appointments & legacy V1 slots first, then V2 discoverable offers)
  useEffect(() => {
    const seq = new RequestSequencer();
    seq.mount();
    scheduleSequencerRef.current = seq;

    if (!activeDoctorId) {
      return () => {
        seq.dispose();
      };
    }

    const targetDoctorId = activeDoctorId;
    const targetDates = v2QueryDates;
    let activeReqId = 0;

    executeSequencedRequest(
      seq,
      async (signal) => {
        const currentReqId = activeReqId;
        const legacyReq = api.get('/appointment-slots/available', {
          params: { doctorId: targetDoctorId },
          signal,
        }).then((res) => requireAvailableSlots(res, Number(targetDoctorId)));
        const apptsReq = api.get('/appointments', { signal }).then(
          (res) => requireAppointmentsList(res),
          (err) => {
            const status = err?.response?.status;
            if (status === 403 || status === 404) {
              return null;
            }
            throw err;
          },
        );

        const [loadedLegacy, apptsList] = await Promise.all([legacyReq, apptsReq]);
        if (!seq.isLatest(currentReqId) || signal?.aborted) {
          return null;
        }
        setAvailableSlots(loadedLegacy);
        if (Array.isArray(apptsList)) {
          const docAppts = apptsList.filter(
            (a) =>
              String(a.doctor?.id) === String(targetDoctorId) &&
              ['CONFIRMED', 'COMPLETED'].includes(a.status),
          );
          setBookedAppointments(docAppts);
          setAppointmentsSupported(true);
        } else {
          setBookedAppointments([]);
          setAppointmentsSupported(false);
        }
        setScheduleLoading(false);

        if (targetDates.length === 0) {
          return { loadedV2: [], partialWarning: '' };
        }

        const lists = [];
        let failedCount = 0;
        let firstFailure = null;
        for (let i = 0; i < targetDates.length; i += 10) {
          if (!seq.isLatest(currentReqId) || signal?.aborted) {
            return null;
          }
          const batch = targetDates.slice(i, i + 10);
          const batchResults = await Promise.allSettled(
            batch.map((dateStr) =>
              api.get(`/v2/discovery/doctors/${targetDoctorId}/slots`, {
                params: { date: dateStr },
                signal,
              }).then((res) => requireV2SlotOffers(res, dateStr)),
            ),
          );
          batchResults.forEach((outcome) => {
            if (outcome.status === 'fulfilled') {
              lists.push(outcome.value);
            } else if (
              outcome.reason?.code === 'ERR_CANCELED'
              || outcome.reason?.name === 'AbortError'
              || outcome.reason?.name === 'CanceledError'
            ) {
              throw outcome.reason;
            } else {
              failedCount += 1;
              if (!firstFailure) firstFailure = outcome.reason;
            }
          });
        }
        const partialWarning = failedCount > 0 && firstFailure
          ? mutationErrorMessage(firstFailure, 'Some V2 slot offers could not be loaded; showing available schedule records.')
          : '';
        return { loadedV2: lists.flat(), partialWarning };
      },
      {
        onStart: () => {
          activeReqId = seq.currentId;
          setScheduleLoading(true);
          setScheduleError('');
        },
        onSuccess: (result) => {
          if (!result) return;
          setV2Offers(result.loadedV2);
          setScheduleError(result.partialWarning || '');
          setScheduleLoading(false);
        },
        onError: (err) => {
          setScheduleError(mutationErrorMessage(err, 'Failed to load schedule for doctor.'));
          setAvailableSlots([]);
          setV2Offers([]);
          setBookedAppointments([]);
          setAppointmentsSupported(false);
          setScheduleLoading(false);
        },
      },
    );

    return () => {
      seq.dispose();
    };
  }, [activeDoctorId, refreshIndex, v2QueryDates]);

  const selectedDoctorObj = useMemo(() => {
    if (isDoctorMode) {
      if (doctor && typeof doctor === 'object') {
        return doctor;
      }
      return null;
    }
    return doctorsList.find((d) => String(d.id) === String(activeDoctorId)) || null;
  }, [isDoctorMode, doctor, doctorsList, activeDoctorId]);

  const isDoctorNotVerified =
    isDoctorMode && selectedDoctorObj?.verificationStatus != null && selectedDoctorObj.verificationStatus !== 'VERIFIED';
  const isDoctorRejected =
    isDoctorMode && selectedDoctorObj?.applicationStatus === 'REJECTED';

  // Form validation for availability creation or editing
  const validateForm = () => {
    if (isDoctorMode && doctor?.verificationStatus === 'UNVERIFIED') {
      return 'Your doctor account is currently pending verification. Availability cannot be scheduled until an administrator approves your account.';
    }
    if (isDoctorNotVerified) {
      return 'Your doctor account is pending verification. Availability cannot be scheduled until an administrator approves your account.';
    }
    if (isDoctorRejected) {
      return 'Rejected doctor profiles cannot manage availability or consultation offerings.';
    }
    if (!activeDoctorId) {
      return 'Please select a doctor.';
    }
    if (!CONSULTATION_MODES.includes(consultationMode)) {
      return 'Please choose a valid consultation mode.';
    }
    if (consultationMode === 'IN_CLINIC') {
      if (clinicsLoading) {
        return 'Active clinics are still loading. Please wait.';
      }
      if (clinicsError) {
        return 'Unable to verify active clinics for this doctor. Retry loading clinics first.';
      }
      if (activeClinics.length === 0) {
        return 'No active clinic found. Add or activate a clinic in Practice & Clinics first, or switch to Video Consultation.';
      }
      const ownedActiveClinic = activeClinics.some(
        (c) => String(c.id) === String(selectedLocationId),
      );
      if (!selectedLocationId || !ownedActiveClinic) {
        return 'Please select an active clinic owned by this doctor.';
      }
    } else if (
      consultationMode === 'VIDEO'
      && selectedDoctorObj
      && Object.prototype.hasOwnProperty.call(selectedDoctorObj, 'videoConsultationFee')
      && selectedDoctorObj.videoConsultationFee == null
    ) {
      return 'Set your Video Consultation Fee under Practice & Clinics before creating video availability.';
    }
    if (!formDate) {
      return 'Please choose a date.';
    }
    if (formDate < getTodayIso()) {
      return 'Availability date cannot be in the past.';
    }
    if (!formStartTime || !formEndTime) {
      return 'Please specify both start time and end time.';
    }

    const startMinutes = parseTimeToMinutes(formStartTime);
    const endMinutes = parseTimeToMinutes(formEndTime);

    if (startMinutes >= endMinutes) {
      return 'Start time must be before end time.';
    }

    const durationMinutes = endMinutes - startMinutes;
    if (durationMinutes < 30) {
      return 'Availability duration must be at least 30 minutes.';
    }

    return null;
  };

  // Handle Availability Creation or Revision Update
  const handleCreateAvailability = async (e) => {
    e.preventDefault();
    if (submitLockRef.current) {
      return;
    }
    setFormError('');
    setFormSuccess('');

    const validationErr = validateForm();
    if (validationErr) {
      setFormError(validationErr);
      return;
    }

    if (editingAvailabilityId != null && editingAvailabilityOwnerId != null
        && String(editingAvailabilityOwnerId) !== String(activeDoctorId)) {
      setFormError('Editing was cancelled because the selected doctor changed. Reselect the window for its doctor.');
      setEditingAvailabilityId(null);
      setEditingAvailabilityOwnerId(null);
      return;
    }

    const boundDoctorId = editingAvailabilityId != null
      ? Number(editingAvailabilityOwnerId ?? activeDoctorId)
      : Number(activeDoctorId);

    submitLockRef.current = true;
    setFormSubmitting(true);
    const resolvedLocationId = consultationMode === 'IN_CLINIC' ? Number(selectedLocationId) : null;
    const draft = {
      doctorId: String(boundDoctorId),
      date: formDate,
      startTime: formStartTime,
      endTime: formEndTime,
      consultationMode,
      locationId: resolvedLocationId != null ? String(resolvedLocationId) : '',
    };
    formDrafts.save(user.id, 'availability', draft);
    try {
      const payload = {
        doctorId: boundDoctorId,
        date: formDate,
        startTime: formStartTime.length === 5 ? `${formStartTime}:00` : formStartTime,
        endTime: formEndTime.length === 5 ? `${formEndTime}:00` : formEndTime,
        consultationMode,
        locationId: resolvedLocationId,
      };

      if (editingAvailabilityId != null) {
        const response = await api.put(`/doctor-availability/${editingAvailabilityId}`, payload);
        const updatedAvail = requireAvailabilityResult(response, payload);
        formDrafts.discard(user.id, 'availability', draft);

        setRecentAvailabilities((prev) =>
          prev.map((item) => (item.id === updatedAvail.id ? updatedAvail : item)),
        );
        setPersistedAvailabilities((prev) =>
          prev.map((item) => (item.id === updatedAvail.id ? updatedAvail : item)),
        );
        setGeneratedAvailabilityIds((prev) => {
          const next = new Set(prev);
          next.delete(updatedAvail.id);
          return next;
        });
        setEditingAvailabilityId(null);
        setEditingAvailabilityOwnerId(null);
        setFormSuccess(
          `Availability #${updatedAvail.id} updated for ${formatDate(
            updatedAvail.date,
          )} (${formatTime(updatedAvail.startTime)} - ${formatTime(
            updatedAvail.endTime,
          )}). Regenerate slots below if you changed the time, mode, or clinic.`,
        );
      } else {
        const response = await api.post('/doctor-availability', payload);
        const createdAvail = requireAvailabilityResult(response, payload);
        formDrafts.discard(user.id, 'availability', draft);

        setFormSuccess(
          `Availability created successfully for ${formatDate(
            createdAvail.date,
          )} (${formatTime(createdAvail.startTime)} - ${formatTime(
            createdAvail.endTime,
          )})! You can now generate appointment slots below.`,
        );
        setRecentAvailabilities((prev) => [createdAvail, ...prev.filter((item) => item.id !== createdAvail.id)]);
      }

      setRefreshIndex((idx) => idx + 1);
    } catch (err) {
      setFormError(mutationErrorMessage(err,
        err.response?.data?.error || 'Failed to create availability. Please verify inputs and permissions.',
      ));
    } finally {
      submitLockRef.current = false;
      setFormSubmitting(false);
    }
  };

  // Handle Slot Generation (signature & state hooks preserved for regression compatibility)
  const handleGenerateSlots = async (avail) => {
    if (!avail || !avail.id) return;

    // Defense-in-depth duplicate generation guard
    if (generationLockRef.current) {
      return;
    }
    if (generatedAvailabilityIds.has(avail.id) && !avail.hasRetiredOffers) {
      setGenerationError(
        `Slots for availability #${avail.id} have already been generated in this session.`,
      );
      return;
    }

    const requestDoctorId = String(
      avail.doctor?.id ?? (typeof activeDoctorIdRef !== 'undefined' ? activeDoctorIdRef.current : '') ?? '',
    );
    const startEpoch = typeof doctorContextEpochRef !== 'undefined' ? doctorContextEpochRef.current : null;
    generationLockRef.current = true;
    setIsGeneratingId(avail.id);
    setGenerationError('');
    setGenerationSuccess('');

    try {
      const response = await api.post(`/appointment-slots/${avail.id}/generate`);
      const slots = requireSlotGenerationResult(response, avail);
      if ((startEpoch != null && typeof doctorContextEpochRef !== 'undefined'
          && doctorContextEpochRef.current !== startEpoch)
          || (requestDoctorId && typeof activeDoctorIdRef !== 'undefined'
            && String(activeDoctorIdRef.current ?? '') !== requestDoctorId)) {
        return;
      }

      // Register availability ID as generated and clear any retired flag locally
      setGeneratedAvailabilityIds((prev) => new Set([...prev, avail.id]));
      setRecentAvailabilities((prev) =>
        prev.map((item) => (item.id === avail.id ? { ...item, hasRetiredOffers: false } : item)),
      );
      setPersistedAvailabilities((prev) =>
        prev.map((item) => (item.id === avail.id ? { ...item, hasRetiredOffers: false } : item)),
      );

      setGenerationSuccess(
        `Successfully generated ${slots.length} appointment slots for ${formatDate(
          avail.date,
        )} (${formatTime(avail.startTime)} - ${formatTime(avail.endTime)})!`,
      );

      // Trigger schedule refresh
      setRefreshIndex((idx) => idx + 1);

      // Trigger optional callback
      if (typeof onSlotsGenerated === 'function') {
        onSlotsGenerated(slots);
      }
    } catch (err) {
      if ((startEpoch != null && typeof doctorContextEpochRef !== 'undefined'
          && doctorContextEpochRef.current !== startEpoch)
          || (requestDoctorId && typeof activeDoctorIdRef !== 'undefined'
            && String(activeDoctorIdRef.current ?? '') !== requestDoctorId)) {
        return;
      }
      setGenerationError(mutationErrorMessage(err, 'Failed to generate appointment slots. Please try again.'));
    } finally {
      generationLockRef.current = false;
      setIsGeneratingId(null);
    }
  };

  const handleStartEditAvailability = (avail) => {
    const ownerId = avail?.doctor?.id ?? activeDoctorId;
    if (ownerId != null && String(ownerId) !== String(activeDoctorId)) {
      return;
    }
    setEditingAvailabilityId(avail.id);
    setEditingAvailabilityOwnerId(ownerId);
    setFormDate(avail.date);
    setFormStartTime(toTimeInputValue(avail.startTime));
    setFormEndTime(toTimeInputValue(avail.endTime));
    if (avail.consultationMode === 'VIDEO') {
      setConsultationMode('VIDEO');
      setFormError('');
    } else {
      setConsultationMode('IN_CLINIC');
      if (avail.locationId != null) {
        const isActiveClinic = activeClinics.some(
          (clinic) => String(clinic.id) === String(avail.locationId),
        );
        if (isActiveClinic) {
          setSelectedLocationId(String(avail.locationId));
          setFormError('');
        } else {
          setSelectedLocationId('');
          setFormError(
            activeClinics.length > 0
              ? 'The clinic originally linked to this schedule is inactive. Select an active clinic to update it.'
              : 'The clinic originally linked to this schedule is inactive and no active clinics are available.',
          );
        }
      } else {
        setFormError('');
      }
    }
    setFormSuccess('');
  };

  const handleCancelEditAvailability = () => {
    setEditingAvailabilityId(null);
    setEditingAvailabilityOwnerId(null);
    setFormError('');
  };

  const handleModeChange = (nextMode) => {
    setConsultationMode(nextMode);
    setFormError('');
    setFormSuccess('');
  };

  const clinicLookup = useMemo(() => {
    const map = new Map();
    activeClinics.forEach((clinic) => {
      map.set(clinic.id, clinic);
    });
    return map;
  }, [activeClinics]);

  // Active doctor display information
  const activeDoctorInfo = useMemo(() => {
    if (isDoctorMode) {
      if (doctor && typeof doctor === 'object') {
        return `Dr. ${doctor.firstName || ''} ${doctor.lastName || ''} (ID: ${
          doctor.id || doctorId
        })`;
      }
      return doctor ? String(doctor) : `Doctor ID: ${doctorId}`;
    }
    const found = doctorsList.find((d) => String(d.id) === String(activeDoctorId));
    if (found) {
      return `Dr. ${found.firstName} ${found.lastName} (ID: ${found.id})`;
    }
    return activeDoctorId ? `Doctor ID: ${activeDoctorId}` : 'None Selected';
  }, [isDoctorMode, doctor, doctorId, doctorsList, activeDoctorId]);

  const specializationName = selectedDoctorObj?.specialization?.name || '';
  const qualification = selectedDoctorObj?.qualification || '';

  // Merge versioned V2 offers (with mode/clinic/fee) and legacy V1 slots uniquely by slot ID
  const mergedAvailableSlots = useMemo(() => {
    const byId = new Map();
    availableSlots.forEach((slot) => {
      byId.set(slot.id, {
        id: slot.id,
        date: slot.date,
        startTime: slot.startTime,
        endTime: slot.endTime,
        consultationMode: null,
        locationId: null,
        fee: null,
      });
    });
    v2Offers.forEach((offer) => {
      byId.set(offer.slotId, {
        id: offer.slotId,
        date: offer.date,
        startTime: offer.startTime,
        endTime: offer.endTime,
        consultationMode: offer.consultationMode,
        locationId: offer.locationId,
        fee: offer.fee,
      });
    });
    return Array.from(byId.values()).sort((a, b) =>
      a.date.localeCompare(b.date) || a.startTime.localeCompare(b.startTime),
    );
  }, [availableSlots, v2Offers]);

  // Aggregate slots by date for schedule display
  const scheduleByDate = useMemo(() => {
    const map = new Map();

    mergedAvailableSlots.forEach((slot) => {
      const d = slot.date;
      if (!map.has(d)) {
        map.set(d, { date: d, available: [], booked: [] });
      }
      map.get(d).available.push(slot);
    });

    bookedAppointments.forEach((appt) => {
      if (appt.slot) {
        const d = appt.slot.date;
        if (!map.has(d)) {
          map.set(d, { date: d, available: [], booked: [] });
        }
        map.get(d).booked.push(appt);
      }
    });

    const sorted = Array.from(map.values()).sort((a, b) =>
      a.date.localeCompare(b.date),
    );

    if (scheduleDateFilter) {
      return sorted.filter((group) => group.date === scheduleDateFilter);
    }

    return sorted;
  }, [mergedAvailableSlots, bookedAppointments, scheduleDateFilter]);

  const totalAvailableCount = mergedAvailableSlots.length;
  const totalConfirmedCount = appointmentsSupported
    ? bookedAppointments.filter((appt) => appt.status === 'CONFIRMED').length
    : 0;
  const totalCompletedCount = appointmentsSupported
    ? bookedAppointments.filter((appt) => appt.status === 'COMPLETED').length
    : 0;

  const handleManualRefresh = useCallback(() => {
    setClinicsReloadTick((t) => t + 1);
    setRefreshIndex((idx) => idx + 1);
  }, []);

  const canSubmitInClinic = consultationMode !== 'IN_CLINIC'
    || (!clinicsLoading && !clinicsError && activeClinics.length > 0 && Boolean(selectedLocationId));

  return (
    <div className="availability-manager">
      {/* SECTION 1: Doctor Context & Availability Form */}
      <section className="am-card">
        <div className="am-card-header">
          <div>
            <h2 className="am-card-title">
              {editingAvailabilityId != null
                ? `Edit Availability #${editingAvailabilityId}`
                : 'Doctor Availability Management'}
            </h2>
            <p className="am-card-subtitle">
              Configure working hours, consultation mode, and clinic association to publish 30-minute bookable slots.
            </p>
          </div>
          <div className="am-badge am-badge-success">
            {isDoctorMode ? 'Doctor Portal' : 'Admin Portal'}
          </div>
        </div>

        {/* Doctor Selector */}
        <div className="am-form-field am-doctor-selector-field">
          <label className="am-label" htmlFor="am-doctor-select">
            Selected Doctor:
          </label>
          {isDoctorMode ? (
            <input
              id="am-doctor-select"
              type="text"
              className="am-input am-doctor-select"
              value={activeDoctorInfo}
              disabled
              readOnly
              style={{ width: '100%', maxWidth: '100%', boxSizing: 'border-box' }}
            />
          ) : (
            <select
              id="am-doctor-select"
              className="am-select am-doctor-select"
              value={selectedDoctorId}
              onChange={(e) => {
                doctorContextEpochRef.current += 1;
                activeDoctorIdRef.current = e.target.value;
                setSelectedDoctorId(e.target.value);
                setSelectedLocationId('');
                setActiveClinics([]);
                setClinicsError('');
                setEditingAvailabilityId(null);
                setEditingAvailabilityOwnerId(null);
                setFormDate(getTodayIso());
                setFormStartTime('09:00');
                setFormEndTime('12:00');
                setConsultationMode('IN_CLINIC');
                setScheduleDateFilter('');
                setPersistedAvailabilities([]);
                setRecentAvailabilities([]);
                setGeneratedAvailabilityIds(new Set());
                setAvailableSlots([]);
                setV2Offers([]);
                setBookedAppointments([]);
                setAppointmentsSupported(false);
                setScheduleError('');
                setFormError('');
                setFormSuccess('');
                setGenerationError('');
                setGenerationSuccess('');
                clinicsSequencerRef.current?.cancelActive();
                availabilitiesSequencerRef.current?.cancelActive();
                scheduleSequencerRef.current?.cancelActive();
              }}
              disabled={doctorsLoading || formSubmitting}
              style={{ width: '100%', maxWidth: '100%', boxSizing: 'border-box' }}
            >
              {doctorsLoading ? (
                <option value="">Loading doctors...</option>
              ) : doctorsList.length === 0 ? (
                <option value="">No doctors found</option>
              ) : (
                doctorsList.map((doc) => (
                  <option key={doc.id} value={doc.id}>
                    Dr. {doc.firstName} {doc.lastName} (ID: {doc.id})
                  </option>
                ))
              )}
            </select>
          )}

          {(specializationName || qualification) && (
            <div className="am-doctor-details">
              {specializationName && (
                <span className="am-doctor-spec">
                  <span className="am-doctor-detail-label">Specialization:</span>{' '}
                  <span className="am-doctor-detail-val">{specializationName}</span>
                </span>
              )}
              {specializationName && qualification && (
                <span className="am-doctor-detail-divider">•</span>
              )}
              {qualification && (
                <span className="am-doctor-qual">
                  <span className="am-doctor-detail-label">Qualification:</span>{' '}
                  <span className="am-doctor-detail-val">{qualification}</span>
                </span>
              )}
            </div>
          )}
        </div>

        {isDoctorNotVerified && (
          <div className="am-alert am-alert-error" role="alert" style={{ marginBottom: '16px' }}>
            <strong className="am-alert-label">Verification Required:</strong>{' '}
            <span className="am-alert-message">
              Your profile is pending verification. Availability creation and slot generation are disabled until an administrator reviews and approves your credentials.
            </span>
          </div>
        )}

        {/* Availability Form */}
        <form onSubmit={handleCreateAvailability} className="am-form-layout" noValidate>
          <div className="am-form-grid">
            <div className="am-form-field">
              <label className="am-label" htmlFor="am-consultation-mode">
                Consultation Mode *
              </label>
              <select
                id="am-consultation-mode"
                className="am-select"
                value={consultationMode}
                onChange={(e) => handleModeChange(e.target.value)}
                disabled={formSubmitting || !activeDoctorId}
              >
                <option value="IN_CLINIC">In-Clinic Consultation</option>
                <option value="VIDEO">Video Consultation</option>
              </select>
              <span className="am-field-hint">
                {consultationMode === 'VIDEO'
                  ? 'Remote video schedule (no physical clinic required)'
                  : 'Tied to one active clinic location'}
              </span>
            </div>

            {consultationMode === 'IN_CLINIC' ? (
              <div className="am-form-field">
                <label className="am-label" htmlFor="am-clinic-select">
                  Active Clinic Location *
                </label>
                <select
                  id="am-clinic-select"
                  className="am-select"
                  value={selectedLocationId}
                  onChange={(e) => {
                    setSelectedLocationId(e.target.value);
                    setFormError('');
                  }}
                  disabled={formSubmitting || !activeDoctorId || clinicsLoading || activeClinics.length === 0}
                >
                  {clinicsLoading ? (
                    <option value="">Loading active clinics...</option>
                  ) : clinicsError ? (
                    <option value="">Failed to load clinics</option>
                  ) : activeClinics.length === 0 ? (
                    <option value="">No active clinics available</option>
                  ) : (
                    <>
                      {selectedLocationId === '' && (
                        <option value="">-- Select an active clinic --</option>
                      )}
                      {activeClinics.map((clinic) => (
                        <option key={clinic.id} value={String(clinic.id)}>
                          {clinic.clinicName} — {clinic.city} ({formatFeeInr(clinic.inClinicFee)})
                        </option>
                      ))}
                    </>
                  )}
                </select>
                <span className="am-field-hint">
                  Only active clinics belonging to the selected doctor can host slots
                </span>
              </div>
            ) : (
              <div className="am-form-field">
                <span className="am-label">Video Consultation Terms</span>
                <div className="am-inline-notice">
                  <span>
                    Video consultations use your registered video fee
                    {selectedDoctorObj?.videoConsultationFee != null
                      ? ` (${formatFeeInr(selectedDoctorObj.videoConsultationFee)})`
                      : ''} without requiring a physical clinic.
                  </span>
                </div>
              </div>
            )}

            <div className="am-form-field">
              <label className="am-label" htmlFor="am-avail-date">
                Date *
              </label>
              <input
                id="am-avail-date"
                type="date"
                className="am-input"
                min={getTodayIso()}
                value={formDate}
                onChange={(e) => setFormDate(e.target.value)}
                disabled={formSubmitting || !activeDoctorId}
                required
              />
              <span className="am-field-hint">Must be today or in the future</span>
            </div>

            <div className="am-form-field">
              <label className="am-label" htmlFor="am-start-time">
                Start Time *
              </label>
              <input
                id="am-start-time"
                type="time"
                step="1800"
                className="am-input"
                value={formStartTime}
                onChange={(e) => setFormStartTime(e.target.value)}
                disabled={formSubmitting || !activeDoctorId}
                required
              />
              <span className="am-field-hint">e.g., 09:00 AM</span>
            </div>

            <div className="am-form-field">
              <label className="am-label" htmlFor="am-end-time">
                End Time *
              </label>
              <input
                id="am-end-time"
                type="time"
                step="1800"
                className="am-input"
                value={formEndTime}
                onChange={(e) => setFormEndTime(e.target.value)}
                disabled={formSubmitting || !activeDoctorId}
                required
              />
              <span className="am-field-hint">Minimum 30 minutes after start</span>
            </div>
          </div>

          {consultationMode === 'IN_CLINIC' && clinicsError && (
            <div className="am-inline-notice" role="alert">
              <span>{clinicsError}</span>
              <button
                type="button"
                className="am-btn am-btn-secondary"
                onClick={() => setClinicsReloadTick((t) => t + 1)}
              >
                Retry Clinics
              </button>
            </div>
          )}

          {consultationMode === 'IN_CLINIC' && !clinicsLoading && !clinicsError && activeDoctorId && activeClinics.length === 0 && (
            <div className="am-inline-notice" role="status">
              <span>
                No active clinics found for this doctor. Add or activate a clinic under Practice &amp; Clinics, or choose Video Consultation mode.
              </span>
            </div>
          )}

          {/* Form Feedback */}
          {formError && (
            <div className="am-alert am-alert-error" role="alert">
              <strong className="am-alert-label">Error:</strong>{' '}
              <span className="am-alert-message">{formError}</span>
            </div>
          )}

          {formSuccess && (
            <div className="am-alert am-alert-success" role="alert">
              <strong className="am-alert-label">Success:</strong>{' '}
              <span className="am-alert-message">{formSuccess}</span>
            </div>
          )}

          <div style={{ display: 'flex', gap: '10px', flexWrap: 'wrap' }}>
            <button
              type="submit"
              className="am-btn am-btn-primary"
              disabled={
                formSubmitting
                || !activeDoctorId
                || isDoctorNotVerified
                || isDoctorRejected
                || !canSubmitInClinic
              }
            >
              {formSubmitting
                ? editingAvailabilityId != null
                  ? 'Updating Availability...'
                  : 'Creating Availability...'
                : editingAvailabilityId != null
                  ? 'Save Availability Changes'
                  : 'Create Availability Window'}
            </button>

            {editingAvailabilityId != null && (
              <button
                type="button"
                className="am-btn am-btn-secondary"
                disabled={formSubmitting}
                onClick={handleCancelEditAvailability}
              >
                Cancel Edit
              </button>
            )}
          </div>
        </form>
      </section>

      {/* SECTION 2: Slot Generation & Republishing Actions */}
      {(displayedAvailabilities.length > 0 || availabilityLoadError || generationError || generationSuccess) && (
        <section className="am-card">
          <div className="am-card-header">
            <div>
              <h2 className="am-card-title">Generated / Pending Availabilities</h2>
              <p className="am-card-subtitle">
                Generate 30-minute appointment slots, republish retired offers, or edit availability records.
              </p>
            </div>
          </div>

          {availabilityLoadError && (
            <div className="am-alert am-alert-error" role="alert">
              <strong className="am-alert-label">Refresh Error:</strong>{' '}
              <span className="am-alert-message">{availabilityLoadError}</span>
            </div>
          )}

          {generationError && (
            <div className="am-alert am-alert-error" role="alert">
              <strong className="am-alert-label">Generation Error:</strong>{' '}
              <span className="am-alert-message">{generationError}</span>
            </div>
          )}

          {generationSuccess && (
            <div className="am-alert am-alert-success" role="alert">
              <strong className="am-alert-label">Success:</strong>{' '}
              <span className="am-alert-message">{generationSuccess}</span>
            </div>
          )}

          <div className="am-avail-list">
            {displayedAvailabilities.map((avail) => {
              const needsRepublish = Boolean(avail.hasRetiredOffers);
              const isAlreadyGenerated = generatedAvailabilityIds.has(avail.id) && !needsRepublish;
              const isCurrentlyGenerating = isGeneratingId === avail.id;
              const clinicObj = avail.locationId != null ? clinicLookup.get(avail.locationId) : null;
              const modeLabel = avail.consultationMode === 'VIDEO'
                ? 'Video Consultation'
                : clinicObj
                  ? `In-Clinic • ${clinicObj.clinicName}`
                  : avail.locationId != null
                    ? `In-Clinic • Clinic #${avail.locationId}`
                    : 'In-Clinic';

              return (
                <div key={avail.id} className="am-avail-item">
                  <div className="am-avail-info">
                    <span className="am-avail-title">
                      {formatDate(avail.date)} • {formatTime(avail.startTime)} –{' '}
                      {formatTime(avail.endTime)}
                    </span>
                    <div className="am-avail-meta">
                      <span>Availability ID: #{avail.id}</span>
                      <span>
                        Doctor ID: {avail.doctor?.id || activeDoctorId}
                      </span>
                      <span className="am-mode-pill">{modeLabel}</span>
                    </div>
                  </div>

                  <div className="am-avail-actions" style={{ display: 'flex', gap: '8px', flexWrap: 'wrap' }}>
                    <button
                      type="button"
                      className="am-btn am-btn-secondary"
                      disabled={isCurrentlyGenerating || formSubmitting || (avail.consultationMode !== 'VIDEO' && clinicsLoading)}
                      onClick={() => handleStartEditAvailability(avail)}
                    >
                      Edit
                    </button>
                    {isAlreadyGenerated ? (
                      <span className="am-badge am-badge-success">
                        Slots Generated
                      </span>
                    ) : (
                      (() => {
                        const inactiveClinic = avail.consultationMode !== 'VIDEO'
                          && avail.locationId != null
                          && !clinicsLoading
                          && !clinicObj;
                        return (
                          <button
                            type="button"
                            className="am-btn am-btn-primary"
                            onClick={() => handleGenerateSlots(avail)}
                            title={inactiveClinic
                              ? 'Activate the linked clinic in Practice & Clinics before generating or republishing slots.'
                              : undefined}
                            disabled={
                              isCurrentlyGenerating ||
                              Boolean(isGeneratingId) ||
                              isAlreadyGenerated ||
                              inactiveClinic
                            }
                          >
                            {isCurrentlyGenerating
                              ? 'Generating Slots...'
                              : needsRepublish
                                ? 'Republish Retired Slots'
                                : 'Generate 30-min Slots'}
                          </button>
                        );
                      })()
                    )}
                  </div>
                </div>
              );
            })}
          </div>
        </section>
      )}

      {/* SECTION 3: Slot Schedule & Metrics */}
      <section className="am-card">
        <div className="am-card-header">
          <div>
            <h2 className="am-card-title">Appointment Slot Schedule</h2>
            <p className="am-card-subtitle">
              Overview of available V2/legacy slots and booked appointments for {activeDoctorInfo}.
            </p>
          </div>
          <button
            type="button"
            className="am-btn am-btn-secondary"
            onClick={handleManualRefresh}
            disabled={scheduleLoading || !activeDoctorId}
          >
            {scheduleLoading ? 'Refreshing...' : 'Refresh Schedule'}
          </button>
        </div>

        {/* Metrics Grid */}
        <div className="am-metrics-grid">
          <div className="am-metric-card">
            <span className="am-metric-label">Available Slots</span>
            <span className="am-metric-val">{totalAvailableCount}</span>
          </div>

          {appointmentsSupported ? (
            <>
              <div className="am-metric-card">
                <span className="am-metric-label">Confirmed Bookings</span>
                <span className="am-metric-val">{totalConfirmedCount}</span>
              </div>
              <div className="am-metric-card">
                <span className="am-metric-label">Completed Appointments</span>
                <span className="am-metric-val">{totalCompletedCount}</span>
              </div>
            </>
          ) : (
            <div className="am-metric-card">
              <span className="am-metric-label">Schedule Mode</span>
              <span
                className="am-metric-val"
                style={{ fontSize: '18px', fontWeight: 600, color: 'var(--text)' }}
              >
                Available Only
              </span>
            </div>
          )}

          <div className="am-metric-card">
            <span className="am-metric-label">Scheduled Dates</span>
            <span className="am-metric-val">{scheduleByDate.length}</span>
          </div>
        </div>

        {/* Filter Toolbar */}
        <div className="am-schedule-toolbar">
          <div className="am-schedule-filter">
            <label className="am-label" htmlFor="am-date-filter">
              Filter by Date:
            </label>
            <input
              id="am-date-filter"
              type="date"
              className="am-input"
              style={{ width: 'auto' }}
              value={scheduleDateFilter}
              onChange={(e) => setScheduleDateFilter(e.target.value)}
            />
            {scheduleDateFilter && (
              <button
                type="button"
                className="am-btn am-btn-secondary"
                onClick={() => setScheduleDateFilter('')}
                style={{ padding: '6px 12px', fontSize: '12px' }}
              >
                Clear
              </button>
            )}
          </div>
        </div>

        {/* Schedule Grid Content */}
        {scheduleLoading ? (
          <div className="am-empty">Loading appointment slots...</div>
        ) : (
          <>
            {scheduleError && (
              <div className="am-alert am-alert-error" role="alert">
                <strong className="am-alert-label">Error:</strong>{' '}
                <span className="am-alert-message">{scheduleError}</span>
              </div>
            )}
            {scheduleByDate.length === 0 ? (
              !scheduleError && (
                <div className="am-empty">
                  No appointment slots scheduled for this doctor
                  {scheduleDateFilter ? ` on ${formatDate(scheduleDateFilter)}` : ''}.
                  Create an availability window above to generate slots.
                </div>
              )
            ) : (
          <div>
            {scheduleByDate.map((group) => (
              <div key={group.date} className="am-slots-date-group">
                <div className="am-date-heading">
                  <span>{formatDate(group.date)}</span>
                  <span
                    style={{
                      fontSize: '12px',
                      color: 'var(--text)',
                      fontWeight: 400,
                    }}
                  >
                    ({group.available.length} available
                    {appointmentsSupported
                      ? `, ${group.booked.length} occupied`
                      : ''}
                    )
                  </span>
                </div>

                <div className="am-slots-grid">
                  {group.available.map((slot) => {
                    const clinicObj = slot.locationId != null ? clinicLookup.get(slot.locationId) : null;
                    const modeTag = slot.consultationMode === 'VIDEO'
                      ? `Video${slot.fee != null ? ` • ${formatFeeInr(slot.fee)}` : ''}`
                      : slot.consultationMode === 'IN_CLINIC'
                        ? `${clinicObj ? clinicObj.clinicName : `Clinic #${slot.locationId}`}${slot.fee != null ? ` • ${formatFeeInr(slot.fee)}` : ''}`
                        : null;

                    return (
                      <div
                        key={`avail-${slot.id}`}
                        className="am-slot-pill am-slot-available"
                        title={`Slot ID #${slot.id}`}
                      >
                        <div className="am-slot-meta">
                          <span>
                            {formatTime(slot.startTime)} – {formatTime(slot.endTime)}
                          </span>
                          {modeTag && <span className="am-slot-sub">{modeTag}</span>}
                        </div>
                        <span className="am-pill-badge">Available</span>
                      </div>
                    );
                  })}

                  {group.booked.map((appt) => {
                    const isCompleted = appt.status === 'COMPLETED';
                    const snap = appt.offerSnapshot;
                    const bookedModeTag = snap?.consultationMode === 'VIDEO'
                      ? `Video${snap.consultationFee != null ? ` • ${formatFeeInr(snap.consultationFee)}` : ''}`
                      : snap?.consultationMode === 'IN_CLINIC'
                        ? `${snap.clinicName || 'In-Clinic'}${snap.consultationFee != null ? ` • ${formatFeeInr(snap.consultationFee)}` : ''}`
                        : null;

                    return (
                      <div
                        key={`booked-${appt.id}`}
                        className={`am-slot-pill ${
                          isCompleted ? 'am-slot-completed' : 'am-slot-booked'
                        }`}
                        title={`Appointment #${appt.id} • Patient: ${
                          appt.patient
                            ? `${appt.patient.firstName} ${appt.patient.lastName}`
                            : 'Patient'
                        } • Status: ${appt.status}${
                          bookedModeTag ? ` • ${bookedModeTag}` : ''
                        }${appt.reason ? ` • Reason: ${appt.reason}` : ''}`}
                      >
                        <div className="am-slot-meta">
                          <span>
                            {formatTime(appt.slot?.startTime)} –{' '}
                            {formatTime(appt.slot?.endTime)}
                          </span>
                          {bookedModeTag && <span className="am-slot-sub">{bookedModeTag}</span>}
                        </div>
                        <span className="am-pill-badge">
                          {isCompleted ? 'Completed' : 'Confirmed'}
                        </span>
                      </div>
                    );
                  })}
                </div>
              </div>
            ))}
          </div>
            )}
          </>
        )}
      </section>
    </div>
  );
}
