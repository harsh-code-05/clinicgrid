import { useEffect, useState, useCallback, useRef } from 'react';
import { useNavigate, useSearchParams, useLocation } from 'react-router-dom';
import api from '../api/axios';
import { isDate, isUuid, mutationErrorMessage, requireAppointmentResult, requireAppointmentsList, requirePatientProfileResult, requireV2BookingResult, requireV2DiscoveryDoctor, requireV2DiscoveryDoctors } from '../api/responseValidation';
import { RequestSequencer, executeSequencedRequest } from '../utils/requestSequencer';
import { getSchedulingTodayIso } from '../utils/schedulingDate';
import { MAX_CANCELLATION_REASON_LENGTH, buildCancelRequestPayload, validateCancellationReason, formatCancellationNotice, formatCancelledByRole, formatSlotOutcomeLabel, formatCancelledAt, shouldRefreshAfterCancelError } from '../utils/appointmentCancellation';
import { useAuth } from '../context/useAuth';
import usePatientSlots from '../hooks/usePatientSlots';
import PatientAIAssistant from '../components/PatientAIAssistant';
import PatientBillsPanel from '../components/PatientBillsPanel';
import { VideoRoomModal } from '../components/VideoRoomModal';
import './PatientDashboard.css';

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

function getTodayIso() {
  return getSchedulingTodayIso();
}

function formatConsultationFee(amount) {
  if (amount == null || amount === '') return 'N/A';
  const num = Number(amount);
  return Number.isFinite(num) ? `₹${num.toFixed(2)}` : 'N/A';
}

export default function PatientDashboard() {
  const { user, logout, formDrafts } = useAuth();
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const location = useLocation();

  const urlDoctorId = searchParams?.get('doctorId') || location?.state?.selectedDoctorId;
  const urlSpecialtyId = searchParams?.get('specialtyId') || location?.state?.selectedSpecialtyId;
  const urlMode = searchParams?.get('mode') || location?.state?.selectedMode;
  const urlLocationId = searchParams?.get('locationId') || location?.state?.selectedLocationId;
  const urlDate = searchParams?.get('date') || location?.state?.selectedDate;
  const urlSlotId = searchParams?.get('slotId') || location?.state?.selectedSlotId;
  const urlOfferVersion = searchParams?.get('offerVersion') || location?.state?.selectedOfferVersion;

  const [bookingDraft] = useState(() => {
    const existing = formDrafts.get(user.id, 'booking');
    if (urlDoctorId) {
      return {
        ...existing,
        selectedDoctorId: String(urlDoctorId),
        selectedSpecialtyId: urlSpecialtyId ? String(urlSpecialtyId) : (existing?.selectedSpecialtyId ?? 'all'),
        selectedMode: urlMode ? String(urlMode) : (existing?.selectedMode ?? ''),
        selectedLocationId: urlLocationId ? String(urlLocationId) : (existing?.selectedLocationId ?? ''),
        selectedDate: urlDate && isDate(urlDate) ? urlDate : (existing?.selectedDate ?? getTodayIso()),
        selectedSlotId: urlSlotId ? Number(urlSlotId) : null,
        selectedOfferVersion: urlSlotId && isUuid(urlOfferVersion) ? String(urlOfferVersion) : null,
      };
    }
    return existing;
  });
  const [profileDraft] = useState(() => formDrafts.get(user.id, 'patientProfile'));
  const bookingInProgress = useRef(false);

  // Active view tab
  const [activeTab, setActiveTab] = useState(
    urlDoctorId ? 'book' : bookingDraft ? 'book' : profileDraft ? 'profile' : 'appointments'
  );

  // Patient profile state
  const [patientProfile, setPatientProfile] = useState(null);
  const [profileNotFound, setProfileNotFound] = useState(false);
  const [profileLoading, setProfileLoading] = useState(true);

  // Profile completion form state
  const [profileForm, setProfileForm] = useState(profileDraft ?? {
    firstName: '',
    lastName: '',
    dateOfBirth: '',
    gender: '',
    phone: '',
  });
  const [profileFormErrors, setProfileFormErrors] = useState({});
  const [isSubmittingProfile, setIsSubmittingProfile] = useState(false);
  const [profileSubmitError, setProfileSubmitError] = useState('');

  // Appointments state
  const [appointments, setAppointments] = useState([]);
  const [appointmentsLoading, setAppointmentsLoading] = useState(true);
  const [appointmentsError, setAppointmentsError] = useState('');
  const [statusFilter, setStatusFilter] = useState('ALL');

  // Global notice / alerts
  const [globalNotice, setGlobalNotice] = useState('');
  const [refreshWarning, setRefreshWarning] = useState('');

  // Cancellation modal state
  const [cancellingAppt, setCancellingAppt] = useState(null);
  const [cancelReason, setCancelReason] = useState('');
  const [isCancelling, setIsCancelling] = useState(false);
  const [cancelError, setCancelError] = useState('');
  const [cancelRefreshWarning, setCancelRefreshWarning] = useState('');
  const [activeVideoApptId, setActiveVideoApptId] = useState(null);
  const [videoConsultationEnabled, setVideoConsultationEnabled] = useState(false);
  const [videoConsultationMessage, setVideoConsultationMessage] = useState('Video consultation is temporarily disabled pending security review.');

  const cancelInProgressRef = useRef(false);
  const mountedRef = useRef(true);
  const activeUserIdRef = useRef(user?.id);
  const sequencerRef = useRef(null);
  const getSequencer = useCallback(() => {
    if (sequencerRef.current == null) {
      sequencerRef.current = new RequestSequencer();
    }
    return sequencerRef.current;
  }, []);

  useEffect(() => {
    activeUserIdRef.current = user?.id;
  }, [user?.id]);

  useEffect(() => {
    mountedRef.current = true;
    const sequencer = getSequencer();
    sequencer.mount();
    return () => {
      mountedRef.current = false;
      sequencer.dispose();
    };
  }, [getSequencer]);

  useEffect(() => {
    let active = true;
    api.get('/appointments/video-status')
      .then((res) => {
        if (!active) return;
        setVideoConsultationEnabled(res.data?.enabled === true);
        if (res.data?.message) {
          setVideoConsultationMessage(res.data.message);
        }
      })
      .catch(() => {
        if (!active) return;
        setVideoConsultationEnabled(false);
      });
    return () => {
      active = false;
    };
  }, []);

  // Booking wizard state
  const [specializations, setSpecializations] = useState([]);
  const [doctors, setDoctors] = useState([]);
  const [doctorsLoading, setDoctorsLoading] = useState(true);
  const [doctorsError, setDoctorsError] = useState('');
  const [doctorSearchQuery, setDoctorSearchQuery] = useState('');
  const [doctorsPage, setDoctorsPage] = useState(0);
  const [hasMoreDoctors, setHasMoreDoctors] = useState(false);
  const [loadingMoreDoctors, setLoadingMoreDoctors] = useState(false);
  const [selectedSpecialtyId, setSelectedSpecialtyId] = useState(
    bookingDraft?.selectedSpecialtyId ?? (urlSpecialtyId ? String(urlSpecialtyId) : 'all')
  );
  const committedSearchRef = useRef({
    specId: bookingDraft?.selectedSpecialtyId ?? (urlSpecialtyId ? String(urlSpecialtyId) : 'all'),
    query: '',
  });
  const selectedSpecialtyIdRef = useRef(selectedSpecialtyId);
  const specialtySeqRef = useRef(0);
  useEffect(() => {
    selectedSpecialtyIdRef.current = selectedSpecialtyId;
  }, [selectedSpecialtyId]);
  const [selectedMode, setSelectedMode] = useState(bookingDraft?.selectedMode ?? '');
  const [selectedLocationId, setSelectedLocationId] = useState(bookingDraft?.selectedLocationId ?? '');
  const selectedModeRef = useRef(selectedMode);
  const selectedLocationIdRef = useRef(selectedLocationId);
  const { selection, selectDoctor, selectDate, refreshSlots, selectSlot, getCurrentSlot } =
    usePatientSlots(bookingDraft, getTodayIso());
  const {
    doctorId: selectedDoctorId, date: selectedDate, selectedSlotId, slots: availableSlots, status: slotsStatus, offerReplaced,
  } = selection;
  const selectedDoctorIdRef = useRef(selectedDoctorId);
  useEffect(() => {
    selectedDoctorIdRef.current = selectedDoctorId;
  }, [selectedDoctorId]);
  const [bookingReason, setBookingReason] = useState(bookingDraft?.bookingReason ?? '');
  const [isBooking, setIsBooking] = useState(false);
  const [bookingError, setBookingError] = useState('');
  const [bookingSuccess, setBookingSuccess] = useState('');

  useEffect(() => {
    if (!offerReplaced || selectedSlotId != null) {
      return;
    }
    const requestUserId = activeUserIdRef.current ?? user?.id;
    const existing = requestUserId != null ? formDrafts.get(requestUserId, 'booking') : null;
    if (existing && (existing.selectedSlotId != null || existing.selectedOfferVersion != null)) {
      formDrafts.save(requestUserId, 'booking', {
        ...existing,
        selectedSlotId: null,
        selectedOfferVersion: null,
      });
    }
    if (typeof navigate === 'function' && typeof searchParams !== 'undefined'
        && (searchParams?.get?.('slotId') || searchParams?.get?.('offerVersion'))) {
      const cleaned = new URLSearchParams(searchParams.toString());
      cleaned.delete('slotId');
      cleaned.delete('offerVersion');
      const nextSearch = cleaned.toString();
      navigate(nextSearch ? `/patient?${nextSearch}` : '/patient', { replace: true });
    }
  }, [formDrafts, navigate, offerReplaced, searchParams, selectedSlotId, user?.id]);

  const updateSelectedMode = useCallback((nextMode) => {
    selectedModeRef.current = nextMode;
    setSelectedMode(nextMode);
  }, []);

  const updateSelectedLocationId = useCallback((nextLocId) => {
    selectedLocationIdRef.current = nextLocId;
    setSelectedLocationId(nextLocId);
  }, []);

  const syncSelectionForDoctor = useCallback((doc, preferredMode = '', preferredLocationId = '') => {
    if (!doc) {
      updateSelectedMode('');
      updateSelectedLocationId('');
      return;
    }
    const modes = Array.isArray(doc.consultationModes) ? doc.consultationModes : [];
    const nextMode = modes.includes(preferredMode) ? preferredMode : (modes[0] || '');
    updateSelectedMode(nextMode);
    if (nextMode === 'IN_CLINIC') {
      const clinics = Array.isArray(doc.clinics) ? doc.clinics : [];
      const matchesLoc = clinics.some((c) => String(c.id) === String(preferredLocationId));
      const nextLoc = matchesLoc ? String(preferredLocationId) : (clinics[0] ? String(clinics[0].id) : '');
      updateSelectedLocationId(nextLoc);
    } else {
      updateSelectedLocationId('');
    }
  }, [updateSelectedLocationId, updateSelectedMode]);

  // 1. Fetch Patient Profile
  const fetchProfile = useCallback(async () => {
    setProfileLoading(true);
    try {
      const res = await api.get('/patients/me');
      setPatientProfile(res.data);
      setProfileNotFound(false);
    } catch (err) {
      if (err.response?.status === 404) {
        setProfileNotFound(true);
        setPatientProfile(null);
      } else {
        console.error('Failed to load patient profile:', err);
      }
    } finally {
      setProfileLoading(false);
    }
  }, []);

  // 2. Fetch Appointments
  const fetchAppointments = useCallback(async () => {
    const requestUserId = activeUserIdRef.current;
    return executeSequencedRequest(
      getSequencer(),
      async (signal) => {
        const res = await api.get('/appointments', { signal });
        return requireAppointmentsList(res);
      },
      {
        onStart: () => {
          if (!mountedRef.current || activeUserIdRef.current !== requestUserId) return;
          setAppointmentsLoading(true);
          setAppointmentsError('');
        },
        onSuccess: (data) => {
          if (!mountedRef.current || activeUserIdRef.current !== requestUserId) return;
          setAppointments(data);
          setAppointmentsLoading(false);
          setRefreshWarning('');
          setCancelRefreshWarning('');
        },
        onError: (err) => {
          if (!mountedRef.current || activeUserIdRef.current !== requestUserId) return;
          setAppointmentsError(
            mutationErrorMessage(err, 'Unable to load appointments.'),
          );
          setAppointmentsLoading(false);
        },
      },
    );
  }, [getSequencer]);

  // 3. Fetch V2 Discovery Doctors & Specializations (no silent V1 fallback)
  const searchOrPageDoctors = useCallback(async ({ specId = selectedSpecialtyIdRef.current, query = '', page = 0, append = false } = {}) => {
    const reqId = ++specialtySeqRef.current;
    const requestUserId = activeUserIdRef.current;
    if (append) {
      setLoadingMoreDoctors(true);
    } else {
      setLoadingMoreDoctors(false);
      setDoctorsLoading(true);
    }
    setDoctorsError('');
    try {
      const params = {};
      if (specId && specId !== 'all' && /^[1-9]\d*$/.test(String(specId))) {
        params.specializationId = Number(specId);
      }
      const trimmedQ = String(query || '').trim();
      if (trimmedQ) {
        params.q = trimmedQ;
      }
      if (page > 0 || trimmedQ) {
        params.page = page;
      }
      const res = await api.get('/v2/discovery/doctors', { params });
      const fetched = requireV2DiscoveryDoctors(res);
      if (
        !mountedRef.current
        || activeUserIdRef.current !== requestUserId
        || specialtySeqRef.current !== reqId
      ) {
        return;
      }
      setDoctors((prev) => {
        const byId = new Map(append ? prev.map((d) => [String(d.doctorId), d]) : []);
        fetched.forEach((d) => byId.set(String(d.doctorId), d));
        return Array.from(byId.values());
      });
      if (!append && selectedDoctorIdRef.current && !fetched.some((d) => String(d.doctorId) === String(selectedDoctorIdRef.current))) {
        selectDoctor('');
        syncSelectionForDoctor(null);
      }
      committedSearchRef.current = { specId, query: trimmedQ };
      setDoctorsPage(page);
      setHasMoreDoctors(fetched.length >= 50);
    } catch (err) {
      if (
        !mountedRef.current
        || activeUserIdRef.current !== requestUserId
        || specialtySeqRef.current !== reqId
      ) {
        return;
      }
      setDoctorsError(mutationErrorMessage(err, 'Unable to load available doctors right now. Please try again.'));
    } finally {
      if (
        mountedRef.current
        && activeUserIdRef.current === requestUserId
        && specialtySeqRef.current === reqId
      ) {
        setDoctorsLoading(false);
        setLoadingMoreDoctors(false);
      }
    }
  }, [selectDoctor, syncSelectionForDoctor]);

  const loadDoctorsForSpecialty = useCallback(async (specId) => {
    setLoadingMoreDoctors(false);
    if (specId === 'all') {
      if (committedSearchRef.current.specId !== 'all' || committedSearchRef.current.query) {
        await searchOrPageDoctors({ specId: 'all', query: '', page: 0, append: false });
      }
      return;
    }
    if (!specId || !/^[1-9]\d*$/.test(String(specId))) {
      return;
    }
    const reqId = ++specialtySeqRef.current;
    const requestUserId = activeUserIdRef.current;
    setDoctorsLoading(true);
    setDoctorsError('');
    try {
      const res = await api.get('/v2/discovery/doctors', {
        params: { specializationId: Number(specId) },
      });
      const fetched = requireV2DiscoveryDoctors(res);
      if (
        !mountedRef.current
        || activeUserIdRef.current !== requestUserId
        || specialtySeqRef.current !== reqId
      ) {
        return;
      }
      setDoctors((prev) => {
        const byId = new Map(prev.map((d) => [String(d.doctorId), d]));
        fetched.forEach((d) => byId.set(String(d.doctorId), d));
        return Array.from(byId.values());
      });
      committedSearchRef.current = { specId, query: '' };
      setDoctorsPage(0);
      setHasMoreDoctors(fetched.length >= 50);
    } catch (err) {
      if (
        !mountedRef.current
        || activeUserIdRef.current !== requestUserId
        || specialtySeqRef.current !== reqId
      ) {
        return;
      }
      setDoctorsError(mutationErrorMessage(err, 'Unable to load available doctors right now. Please try again.'));
    } finally {
      if (
        mountedRef.current
        && activeUserIdRef.current === requestUserId
        && specialtySeqRef.current === reqId
      ) {
        setDoctorsLoading(false);
      }
    }
  }, [searchOrPageDoctors]);

  const fetchDoctorsAndSpecialties = useCallback(async () => {
    const requestUserId = activeUserIdRef.current;
    const activeSpecId = selectedSpecialtyIdRef.current;
    const initialSpecParam =
      activeSpecId && activeSpecId !== 'all' && /^[1-9]\d*$/.test(String(activeSpecId))
        ? Number(activeSpecId)
        : null;
    setDoctorsLoading(true);
    setDoctorsError('');
    try {
      const requests = [
        api.get('/specializations'),
        api.get('/v2/discovery/doctors'),
      ];
      if (initialSpecParam != null) {
        requests.push(
          api.get('/v2/discovery/doctors', { params: { specializationId: initialSpecParam } }),
        );
      }
      const [specRes, docRes, specDocRes] = await Promise.all(requests);
      const loadedSpecs = Array.isArray(specRes.data) ? specRes.data : [];
      const baseDoctors = requireV2DiscoveryDoctors(docRes);
      const specialtyDoctors = specDocRes ? requireV2DiscoveryDoctors(specDocRes) : [];
      const doctorById = new Map(baseDoctors.map((d) => [String(d.doctorId), d]));
      specialtyDoctors.forEach((d) => doctorById.set(String(d.doctorId), d));
      const loadedDoctors = Array.from(doctorById.values());
      if (!mountedRef.current || activeUserIdRef.current !== requestUserId) return;

      setSpecializations(loadedSpecs);

      const targetDocId = urlDoctorId ? String(urlDoctorId) : (bookingDraft?.selectedDoctorId ? String(bookingDraft.selectedDoctorId) : '');
      let mergedDoctors = loadedDoctors;
      let matched = targetDocId
        ? loadedDoctors.find((d) => String(d.doctorId) === targetDocId) || null
        : null;

      if (targetDocId && !matched && /^[1-9]\d*$/.test(targetDocId)) {
        try {
          const docDetailRes = await api.get(`/v2/discovery/doctors/${targetDocId}`);
          const detailDoctor = requireV2DiscoveryDoctor(docDetailRes, targetDocId);
          if (!mountedRef.current || activeUserIdRef.current !== requestUserId) return;
          matched = detailDoctor;
          mergedDoctors = [detailDoctor, ...loadedDoctors.filter((d) => String(d.doctorId) !== targetDocId)];
        } catch (detailErr) {
          if (!mountedRef.current || activeUserIdRef.current !== requestUserId) return;
          if (detailErr?.response?.status !== 404) {
            throw detailErr;
          }
        }
      }

      setDoctors(mergedDoctors);
      committedSearchRef.current = { specId: activeSpecId || 'all', query: '' };
      setDoctorsPage(0);
      setHasMoreDoctors(baseDoctors.length >= 50 || specialtyDoctors.length >= 50);

      if (targetDocId) {
        if (matched) {
          syncSelectionForDoctor(matched, urlMode || selectedModeRef.current, urlLocationId || selectedLocationIdRef.current);
          if (urlDoctorId) {
            setActiveTab('book');
            if (urlSpecialtyId) {
              setSelectedSpecialtyId(String(urlSpecialtyId));
            }
          }
        } else {
          setBookingError(
            urlDoctorId
              ? 'Selected doctor is not verified or unavailable for patient appointments. Please choose an eligible doctor.'
              : 'Your previously selected doctor is no longer available for patient appointments. Please choose an eligible doctor.',
          );
          selectDoctor('');
          syncSelectionForDoctor(null);
        }
      }
    } catch (err) {
      if (!mountedRef.current || activeUserIdRef.current !== requestUserId) return;
      setDoctors([]);
      setDoctorsError(mutationErrorMessage(err, 'Unable to load available doctors right now. Please try again.'));
    } finally {
      if (mountedRef.current && activeUserIdRef.current === requestUserId) {
        setDoctorsLoading(false);
      }
    }
  }, [bookingDraft, selectDoctor, syncSelectionForDoctor, urlDoctorId, urlLocationId, urlMode, urlSpecialtyId]);

  // Initial Data Load
  useEffect(() => {
    let ignore = false;

    async function initialize() {
      if (!ignore) {
        await Promise.all([
          fetchProfile(),
          fetchAppointments(),
          fetchDoctorsAndSpecialties(),
        ]);
      }
    }

    initialize();

    return () => {
      ignore = true;
    };
  }, [fetchProfile, fetchAppointments, fetchDoctorsAndSpecialties]);

  // Handle Logout
  const handleLogout = async () => {
    try {
      await logout(() => navigate('/login', { replace: true }));
    } catch (err) {
      console.error('Logout error:', err);
    }
  };

  // Handle Cancel Appointment
  const openCancelModal = (appt) => {
    setCancelError('');
    setCancelRefreshWarning('');
    setCancelReason('');
    setCancellingAppt(appt);
  };

  const closeCancelModal = () => {
    if (isCancelling) return;
    setCancellingAppt(null);
    setCancelError('');
    setCancelRefreshWarning('');
    setCancelReason('');
  };

  const handleConfirmCancel = async () => {
    if (!cancellingAppt || cancelInProgressRef.current) return;
    const targetAppt = cancellingAppt;
    const reasonError = validateCancellationReason(cancelReason);
    if (reasonError) {
      setCancelError(reasonError);
      return;
    }
    cancelInProgressRef.current = true;
    const requestUserId = activeUserIdRef.current;
    setIsCancelling(true);
    setCancelError('');
    setCancelRefreshWarning('');
    setRefreshWarning('');
    try {
      const response = await api.patch(
        `/appointments/${targetAppt.id}/cancel`,
        buildCancelRequestPayload(cancelReason),
      );
      const cancelled = requireAppointmentResult(
        response,
        'CANCELLED',
        (data) => data.id === targetAppt.id,
      );
      if (!mountedRef.current || activeUserIdRef.current !== requestUserId) {
        return;
      }
      const notice = formatCancellationNotice(cancelled);
      setCancellingAppt(null);
      setCancelReason('');
      setCancelRefreshWarning('');
      const refreshed = await fetchAppointments();
      if (!mountedRef.current || activeUserIdRef.current !== requestUserId) {
        return;
      }
      refreshSlots();
      setGlobalNotice(notice);
      setRefreshWarning(
        refreshed
          ? ''
          : 'Appointments could not be refreshed automatically; displayed data may be stale.',
      );
    } catch (err) {
      if (!mountedRef.current || activeUserIdRef.current !== requestUserId) {
        return;
      }
      setCancelError(
        mutationErrorMessage(err, 'Failed to cancel appointment. Please try again.'),
      );
      if (shouldRefreshAfterCancelError(err)) {
        const refreshed = await fetchAppointments();
        if (!mountedRef.current || activeUserIdRef.current !== requestUserId) {
          return;
        }
        refreshSlots();
        if (!refreshed) {
          const warning = 'Unable to refresh the appointment list automatically; displayed data may be stale.';
          setCancelRefreshWarning(warning);
          setRefreshWarning(warning);
        } else {
          setCancelRefreshWarning('');
          setRefreshWarning('');
        }
      }
    } finally {
      cancelInProgressRef.current = false;
      if (mountedRef.current) {
        setIsCancelling(false);
      }
    }
  };

  // Profile Completion Validation
  const validateProfileForm = () => {
    const errors = {};
    if (!profileForm.firstName.trim()) {
      errors.firstName = 'First name is required.';
    } else if (profileForm.firstName.trim().length > 50) {
      errors.firstName = 'First name cannot exceed 50 characters.';
    }

    if (!profileForm.lastName.trim()) {
      errors.lastName = 'Last name is required.';
    } else if (profileForm.lastName.trim().length > 50) {
      errors.lastName = 'Last name cannot exceed 50 characters.';
    }

    if (!profileForm.dateOfBirth) {
      errors.dateOfBirth = 'Date of birth is required.';
    } else {
      const today = getTodayIso();
      if (profileForm.dateOfBirth >= today) {
        errors.dateOfBirth = 'Date of birth must be in the past.';
      }
    }

    if (!profileForm.gender) {
      errors.gender = 'Gender is required.';
    }

    if (!profileForm.phone.trim()) {
      errors.phone = 'Phone number is required.';
    } else if (!/^[0-9+()\-\s]{7,20}$/.test(profileForm.phone.trim())) {
      errors.phone = 'Phone number must be between 7 and 20 valid characters (digits, +, -, spaces).';
    }

    return errors;
  };

  // Handle Profile Completion Submit
  const handleProfileSubmit = async (e) => {
    e.preventDefault();
    setProfileSubmitError('');
    const errors = validateProfileForm();
    if (Object.keys(errors).length > 0) {
      setProfileFormErrors(errors);
      return;
    }
    setProfileFormErrors({});
    setIsSubmittingProfile(true);
    formDrafts.save(user.id, 'patientProfile', profileForm);

    try {
      const response = await api.post('/patients/me', {
        firstName: profileForm.firstName.trim(),
        lastName: profileForm.lastName.trim(),
        dateOfBirth: profileForm.dateOfBirth,
        gender: profileForm.gender,
        phone: profileForm.phone.trim(),
      });
      requirePatientProfileResult(response, user.id);
      formDrafts.discard(user.id, 'patientProfile', profileForm);

      setGlobalNotice('Patient profile completed successfully! You can now book appointments.');
      await fetchProfile();
      await fetchAppointments();
    } catch (err) {
      if (err.response?.status === 409) {
        setGlobalNotice('Patient profile already exists. Profile loaded.');
        await fetchProfile();
        await fetchAppointments();
      } else if (err.response?.data?.errors) {
        setProfileFormErrors(err.response.data.errors);
      } else {
        setProfileSubmitError(
          mutationErrorMessage(err, 'Failed to complete profile. Please try again.'),
        );
      }
    } finally {
      setIsSubmittingProfile(false);
    }
  };

  // Handle V2 Versioned Appointment Booking
  const handleBookSubmit = async (e) => {
    e.preventDefault();
    if (bookingInProgress.current) return;
    setBookingError('');
    setBookingSuccess('');

    if (profileNotFound || !patientProfile?.id) {
      setBookingError(
        'Your patient profile is not yet completed. Please complete your profile to book an appointment.',
      );
      return;
    }

    if (!selectedDoctorId) {
      setBookingError('Please select a doctor.');
      return;
    }

    const activeMode = selectedModeRef.current;
    const activeLocationId = selectedLocationIdRef.current;
    const visibleDoctors = selectedSpecialtyId === 'all'
      ? doctors
      : doctors.filter((d) => String(d.specialization?.id) === String(selectedSpecialtyId));
    const targetDoctor = Array.isArray(visibleDoctors)
      ? visibleDoctors.find((d) => String(d.doctorId) === String(selectedDoctorId))
      : null;

    if (!targetDoctor) {
      setBookingError('Selected doctor is not in the current list. Please choose an eligible doctor.');
      return;
    }
    if (!activeMode) {
      setBookingError('Please choose a consultation mode.');
      return;
    }
    if (!targetDoctor.consultationModes?.includes(activeMode)) {
      setBookingError('Selected consultation mode is not offered by this doctor.');
      return;
    }
    if (activeMode === 'IN_CLINIC') {
      if (!activeLocationId) {
        setBookingError('Please select a clinic location for your in-clinic visit.');
        return;
      }
      if (!targetDoctor.clinics?.some((c) => String(c.id) === String(activeLocationId))) {
        setBookingError('Selected clinic does not belong to this doctor.');
        return;
      }
    }

    if (!isDate(selectedDate) || selectedDate < getTodayIso()) {
      setBookingError('Please select a valid appointment date.');
      return;
    }

    const offer = getCurrentSlot(selectedDoctorId, selectedDate, selectedSlotId);
    if (!offer || !offer.offerVersion) {
      setBookingError('Please select an available time slot.');
      return;
    }
    if (offer.consultationMode !== activeMode
        || (activeMode === 'IN_CLINIC' && String(offer.locationId) !== String(activeLocationId))
        || (activeMode === 'VIDEO' && offer.locationId != null)) {
      setBookingError('Selected time slot does not match the chosen consultation mode or clinic. Please reselect a slot.');
      return;
    }

    const maxReasonLength = 255;
    const trimmedReason = bookingReason.trim();
    if (!trimmedReason) {
      setBookingError('Please enter a reason for the visit.');
      return;
    }
    if (trimmedReason.length > maxReasonLength) {
      setBookingError(`Visit reason cannot exceed ${maxReasonLength} characters.`);
      return;
    }

    const requestUserId = typeof activeUserIdRef !== 'undefined' && activeUserIdRef.current != null
      ? activeUserIdRef.current
      : user?.id;
    if (requestUserId == null) {
      setBookingError('Your signed-in session is unavailable. Please sign in and try again.');
      return;
    }

    bookingInProgress.current = true;
    setIsBooking(true);
    const draft = {
      selectedSpecialtyId,
      selectedDoctorId,
      selectedMode: activeMode,
      selectedLocationId: activeMode === 'IN_CLINIC' ? activeLocationId : '',
      selectedDate,
      selectedSlotId,
      selectedOfferVersion: offer.offerVersion,
      bookingReason,
    };
    try {
      formDrafts.save(requestUserId, 'booking', draft);
      const request = {
        slotId: offer.slotId,
        expectedDate: selectedDate,
        offerVersion: offer.offerVersion,
        reason: trimmedReason,
        expectedPatientUserId: requestUserId,
      };
      const response = await api.post('/v2/appointments', request);
      const booked = requireV2BookingResult(response, {
        slotId: request.slotId,
        expectedDate: request.expectedDate,
        offerVersion: request.offerVersion,
        expectedConsultationMode: activeMode,
        expectedLocationId: activeMode === 'IN_CLINIC' ? Number(activeLocationId) : null,
        expectedFee: offer.fee,
      });
      if ((typeof mountedRef !== 'undefined' && !mountedRef.current)
          || (typeof activeUserIdRef !== 'undefined' && activeUserIdRef.current !== requestUserId)) {
        return;
      }
      formDrafts.discard(requestUserId, 'booking', draft);

      const modeLabel = booked.consultationMode === 'VIDEO'
        ? 'Video Consultation'
        : `In-Clinic${booked.clinicName ? ` at ${booked.clinicName}` : ''}`;
      setBookingSuccess(
        `Appointment #${booked.appointmentId} confirmed (${modeLabel}) for ${formatDate(booked.date)} — ${formatConsultationFee(booked.consultationFee)}!`,
      );
      selectSlot(null);
      setBookingReason('');
      await fetchAppointments();
      if ((typeof mountedRef !== 'undefined' && !mountedRef.current)
          || (typeof activeUserIdRef !== 'undefined' && activeUserIdRef.current !== requestUserId)) {
        return;
      }
      refreshSlots();
    } catch (err) {
      if ((typeof mountedRef !== 'undefined' && !mountedRef.current)
          || (typeof activeUserIdRef !== 'undefined' && activeUserIdRef.current !== requestUserId)) {
        return;
      }
      if (err?.response?.status === 409) {
        selectSlot(null);
        formDrafts.save(requestUserId, 'booking', {
          ...draft,
          selectedSlotId: null,
          selectedOfferVersion: null,
        });
        if (typeof navigate === 'function' && typeof searchParams !== 'undefined'
            && (searchParams?.get?.('slotId') || searchParams?.get?.('offerVersion'))) {
          const cleaned = new URLSearchParams(searchParams.toString());
          cleaned.delete('slotId');
          cleaned.delete('offerVersion');
          const nextSearch = cleaned.toString();
          navigate(nextSearch ? `/patient?${nextSearch}` : '/patient', { replace: true });
        }
        refreshSlots();
        setBookingError(
          mutationErrorMessage(err, 'This appointment slot expired, changed, or was already booked. Available slots have been refreshed.'),
        );
      } else {
        const reasonError = err?.response?.data?.errors?.reason;
        setBookingError(
          reasonError || mutationErrorMessage(err, 'Failed to book appointment. Please check availability and try again.'),
        );
      }
    } finally {
      bookingInProgress.current = false;
      if (typeof mountedRef === 'undefined' || mountedRef.current) {
        setIsBooking(false);
      }
    }
  };

  // Summary Metrics
  const totalCount = appointments.length;
  const confirmedCount = appointments.filter(
    (a) => a.status === 'CONFIRMED',
  ).length;
  const completedCount = appointments.filter(
    (a) => a.status === 'COMPLETED',
  ).length;
  const cancelledCount = appointments.filter(
    (a) => a.status === 'CANCELLED',
  ).length;

  // Filtered Appointments
  const filteredAppointments = appointments.filter((appt) => {
    if (statusFilter === 'ALL') return true;
    return appt.status === statusFilter;
  });

  // Filtered Doctors by Specialization (already verified & discovery-eligible from /v2/discovery/doctors)
  const filteredDoctors =
    selectedSpecialtyId === 'all'
      ? doctors
      : doctors.filter(
          (doc) => String(doc.specialization?.id) === String(selectedSpecialtyId),
        );

  const selectedDoctorObj = filteredDoctors.find(
    (doc) => String(doc.doctorId) === String(selectedDoctorId),
  ) || null;

  const selectedClinicObj = selectedMode === 'IN_CLINIC' && selectedDoctorObj
    ? selectedDoctorObj.clinics?.find((c) => String(c.id) === String(selectedLocationId)) || null
    : null;

  const filteredOffers = availableSlots.filter((offer) => {
    if (selectedMode && offer.consultationMode !== selectedMode) return false;
    if (selectedMode === 'IN_CLINIC' && selectedLocationId) {
      return String(offer.locationId) === String(selectedLocationId);
    }
    if (selectedMode === 'VIDEO') {
      return offer.locationId == null;
    }
    return true;
  });

  const selectedOfferObj = filteredOffers.find((offer) => offer.slotId === selectedSlotId) || null;

  return (
    <div className="patient-dashboard">
      {/* Top Header */}
      <header className="dashboard-header">
        <div className="dashboard-brand">
          <h1>ClinicGrid</h1>
          <span className="brand-badge">Patient Portal</span>
        </div>
        <div className="dashboard-user-area">
          <span className="user-email-tag">
            {patientProfile
              ? `${patientProfile.firstName} ${patientProfile.lastName} (${user?.email})`
              : user?.email}
          </span>
          <button
            type="button"
            className="btn-secondary"
            onClick={handleLogout}
          >
            Sign Out
          </button>
        </div>
      </header>

      {/* Tabs Navigation */}
      <nav className="dashboard-tabs">
        <button
          type="button"
          className={`tab-btn ${activeTab === 'appointments' ? 'active' : ''}`}
          onClick={() => {
            setActiveTab('appointments');
            setGlobalNotice('');
          }}
        >
          My Appointments ({totalCount})
        </button>
        <button
          type="button"
          className={`tab-btn ${activeTab === 'book' ? 'active' : ''}`}
          onClick={() => {
            setActiveTab('book');
            setGlobalNotice('');
          }}
        >
          Book Appointment
        </button>
        <button
          type="button"
          className={`tab-btn ${activeTab === 'profile' ? 'active' : ''}`}
          onClick={() => {
            setActiveTab('profile');
            setGlobalNotice('');
          }}
        >
          My Profile
        </button>
        <button
          type="button"
          className={`tab-btn ${activeTab === 'assistant' ? 'active' : ''}`}
          onClick={() => {
            setActiveTab('assistant');
            setGlobalNotice('');
          }}
        >
          AI Assistant
        </button>
        <button
          type="button"
          className={`tab-btn ${activeTab === 'bills' ? 'active' : ''}`}
          onClick={() => {
            setActiveTab('bills');
            setGlobalNotice('');
          }}
        >
          My Bills
        </button>
      </nav>

      {/* Main Content Area */}
      <main className="dashboard-content">
        {activeTab === 'assistant' && <PatientAIAssistant />}
        {activeTab === 'bills' && <PatientBillsPanel />}
        {/* Profile Uninitialized Alert */}
        {profileNotFound && (
          <div
            className="dashboard-alert alert-warning"
            role="alert"
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              alignItems: 'center',
              flexWrap: 'wrap',
              gap: '12px',
            }}
          >
            <div>
              <strong>Profile Incomplete:</strong> Your patient profile has not been completed yet. Please fill in your profile details to unlock appointment booking.
            </div>
            <button
              type="button"
              className="btn btn-secondary"
              onClick={() => {
                setActiveTab('profile');
                setGlobalNotice('');
              }}
              style={{ whiteSpace: 'nowrap' }}
            >
              Complete Profile Now
            </button>
          </div>
        )}

        {/* Global Action Notice */}
        {globalNotice && (
          <div className="dashboard-alert alert-success" role="status">
            <span>{globalNotice}</span>
          </div>
        )}

        {refreshWarning && (
          <div className="dashboard-alert alert-warning" role="status">
            <span>{refreshWarning}</span>
          </div>
        )}

        {/* VIEW 1: MY APPOINTMENTS */}
        {activeTab === 'appointments' && (
          <>
            {/* Metrics Row */}
            <section className="metrics-row">
              <div className="metric-tile">
                <span className="metric-label">Total Appointments</span>
                <span className="metric-val">{totalCount}</span>
              </div>
              <div className="metric-tile">
                <span className="metric-label">Upcoming / Confirmed</span>
                <span className="metric-val" style={{ color: '#16a34a' }}>
                  {confirmedCount}
                </span>
              </div>
              <div className="metric-tile">
                <span className="metric-label">Completed</span>
                <span className="metric-val" style={{ color: '#2563eb' }}>
                  {completedCount}
                </span>
              </div>
              <div className="metric-tile">
                <span className="metric-label">Cancelled</span>
                <span className="metric-val" style={{ color: '#dc2626' }}>
                  {cancelledCount}
                </span>
              </div>
            </section>

            {/* Filter Toolbar */}
            <div className="filter-toolbar">
              <div className="filter-btn-group">
                {['ALL', 'CONFIRMED', 'COMPLETED', 'CANCELLED', 'NO_SHOW'].map(
                  (status) => (
                    <button
                      key={status}
                      type="button"
                      className={`filter-btn ${statusFilter === status ? 'active' : ''}`}
                      onClick={() => setStatusFilter(status)}
                    >
                      {status === 'ALL'
                        ? 'All'
                        : status.charAt(0) + status.slice(1).toLowerCase()}
                    </button>
                  ),
                )}
              </div>
              <button
                type="button"
                className="btn-secondary"
                onClick={fetchAppointments}
                disabled={appointmentsLoading}
              >
                {appointmentsLoading ? 'Refreshing...' : '↻ Refresh'}
              </button>
            </div>

            {/* Error Message */}
            {appointmentsError && (
              <div className="dashboard-alert alert-error">
                {appointmentsError}
              </div>
            )}

            {/* Appointments Stack */}
            {appointmentsLoading && appointments.length === 0 ? (
              <div className="empty-placeholder">
                <p>Loading your appointments...</p>
              </div>
            ) : filteredAppointments.length === 0 ? (
              <div className="empty-placeholder">
                <h3>No appointments found</h3>
                <p>
                  {statusFilter === 'ALL'
                    ? "You haven't booked any appointments yet."
                    : `No appointments with status "${statusFilter}".`}
                </p>
                <button
                  type="button"
                  className="btn-primary"
                  onClick={() => setActiveTab('book')}
                >
                  Book an Appointment
                </button>
              </div>
            ) : (
              <div className="appointments-stack">
                {filteredAppointments.map((appt) => {
                  const statusClass =
                    appt.status === 'CONFIRMED'
                      ? 'status-confirmed'
                      : appt.status === 'COMPLETED'
                        ? 'status-completed'
                        : appt.status === 'CANCELLED'
                          ? 'status-cancelled'
                          : 'status-noshow';

                  const canCancel = appt.status === 'CONFIRMED';
                  const isDocVerified = appt.doctor?.verificationStatus === 'VERIFIED';

                  return (
                    <article key={appt.id} className="appointment-card">
                      <div className="card-main">
                        <div className="card-header-line">
                          <span className="card-date-time">
                            📅 {formatDate(appt.slot?.date)} •{' '}
                            {formatTime(appt.slot?.startTime)} –{' '}
                            {formatTime(appt.slot?.endTime)}
                          </span>
                          <span className={`status-pill ${statusClass}`}>
                            {appt.status}
                          </span>
                        </div>

                        <div className="card-doctor-info">
                          <span className="doctor-name">
                            Dr. {appt.doctor?.firstName} {appt.doctor?.lastName}
                          </span>
                          <span className="doctor-specialty">
                            {appt.doctor?.specialization?.name}
                            {appt.doctor?.qualification &&
                              ` (${appt.doctor.qualification})`}
                            {appt.doctor?.experience != null &&
                              ` • ${appt.doctor.experience} yrs exp`}
                          </span>
                        </div>

                        {appt.offerSnapshot && (
                          <div className="offer-snapshot-meta">
                            <span className="offer-mode-badge">
                              {appt.offerSnapshot.consultationMode === 'VIDEO' ? 'Video Consultation' : 'In-Clinic'}
                            </span>
                            {appt.offerSnapshot.clinicName && (
                              <span>
                                <strong>{appt.offerSnapshot.clinicName}</strong>
                                {appt.offerSnapshot.clinicAddress ? ` (${appt.offerSnapshot.clinicAddress})` : ''}
                              </span>
                            )}
                            {appt.offerSnapshot.consultationFee != null && (
                              <span>Fee: {formatConsultationFee(appt.offerSnapshot.consultationFee)}</span>
                            )}
                          </div>
                        )}

                        {appt.reason && (
                          <div className="card-reason">
                            <strong>Reason:</strong> {appt.reason}
                          </div>
                        )}

                        {!isDocVerified && (
                          <div className="video-locked-notice">
                            ⚠️ Doctor verification pending — Video consultation room locked
                          </div>
                        )}

                        {appt.status === 'CANCELLED' && (
                          <div className="cancellation-details">
                            <div className="cancellation-details-title">Cancellation Details</div>
                            {appt.cancelledAt || appt.cancelledByRole || appt.cancellationReason || appt.cancellationSlotOutcome ? (
                              <div className="cancellation-details-list">
                                {(appt.cancelledByRole || appt.cancelledAt) && (
                                  <div>
                                    <strong>Cancelled by:</strong>{' '}
                                    {formatCancelledByRole(appt.cancelledByRole) || 'Recorded'}
                                    {appt.cancelledAt ? ` on ${formatCancelledAt(appt.cancelledAt)}` : ''}
                                  </div>
                                )}
                                {appt.cancellationSlotOutcome && (
                                  <div>
                                    <strong>Slot status:</strong>{' '}
                                    {formatSlotOutcomeLabel(appt.cancellationSlotOutcome)}
                                  </div>
                                )}
                                {appt.cancellationReason && (
                                  <div>
                                    <strong>Cancellation reason:</strong> {appt.cancellationReason}
                                  </div>
                                )}
                              </div>
                            ) : (
                              <div className="cancellation-details-legacy">
                                Cancelled before detailed tracking was enabled.
                              </div>
                            )}
                          </div>
                        )}

                        <div className="card-footer-meta">
                          Appointment #{appt.id} • Booked on{' '}
                          {formatDate(appt.createdAt?.split('T')[0])}
                        </div>
                      </div>

                      <div className="card-actions">
                        {isDocVerified && appt.status === 'CONFIRMED' && appt.offerSnapshot?.consultationMode !== 'IN_CLINIC' && (
                          videoConsultationEnabled === true ? (
                            <button
                              type="button"
                              className="btn-join-video"
                              onClick={() => setActiveVideoApptId(appt.id)}
                            >
                              📹 Join Video Call
                            </button>
                          ) : (
                            <button
                              type="button"
                              className="btn-join-video disabled"
                              disabled
                              title={videoConsultationMessage}
                            >
                              📹 Video Call (Disabled)
                            </button>
                          )
                        )}
                        {canCancel && (
                          <button
                            type="button"
                            className="btn-cancel-appt"
                            onClick={() => openCancelModal(appt)}
                          >
                            Cancel Appointment
                          </button>
                        )}
                      </div>
                    </article>
                  );
                })}
              </div>
            )}
          </>
        )}

        {/* VIEW 2: BOOK APPOINTMENT */}
        {activeTab === 'book' && (
          <div className="booking-card">
            <h2>Book an Appointment</h2>
            <p className="booking-subtitle">
              Choose a specialist, pick an available slot, and confirm your visit.
            </p>

            {profileNotFound && (
              <div
                className="dashboard-alert alert-warning"
                style={{
                  marginBottom: '20px',
                  display: 'flex',
                  justifyContent: 'space-between',
                  alignItems: 'center',
                  flexWrap: 'wrap',
                  gap: '12px',
                }}
              >
                <span>
                  <strong>Appointment booking is locked:</strong> Please complete your patient profile before scheduling an appointment.
                </span>
                <button
                  type="button"
                  className="btn btn-secondary"
                  onClick={() => {
                    setActiveTab('profile');
                    setGlobalNotice('');
                  }}
                  style={{ whiteSpace: 'nowrap' }}
                >
                  Go to Profile Form
                </button>
              </div>
            )}

            {bookingSuccess && (
              <div
                className="dashboard-alert alert-success"
                style={{ marginBottom: '20px' }}
              >
                <span>{bookingSuccess}</span>
              </div>
            )}

            {bookingError && (
              <div
                className="dashboard-alert alert-error"
                style={{ marginBottom: '20px' }}
              >
                <span>{bookingError}</span>
              </div>
            )}

            {doctorsError && (
              <div className="dashboard-alert alert-error" role="alert" style={{ marginBottom: '20px', display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: '12px', flexWrap: 'wrap' }}>
                <span>{doctorsError}</span>
                <button type="button" className="btn-secondary" onClick={fetchDoctorsAndSpecialties}>
                  Retry Loading Doctors
                </button>
              </div>
            )}

            <form onSubmit={handleBookSubmit} className="form-layout" noValidate>
              {/* Step 1: Filter Specialization */}
              <div className="form-field">
                <label htmlFor="specialty-filter">
                  1. Filter by Specialization (Optional)
                </label>
                <select
                  id="specialty-filter"
                  className="form-control"
                  value={selectedSpecialtyId}
                  onChange={(e) => {
                    const nextSpecId = e.target.value;
                    specialtySeqRef.current += 1;
                    selectedSpecialtyIdRef.current = nextSpecId;
                    setSelectedSpecialtyId(nextSpecId);
                    selectDoctor('');
                    syncSelectionForDoctor(null);
                    setDoctorsError('');
                    loadDoctorsForSpecialty(nextSpecId);
                  }}
                  disabled={isBooking || doctorsLoading}
                >
                  <option value="all">All Specializations</option>
                  {specializations.map((spec) => (
                    <option key={spec.id} value={spec.id}>
                      {spec.name}
                    </option>
                  ))}
                </select>
              </div>

              {/* Step 2: Select Verified Discovery Doctor */}
              <div className="form-field">
                <label htmlFor="doctor-search-input">Search Doctors (optional)</label>
                <div style={{ display: 'flex', gap: '8px', marginBottom: '8px' }}>
                  <input
                    id="doctor-search-input"
                    type="text"
                    className="form-control"
                    placeholder="Filter by doctor name, clinic, city, or qualification"
                    value={doctorSearchQuery}
                    maxLength={100}
                    onChange={(e) => setDoctorSearchQuery(e.target.value)}
                    disabled={isBooking}
                  />
                  <button
                    type="button"
                    className="btn-secondary"
                    onClick={() => searchOrPageDoctors({ query: doctorSearchQuery, page: 0, append: false })}
                    disabled={isBooking || doctorsLoading}
                  >
                    Search
                  </button>
                </div>
                <label htmlFor="doctor-select">2. Select Doctor *</label>
                <select
                  id="doctor-select"
                  className="form-control"
                  value={selectedDoctorId}
                  onChange={(e) => {
                    const nextId = e.target.value;
                    setBookingError('');
                    selectDoctor(nextId);
                    const matched = doctors.find((d) => String(d.doctorId) === String(nextId)) || null;
                    syncSelectionForDoctor(matched);
                  }}
                  disabled={isBooking || doctorsLoading}
                  required
                >
                  <option value="">
                    {doctorsLoading ? 'Loading verified doctors...' : '-- Choose a doctor --'}
                  </option>
                  {filteredDoctors.map((doc) => (
                    <option key={doc.doctorId} value={doc.doctorId}>
                      {doc.displayName || `Dr. ${doc.firstName} ${doc.lastName}`} (
                      {doc.specialization?.name || 'General'}
                      {doc.qualification ? ` - ${doc.qualification}` : ''})
                    </option>
                  ))}
                </select>
                {hasMoreDoctors && !doctorsError && (
                  <button
                    type="button"
                    className="btn-secondary"
                    style={{ marginTop: '8px', alignSelf: 'flex-start' }}
                    disabled={isBooking || loadingMoreDoctors || doctorsLoading}
                    onClick={() => searchOrPageDoctors({
                      specId: committedSearchRef.current.specId,
                      query: committedSearchRef.current.query,
                      page: doctorsPage + 1,
                      append: true,
                    })}
                  >
                    {loadingMoreDoctors ? 'Loading more doctors...' : 'Load more doctors'}
                  </button>
                )}
                {!doctorsLoading && !doctorsError && filteredDoctors.length === 0 && (
                  <span
                    style={{
                      fontSize: '13px',
                      color: 'var(--text)',
                      marginTop: '4px',
                    }}
                  >
                    No verified doctors available for this specialization.
                  </span>
                )}
              </div>

              {selectedDoctorObj && (
                <div className="booking-doctor-summary">
                  <strong>
                    {selectedDoctorObj.displayName || `Dr. ${selectedDoctorObj.firstName} ${selectedDoctorObj.lastName}`}
                  </strong>
                  <span>
                    {selectedDoctorObj.specialization?.name || 'General'}
                    {selectedDoctorObj.qualification ? ` · ${selectedDoctorObj.qualification}` : ''}
                    {Number.isFinite(selectedDoctorObj.experience) ? ` · ${selectedDoctorObj.experience} yrs exp` : ''}
                  </span>
                  <span>
                    Modes:{' '}
                    {(selectedDoctorObj.consultationModes || []).map((m) => (
                      m === 'IN_CLINIC'
                        ? `In-Clinic (from ${formatConsultationFee(selectedDoctorObj.startingInClinicFee)})`
                        : `Video Consultation (${formatConsultationFee(selectedDoctorObj.videoConsultationFee)})`
                    )).join(' • ') || 'None available'}
                  </span>
                </div>
              )}

              {/* Step 3: Consultation Mode */}
              {selectedDoctorId && (
                <div className="form-field">
                  <label htmlFor="consultation-mode-select">3. Consultation Mode *</label>
                  <select
                    id="consultation-mode-select"
                    className="form-control"
                    value={selectedMode}
                    onChange={(e) => {
                      const nextMode = e.target.value;
                      setBookingError('');
                      updateSelectedMode(nextMode);
                      selectSlot(null);
                      if (nextMode === 'IN_CLINIC') {
                        const firstClinic = selectedDoctorObj?.clinics?.[0]?.id;
                        updateSelectedLocationId(firstClinic ? String(firstClinic) : '');
                      } else {
                        updateSelectedLocationId('');
                      }
                    }}
                    disabled={isBooking}
                    required
                  >
                    {!(selectedDoctorObj?.consultationModes?.length) && (
                      <option value="">No consultation modes available</option>
                    )}
                    {(selectedDoctorObj?.consultationModes || []).map((mode) => (
                      <option key={mode} value={mode}>
                        {mode === 'IN_CLINIC'
                          ? `In-Clinic Consultation${selectedDoctorObj.startingInClinicFee != null ? ` (from ${formatConsultationFee(selectedDoctorObj.startingInClinicFee)})` : ''}`
                          : `Video Consultation (${formatConsultationFee(selectedDoctorObj.videoConsultationFee)})`}
                      </option>
                    ))}
                  </select>
                </div>
              )}

              {/* Step 4: Active Clinic Selector (IN_CLINIC) or Video Consultation Info */}
              {selectedDoctorId && selectedMode === 'IN_CLINIC' && (
                <div className="form-field">
                  <label htmlFor="clinic-select">4. Select Clinic Location *</label>
                  <select
                    id="clinic-select"
                    className="form-control"
                    value={selectedLocationId}
                    onChange={(e) => {
                      setBookingError('');
                      updateSelectedLocationId(e.target.value);
                      selectSlot(null);
                    }}
                    disabled={isBooking}
                    required
                  >
                    <option value="">-- Choose a clinic --</option>
                    {(selectedDoctorObj?.clinics || []).map((clinic) => (
                      <option key={clinic.id} value={clinic.id}>
                        {clinic.clinicName} — {clinic.city} ({formatConsultationFee(clinic.inClinicFee)})
                      </option>
                    ))}
                  </select>
                  {selectedClinicObj && (
                    <div className="booking-offer-summary">
                      <strong>{selectedClinicObj.clinicName}</strong>
                      <span>
                        {selectedClinicObj.address || [
                          selectedClinicObj.addressLine1,
                          selectedClinicObj.addressLine2,
                          selectedClinicObj.locality,
                          selectedClinicObj.city,
                          selectedClinicObj.state,
                          selectedClinicObj.postalCode,
                        ].filter(Boolean).join(', ')}
                      </span>
                      <span>In-Clinic Fee: {formatConsultationFee(selectedClinicObj.inClinicFee)}</span>
                    </div>
                  )}
                </div>
              )}

              {selectedDoctorId && selectedMode === 'VIDEO' && (
                <div className="booking-offer-summary">
                  <strong>Video Consultation</strong>
                  <span>
                    Online video consultation — no physical clinic required. Fee:{' '}
                    {formatConsultationFee(selectedDoctorObj?.videoConsultationFee)}
                  </span>
                </div>
              )}

              {/* Step 5: Date Picker */}
              <div className="form-field">
                <label htmlFor="appointment-date">5. Choose Date *</label>
                <input
                  id="appointment-date"
                  type="date"
                  className="form-control"
                  value={selectedDate}
                  min={getTodayIso()}
                  onChange={(e) => selectDate(e.target.value)}
                  disabled={isBooking}
                  required
                />
              </div>

              {/* Step 6: Available V2 Slots Selection */}
              <div className="form-field">
                <label>6. Select Time Slot *</label>
                {offerReplaced && selectedSlotId == null && (
                  <div className="dashboard-alert alert-warning" role="status" style={{ marginBottom: '8px' }}>
                    The previously selected slot offer was updated or replaced (or is no longer available). Please review available slots and current fees, and select a slot manually.
                  </div>
                )}
                {!selectedDoctorId ? (
                  <span style={{ fontSize: '13px', color: 'var(--text)' }}>
                    Please select a doctor to view available slots.
                  </span>
                ) : slotsStatus === 'idle' ? (
                  <span style={{ fontSize: '13px', color: 'var(--text)' }}>
                    Please choose a valid date to view available slots.
                  </span>
                ) : slotsStatus === 'loading' ? (
                  <span style={{ fontSize: '13px', color: 'var(--text)' }}>
                    Loading available slots...
                  </span>
                ) : slotsStatus === 'error' ? (
                  <div role="alert" className="dashboard-alert alert-error">
                    Unable to load available slots. Please try again.
                  </div>
                ) : filteredOffers.length === 0 ? (
                  <span style={{ fontSize: '13px', color: 'var(--text)' }}>
                    {availableSlots.length > 0
                      ? `No available ${selectedMode === 'VIDEO' ? 'video' : 'in-clinic'} slots for this selection on ${formatDate(selectedDate)} (${availableSlots.length} slot(s) offered under other modes/clinics).`
                      : `No available slots for this doctor on ${formatDate(selectedDate)}. Please choose another date or doctor.`}
                  </span>
                ) : (
                  <div className="slots-grid">
                    {filteredOffers.map((offer) => {
                      const isSelected = selectedSlotId === offer.slotId;
                      return (
                        <button
                          key={offer.slotId}
                          type="button"
                          className={`slot-pill ${isSelected ? 'active' : ''}`}
                          onClick={() => selectSlot(offer.slotId)}
                          disabled={isBooking}
                        >
                          {formatTime(offer.startTime)} – {formatTime(offer.endTime)} · {formatConsultationFee(offer.fee)}
                        </button>
                      );
                    })}
                  </div>
                )}
              </div>

              {/* Step 7: Reason for Visit */}
              <div className="form-field">
                <label htmlFor="appointment-reason">
                  7. Reason for Visit *
                </label>
                <textarea
                  id="appointment-reason"
                  className="form-control"
                  rows="3"
                  maxLength={255}
                  placeholder="Describe your symptoms or the purpose of your appointment"
                  value={bookingReason}
                  onChange={(e) => setBookingReason(e.target.value)}
                  disabled={isBooking}
                  required
                />
                <span style={{ fontSize: '12px', color: bookingReason.trim().length > 255 ? 'var(--danger, #b91c1c)' : 'var(--text)' }}>
                  {bookingReason.trim().length}/255 characters
                </span>
              </div>

              {selectedOfferObj && (
                <div className="booking-offer-summary">
                  <strong>Booking Summary</strong>
                  <span>
                    {selectedMode === 'VIDEO'
                      ? 'Video Consultation'
                      : `In-Clinic (${selectedClinicObj?.clinicName || 'Clinic'})`}
                    {' • '}
                    {formatDate(selectedOfferObj.date)} ({formatTime(selectedOfferObj.startTime)} – {formatTime(selectedOfferObj.endTime)})
                    {' • '}
                    {formatConsultationFee(selectedOfferObj.fee)}
                  </span>
                </div>
              )}

              {/* Submit Button */}
              <button
                type="submit"
                className="btn-primary"
                disabled={
                  isBooking ||
                  slotsStatus !== 'ready' ||
                  !selectedDoctorId ||
                  !selectedDoctorObj ||
                  !selectedMode ||
                  (selectedMode === 'IN_CLINIC' && !selectedLocationId) ||
                  !selectedOfferObj ||
                  !bookingReason.trim() ||
                  bookingReason.trim().length > 255 ||
                  profileNotFound
                }
              >
                {isBooking ? 'Confirming Booking...' : 'Confirm Appointment'}
              </button>
            </form>
          </div>
        )}

        {/* VIEW 3: MY PROFILE */}
        {activeTab === 'profile' && (
          <div className="profile-card">
            <h2>Patient Profile</h2>

            {profileLoading ? (
              <p>Loading profile information...</p>
            ) : profileNotFound ? (
              <div className="profile-completion-section">
                <div
                  className="dashboard-alert alert-warning"
                  style={{ marginBottom: '20px' }}
                >
                  <span>
                    <strong>Complete Your Profile:</strong> Please enter your details below to initialize your medical record and enable appointment booking.
                  </span>
                </div>

                {profileSubmitError && (
                  <div
                    className="dashboard-alert alert-error"
                    style={{ marginBottom: '20px' }}
                    role="alert"
                  >
                    <span>{profileSubmitError}</span>
                  </div>
                )}

                <form onSubmit={handleProfileSubmit} className="form-layout" noValidate>
                  <div className="form-field-row">
                    <div className="form-field">
                      <label htmlFor="profile-firstName">First Name *</label>
                      <input
                        id="profile-firstName"
                        type="text"
                        className="form-control"
                        placeholder="e.g. Jane"
                        value={profileForm.firstName}
                        onChange={(e) =>
                          setProfileForm((prev) => ({
                            ...prev,
                            firstName: e.target.value,
                          }))
                        }
                        disabled={isSubmittingProfile}
                        maxLength={50}
                        required
                      />
                      {profileFormErrors.firstName && (
                        <span className="form-field-error">
                          {profileFormErrors.firstName}
                        </span>
                      )}
                    </div>

                    <div className="form-field">
                      <label htmlFor="profile-lastName">Last Name *</label>
                      <input
                        id="profile-lastName"
                        type="text"
                        className="form-control"
                        placeholder="e.g. Doe"
                        value={profileForm.lastName}
                        onChange={(e) =>
                          setProfileForm((prev) => ({
                            ...prev,
                            lastName: e.target.value,
                          }))
                        }
                        disabled={isSubmittingProfile}
                        maxLength={50}
                        required
                      />
                      {profileFormErrors.lastName && (
                        <span className="form-field-error">
                          {profileFormErrors.lastName}
                        </span>
                      )}
                    </div>
                  </div>

                  <div className="form-field-row">
                    <div className="form-field">
                      <label htmlFor="profile-dob">Date of Birth *</label>
                      <input
                        id="profile-dob"
                        type="date"
                        className="form-control"
                        max={getTodayIso()}
                        value={profileForm.dateOfBirth}
                        onChange={(e) =>
                          setProfileForm((prev) => ({
                            ...prev,
                            dateOfBirth: e.target.value,
                          }))
                        }
                        disabled={isSubmittingProfile}
                        required
                      />
                      {profileFormErrors.dateOfBirth && (
                        <span className="form-field-error">
                          {profileFormErrors.dateOfBirth}
                        </span>
                      )}
                    </div>

                    <div className="form-field">
                      <label htmlFor="profile-gender">Gender *</label>
                      <select
                        id="profile-gender"
                        className="form-control"
                        value={profileForm.gender}
                        onChange={(e) =>
                          setProfileForm((prev) => ({
                            ...prev,
                            gender: e.target.value,
                          }))
                        }
                        disabled={isSubmittingProfile}
                        required
                      >
                        <option value="">Select Gender</option>
                        <option value="MALE">Male</option>
                        <option value="FEMALE">Female</option>
                        <option value="OTHER">Other</option>
                      </select>
                      {profileFormErrors.gender && (
                        <span className="form-field-error">
                          {profileFormErrors.gender}
                        </span>
                      )}
                    </div>
                  </div>

                  <div className="form-field">
                    <label htmlFor="profile-phone">Phone Number *</label>
                    <input
                      id="profile-phone"
                      type="tel"
                      className="form-control"
                      placeholder="e.g. +1 555-123-4567"
                      value={profileForm.phone}
                      onChange={(e) =>
                        setProfileForm((prev) => ({
                          ...prev,
                          phone: e.target.value,
                        }))
                      }
                      disabled={isSubmittingProfile}
                      maxLength={20}
                      required
                    />
                    {profileFormErrors.phone && (
                      <span className="form-field-error">
                        {profileFormErrors.phone}
                      </span>
                    )}
                  </div>

                  <div className="profile-item" style={{ marginTop: '8px', marginBottom: '8px' }}>
                    <span className="profile-item-label">Linked Account Email</span>
                    <span className="profile-item-value">{user?.email}</span>
                  </div>

                  <button
                    type="submit"
                    className="btn-primary"
                    disabled={isSubmittingProfile}
                    style={{ minWidth: '180px', marginTop: '12px' }}
                  >
                    {isSubmittingProfile ? 'Saving Profile...' : 'Complete Profile'}
                  </button>
                </form>
              </div>
            ) : (
              <div className="profile-grid">
                <div className="profile-item">
                  <span className="profile-item-label">Full Name</span>
                  <span className="profile-item-value">
                    {patientProfile?.firstName} {patientProfile?.lastName}
                  </span>
                </div>
                <div className="profile-item">
                  <span className="profile-item-label">Patient ID</span>
                  <span className="profile-item-value">
                    #{patientProfile?.id}
                  </span>
                </div>
                <div className="profile-item">
                  <span className="profile-item-label">Email Address</span>
                  <span className="profile-item-value">
                    {patientProfile?.user?.email || user?.email}
                  </span>
                </div>
                <div className="profile-item">
                  <span className="profile-item-label">Phone Number</span>
                  <span className="profile-item-value">
                    {patientProfile?.phone || 'Not provided'}
                  </span>
                </div>
                <div className="profile-item">
                  <span className="profile-item-label">Date of Birth</span>
                  <span className="profile-item-value">
                    {formatDate(patientProfile?.dateOfBirth)}
                  </span>
                </div>
                <div className="profile-item">
                  <span className="profile-item-label">Gender</span>
                  <span className="profile-item-value">
                    {patientProfile?.gender || 'Not specified'}
                  </span>
                </div>
                <div className="profile-item">
                  <span className="profile-item-label">System User ID</span>
                  <span className="profile-item-value">
                    #{patientProfile?.user?.id}
                  </span>
                </div>
                <div className="profile-item">
                  <span className="profile-item-label">System Role</span>
                  <span className="profile-item-value">
                    {patientProfile?.user?.role || user?.role}
                  </span>
                </div>
              </div>
            )}
          </div>
        )}
      </main>

      {/* Confirmation Modal for Appointment Cancellation */}
      {cancellingAppt && (
        <div
          className="modal-backdrop"
          onClick={closeCancelModal}
        >
          <div
            className="modal-dialog"
            onClick={(e) => e.stopPropagation()}
            role="dialog"
            aria-modal="true"
            aria-labelledby="cancel-modal-title"
          >
            <h3 id="cancel-modal-title">Cancel Appointment</h3>
            <p>
              Are you sure you want to cancel your appointment with{' '}
              <strong>
                Dr. {cancellingAppt.doctor?.firstName}{' '}
                {cancellingAppt.doctor?.lastName}
              </strong>{' '}
              on <strong>{formatDate(cancellingAppt.slot?.date)}</strong> at{' '}
              <strong>{formatTime(cancellingAppt.slot?.startTime)}</strong>?
            </p>

            <div className="cancel-reason-field">
              <label htmlFor="patient-cancel-reason">
                Cancellation Reason (Optional)
              </label>
              <textarea
                id="patient-cancel-reason"
                className="modal-textarea"
                rows="3"
                maxLength={MAX_CANCELLATION_REASON_LENGTH}
                placeholder="Share a brief reason for cancelling (up to 500 characters)"
                value={cancelReason}
                onChange={(e) => setCancelReason(e.target.value)}
                disabled={isCancelling}
              />
              <div className="char-counter">
                {cancelReason.length}/{MAX_CANCELLATION_REASON_LENGTH}
              </div>
            </div>

            {cancelError && (
              <div
                className="dashboard-alert alert-error"
                style={{ marginBottom: '16px' }}
                role="alert"
              >
                <span>{cancelError}</span>
              </div>
            )}

            {cancelRefreshWarning && (
              <div
                className="dashboard-alert alert-warning"
                style={{ marginBottom: '16px' }}
                role="status"
              >
                <span>{cancelRefreshWarning}</span>
              </div>
            )}

            <div className="modal-actions">
              <button
                type="button"
                className="btn-secondary"
                onClick={closeCancelModal}
                disabled={isCancelling}
              >
                Keep Appointment
              </button>
              <button
                type="button"
                className="btn-danger"
                onClick={handleConfirmCancel}
                disabled={isCancelling}
              >
                {isCancelling ? 'Cancelling...' : 'Yes, Cancel Appointment'}
              </button>
            </div>
          </div>
        </div>
      )}

      {activeVideoApptId && (
        <VideoRoomModal
          appointmentId={activeVideoApptId}
          onClose={() => setActiveVideoApptId(null)}
        />
      )}
    </div>
  );
}
