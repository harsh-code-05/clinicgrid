import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import api from '../api/axios';
import {
  requireDoctorLocation,
  requireDoctorLocationsList,
  requireDoctorManagementProfile,
  requireNoContentResponse,
  requirePracticeDistrictDirectory,
  requirePracticeDistrictUpdate,
} from '../api/responseValidation';
import { VERIFICATION_STATUS_META } from '../utils/doctorVerification';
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
} from '../utils/doctorPractice';
import { RequestSequencer, executeSequencedRequest } from '../utils/requestSequencer';
import './DoctorPracticePanel.css';

export default function DoctorPracticePanel({
  doctorProfile,
  onProfileUpdated,
  onOfferingsChanged,
}) {
  return (
    <DoctorPracticePanelContent
      key={doctorProfile?.id ?? 'none'}
      doctorProfile={doctorProfile}
      onProfileUpdated={onProfileUpdated}
      onOfferingsChanged={onOfferingsChanged}
    />
  );
}

function DoctorPracticePanelContent({
  doctorProfile,
  onProfileUpdated,
  onOfferingsChanged,
}) {
  const [localState, setLocalState] = useState(() => ({
    propRef: doctorProfile,
    snapshot: null,
    overrides: null,
  }));
  const isCurrentProp = localState.propRef === doctorProfile;
  const activeSnapshot = isCurrentProp ? localState.snapshot : null;
  const activeOverrides = isCurrentProp ? localState.overrides : null;
  const baseProfile = activeSnapshot ?? doctorProfile ?? null;
  const effectiveProfile = activeOverrides
    ? (baseProfile && (activeOverrides.id == null || activeOverrides.id === baseProfile.id)
      ? { ...baseProfile, ...activeOverrides }
      : activeOverrides)
    : baseProfile;
  const profileRef = useRef(effectiveProfile);
  const doctorProfileRef = useRef(doctorProfile);
  const prevPropRef = useRef(doctorProfile);
  const lastEmittedProfileRef = useRef(null);
  const doctorId = effectiveProfile?.id ?? null;

  useLayoutEffect(() => {
    doctorProfileRef.current = doctorProfile;
    const sameProp = localState.propRef === doctorProfile;
    const snap = sameProp ? localState.snapshot : null;
    const overrides = sameProp ? localState.overrides : null;
    const base = snap ?? doctorProfile ?? null;
    profileRef.current = overrides
      ? (base && (overrides.id == null || overrides.id === base.id) ? { ...base, ...overrides } : overrides)
      : base;
  }, [doctorProfile, localState]);

  const [profileLoadingState, setProfileLoadingState] = useState(() => ({
    loading: !doctorProfile,
    propRef: doctorProfile,
  }));
  const profileLoading = profileLoadingState.loading && profileLoadingState.propRef === doctorProfile;
  const [profileError, setProfileError] = useState('');
  const [profileNotice, setProfileNotice] = useState('');

  // State/district reference directory
  const [directory, setDirectory] = useState([]);
  const [directoryLoading, setDirectoryLoading] = useState(true);
  const [directoryError, setDirectoryError] = useState('');

  // Practice district & video fee drafts keyed by stable doctor ID so saving one does not clobber the other
  const doctorKey = doctorId != null ? String(doctorId) : '';
  const [districtDraft, setDistrictDraft] = useState(null);
  const activeDistrictDraft = districtDraft && districtDraft.doctorKey === doctorKey ? districtDraft : null;
  const practiceStateCode = activeDistrictDraft
    ? activeDistrictDraft.stateCode
    : (effectiveProfile?.practiceStateCode != null ? String(effectiveProfile.practiceStateCode) : '');
  const practiceDistrictCode = activeDistrictDraft
    ? activeDistrictDraft.districtCode
    : (effectiveProfile?.practiceDistrictCode != null ? String(effectiveProfile.practiceDistrictCode) : '');
  const [savingDistrict, setSavingDistrict] = useState(false);
  const [districtError, setDistrictError] = useState('');
  const [districtFieldErrors, setDistrictFieldErrors] = useState({});
  const [districtNotice, setDistrictNotice] = useState('');

  const [videoFeeDraft, setVideoFeeDraft] = useState(null);
  const activeVideoFeeDraft = videoFeeDraft && videoFeeDraft.doctorKey === doctorKey ? videoFeeDraft : null;
  const videoFeeInput = activeVideoFeeDraft
    ? activeVideoFeeDraft.value
    : toFeeInputString(effectiveProfile?.videoConsultationFee);
  const [savingVideoFee, setSavingVideoFee] = useState(false);
  const [videoFeeError, setVideoFeeError] = useState('');
  const [videoFeeNotice, setVideoFeeNotice] = useState('');

  // Clinic locations list state
  const [includeInactive, setIncludeInactive] = useState(false);
  const includeInactiveRef = useRef(includeInactive);
  useEffect(() => {
    includeInactiveRef.current = includeInactive;
  }, [includeInactive]);
  const [clinics, setClinics] = useState([]);
  const [clinicsLoading, setClinicsLoading] = useState(Boolean(doctorId));
  const [clinicsError, setClinicsError] = useState('');
  const [clinicNotice, setClinicNotice] = useState('');
  const [clinicActionError, setClinicActionError] = useState('');
  const [busyClinicId, setBusyClinicId] = useState(null);

  // Quick fee patch state
  const [quickFeeClinicId, setQuickFeeClinicId] = useState(null);
  const [quickFeeInput, setQuickFeeInput] = useState('');
  const [quickFeeError, setQuickFeeError] = useState('');
  const [savingQuickFee, setSavingQuickFee] = useState(false);

  // Create / Edit clinic modal state
  const [clinicModalMode, setClinicModalMode] = useState(null);
  const [editingClinic, setEditingClinic] = useState(null);
  const [clinicForm, setClinicForm] = useState(() => ({ ...EMPTY_CLINIC_FORM }));
  const [clinicFormErrors, setClinicFormErrors] = useState({});
  const [clinicFormSubmitError, setClinicFormSubmitError] = useState('');
  const [savingClinicForm, setSavingClinicForm] = useState(false);

  // View single clinic modal state
  const [viewingClinic, setViewingClinic] = useState(null);
  const [viewingClinicOpen, setViewingClinicOpen] = useState(false);
  const [viewingClinicLoading, setViewingClinicLoading] = useState(false);
  const [viewingClinicError, setViewingClinicError] = useState('');

  // Archive confirmation modal state
  const [archivingClinic, setArchivingClinic] = useState(null);
  const [archivingInProgress, setArchivingInProgress] = useState(false);
  const [archiveError, setArchiveError] = useState('');

  const mountedRef = useRef(true);
  const directorySeqRef = useRef(null);
  const clinicsSeqRef = useRef(null);
  const detailSeqRef = useRef(null);
  const profileSeqRef = useRef(null);
  const districtSubmittingRef = useRef(false);
  const videoFeeSubmittingRef = useRef(false);
  const clinicSubmittingRef = useRef(false);
  const clinicsGenerationRef = useRef(0);
  const profileGenerationRef = useRef(0);
  const activeClinicsRequestRef = useRef(null);
  const activeProfileRequestRef = useRef(null);

  const applyProfileSnapshot = useCallback((freshProfile, { syncInputs = true } = {}) => {
    profileRef.current = freshProfile;
    lastEmittedProfileRef.current = freshProfile;
    setLocalState({
      propRef: doctorProfileRef.current,
      snapshot: freshProfile,
      overrides: null,
    });
    if (syncInputs && freshProfile) {
      setDistrictDraft(null);
      setVideoFeeDraft(null);
    }
    onProfileUpdated?.(freshProfile);
  }, [onProfileUpdated]);

  const mergeOwnedProfileFields = useCallback((fields) => {
    const base = profileRef.current || doctorProfileRef.current || {};
    const merged = { ...base, ...fields };
    profileRef.current = merged;
    lastEmittedProfileRef.current = merged;
    onProfileUpdated?.(merged);
    if (!mountedRef.current) {
      return;
    }
    setLocalState((prev) => {
      const sameProp = prev.propRef === doctorProfileRef.current;
      return {
        propRef: doctorProfileRef.current,
        snapshot: sameProp ? prev.snapshot : null,
        overrides: { ...(sameProp && prev.overrides ? prev.overrides : {}), ...fields },
      };
    });
  }, [onProfileUpdated]);

  const cancelPendingProfileRefresh = useCallback(() => {
    profileSeqRef.current?.cancelActive();
    setProfileLoadingState({ loading: false, propRef: doctorProfileRef.current });
  }, []);

  const cancelPendingClinicsRefresh = useCallback(() => {
    clinicsSeqRef.current?.cancelActive();
    setClinicsLoading(false);
  }, []);

  const loadDirectory = useCallback(async () => {
    if (!directorySeqRef.current) {
      directorySeqRef.current = new RequestSequencer();
      directorySeqRef.current.mount();
    }
    return executeSequencedRequest(
      directorySeqRef.current,
      async (signal) => {
        const res = await api.get('/v2/discovery/districts', { signal });
        return requirePracticeDistrictDirectory(res);
      },
      {
        onStart: () => {
          if (!mountedRef.current) return;
          setDirectoryLoading(true);
          setDirectoryError('');
        },
        onSuccess: (data) => {
          if (!mountedRef.current) return;
          setDirectory(data);
          setDirectoryLoading(false);
        },
        onError: async (err) => {
          const parsed = await parsePracticeApiError(
            err,
            'Failed to load India state and LGD district reference data.',
          );
          if (!mountedRef.current) return;
          setDirectoryError(parsed.message);
          setDirectoryLoading(false);
        },
      },
    );
  }, []);

  const loadClinics = useCallback(async (showInactive = false, targetId = doctorId) => {
    if (!targetId) {
      return false;
    }
    clinicsGenerationRef.current += 1;
    if (!clinicsSeqRef.current) {
      clinicsSeqRef.current = new RequestSequencer();
      clinicsSeqRef.current.mount();
    }
    const promise = executeSequencedRequest(
      clinicsSeqRef.current,
      async (signal) => {
        const res = await api.get(`/doctors/${targetId}/locations`, {
          params: { includeInactive: Boolean(showInactive) },
          signal,
        });
        return requireDoctorLocationsList(res);
      },
      {
        onStart: () => {
          if (!mountedRef.current) return;
          setClinicsLoading(true);
          setClinicsError('');
        },
        onSuccess: (items) => {
          if (!mountedRef.current) return;
          setClinics(items);
          setClinicsLoading(false);
        },
        onError: async (err) => {
          const parsed = await parsePracticeApiError(
            err,
            'Failed to load your clinic locations.',
          );
          if (!mountedRef.current) return;
          setClinicsError(parsed.message);
          setClinicsLoading(false);
        },
      },
    ).finally(() => {
      if (activeClinicsRequestRef.current === promise) {
        activeClinicsRequestRef.current = null;
      }
    });
    activeClinicsRequestRef.current = promise;
    return promise;
  }, [doctorId]);

  const loadMyProfile = useCallback(async ({ announceSuccess = false } = {}) => {
    profileGenerationRef.current += 1;
    const requestProp = doctorProfileRef.current;
    if (!profileSeqRef.current) {
      profileSeqRef.current = new RequestSequencer();
      profileSeqRef.current.mount();
    }
    const promise = executeSequencedRequest(
      profileSeqRef.current,
      async (signal) => {
        const res = await api.get('/doctors/me', { signal });
        return requireDoctorManagementProfile(res);
      },
      {
        onStart: () => {
          if (!mountedRef.current || doctorProfileRef.current !== requestProp) return;
          setProfileLoadingState({ loading: true, propRef: requestProp });
          setProfileError('');
          if (announceSuccess) {
            setProfileNotice('');
          }
        },
        onSuccess: (fresh) => {
          if (!mountedRef.current || doctorProfileRef.current !== requestProp) return;
          applyProfileSnapshot(fresh, { syncInputs: true });
          setProfileLoadingState({ loading: false, propRef: requestProp });
          if (announceSuccess) {
            setProfileNotice('Practice profile refreshed from server.');
          }
        },
        onError: async (err) => {
          const parsed = await parsePracticeApiError(
            err,
            'Failed to refresh doctor practice profile.',
          );
          if (!mountedRef.current || doctorProfileRef.current !== requestProp) return;
          setProfileError(parsed.message);
          setProfileLoadingState({ loading: false, propRef: requestProp });
        },
      },
    ).finally(() => {
      if (activeProfileRequestRef.current === promise) {
        activeProfileRequestRef.current = null;
      }
    });
    activeProfileRequestRef.current = promise;
    return promise;
  }, [applyProfileSnapshot]);

  const hasInitialProfile = Boolean(doctorProfile);

  useLayoutEffect(() => {
    mountedRef.current = true;
    const dirSeq = new RequestSequencer();
    const detailSeq = new RequestSequencer();
    const profileSeq = new RequestSequencer();
    const clinicsSeq = new RequestSequencer();
    dirSeq.mount();
    detailSeq.mount();
    profileSeq.mount();
    clinicsSeq.mount();
    directorySeqRef.current = dirSeq;
    detailSeqRef.current = detailSeq;
    profileSeqRef.current = profileSeq;
    clinicsSeqRef.current = clinicsSeq;

    return () => {
      mountedRef.current = false;
      dirSeq.dispose();
      detailSeq.dispose();
      profileSeq.dispose();
      clinicsSeq.dispose();
    };
  }, []);

  useEffect(() => {
    loadDirectory();
  }, [loadDirectory]);

  useEffect(() => {
    if (!hasInitialProfile) {
      loadMyProfile();
    }
  }, [hasInitialProfile, loadMyProfile]);

  useEffect(() => {
    if (doctorId) {
      loadClinics(includeInactiveRef.current, doctorId);
    }
  }, [doctorId, loadClinics]);

  useLayoutEffect(() => {
    if (doctorProfile !== prevPropRef.current) {
      prevPropRef.current = doctorProfile;
      if (doctorProfile && doctorProfile !== lastEmittedProfileRef.current) {
        profileSeqRef.current?.cancelActive();
      }
    }
  }, [doctorProfile]);

  const districtEligibility = canEditPracticeDistrict(effectiveProfile);
  const offeringsAllowed = canManagePracticeOfferings(effectiveProfile);

  const selectedPracticeState = findStateOptionByCode(directory, practiceStateCode);
  const availablePracticeDistricts = selectedPracticeState?.districts ?? [];
  const clinicStateDistricts = findDistrictsForStateName(directory, clinicForm.state);
  const hasDirectoryStates = directory.length > 0;
  const clinicStateIsInDirectory = Boolean(
    clinicForm.state && directory.some((st) => st.name === clinicForm.state),
  );

  const verificationMeta = VERIFICATION_STATUS_META[effectiveProfile?.verificationStatus] || {
    label: effectiveProfile?.verificationStatus || 'Unknown',
    className: 'status-unverified',
  };
  const applicationMeta = getApplicationStatusMeta(effectiveProfile?.applicationStatus);

  const activeClinicsCount = clinics.filter((clinic) => clinic.active).length;
  const isVideoOnlyActive = activeClinicsCount === 0
    && effectiveProfile?.videoConsultationFee != null
    && Number(effectiveProfile.videoConsultationFee) >= 0;

  const handlePracticeStateChange = (event) => {
    setDistrictDraft({
      doctorKey,
      stateCode: event.target.value,
      districtCode: '',
    });
    setDistrictError('');
    setDistrictNotice('');
    setDistrictFieldErrors((prev) => ({ ...prev, practiceStateCode: '', practiceDistrictCode: '' }));
  };

  const handlePracticeDistrictChange = (event) => {
    setDistrictDraft({
      doctorKey,
      stateCode: practiceStateCode,
      districtCode: event.target.value,
    });
    setDistrictError('');
    setDistrictNotice('');
    setDistrictFieldErrors((prev) => ({ ...prev, practiceDistrictCode: '' }));
  };

  const handleSavePracticeDistrict = async (event) => {
    event.preventDefault();
    if (!doctorId || !districtEligibility.allowed || districtSubmittingRef.current) {
      return;
    }

    setDistrictError('');
    setDistrictNotice('');
    const clientErrors = validatePracticeDistrictCompleteness(practiceStateCode, practiceDistrictCode);
    if (Object.keys(clientErrors).length > 0) {
      setDistrictFieldErrors(clientErrors);
      return;
    }
    setDistrictFieldErrors({});

    districtSubmittingRef.current = true;
    cancelPendingProfileRefresh();
    const profileGenAtStart = profileGenerationRef.current;
    setSavingDistrict(true);
    try {
      const res = await api.put(`/doctors/${doctorId}/practice-district`, {
        practiceStateCode: Number(practiceStateCode),
        practiceDistrictCode: Number(practiceDistrictCode),
      });
      const updatedDistrict = requirePracticeDistrictUpdate(res);
      if (mountedRef.current && profileGenerationRef.current !== profileGenAtStart && activeProfileRequestRef.current) {
        await activeProfileRequestRef.current.catch(() => {});
      }
      mergeOwnedProfileFields({
        practiceStateCode: updatedDistrict.practiceStateCode,
        practiceStateName: updatedDistrict.practiceStateName,
        practiceDistrictCode: updatedDistrict.practiceDistrictCode,
        practiceDistrictName: updatedDistrict.practiceDistrictName,
      });
      onOfferingsChanged?.();
      if (!mountedRef.current) return;
      setDistrictDraft(null);
      setDistrictNotice(
        `Registered practice district updated to ${updatedDistrict.practiceDistrictName}, ${updatedDistrict.practiceStateName}.`,
      );
    } catch (err) {
      const parsed = await parsePracticeApiError(err, 'Failed to update practice district.');
      if (!mountedRef.current) return;
      setDistrictError(parsed.message);
      if (Object.keys(parsed.fieldErrors).length > 0) {
        setDistrictFieldErrors(parsed.fieldErrors);
      }
    } finally {
      districtSubmittingRef.current = false;
      if (mountedRef.current) {
        setSavingDistrict(false);
      }
    }
  };

  const handleSaveVideoFee = async (event) => {
    event.preventDefault();
    if (!doctorId || !offeringsAllowed || videoFeeSubmittingRef.current) {
      return;
    }

    setVideoFeeError('');
    setVideoFeeNotice('');
    const clientErr = validateVideoFeeCompleteness(videoFeeInput);
    if (clientErr) {
      setVideoFeeError(clientErr);
      return;
    }

    const numericFee = Number(videoFeeInput.trim());
    videoFeeSubmittingRef.current = true;
    cancelPendingProfileRefresh();
    const profileGenAtStart = profileGenerationRef.current;
    setSavingVideoFee(true);
    try {
      const res = await api.put(`/doctors/${doctorId}/video-fee`, { fee: numericFee });
      requireNoContentResponse(res);
      if (mountedRef.current && profileGenerationRef.current !== profileGenAtStart && activeProfileRequestRef.current) {
        await activeProfileRequestRef.current.catch(() => {});
      }
      mergeOwnedProfileFields({
        videoConsultationFee: numericFee,
      });
      onOfferingsChanged?.();
      if (!mountedRef.current) return;
      setVideoFeeDraft(null);
      setVideoFeeNotice(`Video consultation fee saved as ${formatFeeInr(numericFee)}.`);
    } catch (err) {
      const parsed = await parsePracticeApiError(err, 'Failed to save video consultation fee.');
      if (!mountedRef.current) return;
      setVideoFeeError(parsed.fieldErrors.fee || parsed.message);
    } finally {
      videoFeeSubmittingRef.current = false;
      if (mountedRef.current) {
        setSavingVideoFee(false);
      }
    }
  };

  const handleToggleIncludeInactive = (event) => {
    const nextValue = Boolean(event.target.checked);
    includeInactiveRef.current = nextValue;
    setIncludeInactive(nextValue);
    setClinicActionError('');
    setClinicNotice('');
    loadClinics(nextValue, doctorId);
  };

  const openCreateClinicModal = () => {
    setClinicModalMode('create');
    setEditingClinic(null);
    setClinicForm({ ...EMPTY_CLINIC_FORM });
    setClinicFormErrors({});
    setClinicFormSubmitError('');
  };

  const openEditClinicModal = (clinic) => {
    setClinicModalMode('edit');
    setEditingClinic(clinic);
    setClinicForm(clinicToFormValues(clinic));
    setClinicFormErrors({});
    setClinicFormSubmitError('');
  };

  const closeClinicModal = () => {
    if (savingClinicForm) return;
    setClinicModalMode(null);
    setEditingClinic(null);
    setClinicFormErrors({});
    setClinicFormSubmitError('');
  };

  const handleApplyRegisteredPracticeLocation = () => {
    if (!effectiveProfile?.practiceStateName) return;
    setClinicForm((prev) => ({
      ...prev,
      state: effectiveProfile.practiceStateName,
      lgdDistrictCode:
        effectiveProfile.practiceDistrictCode != null
          ? String(effectiveProfile.practiceDistrictCode)
          : '',
    }));
    setClinicFormErrors((prev) => ({ ...prev, state: '', lgdDistrictCode: '' }));
  };

  const handleClinicFieldChange = (field, value) => {
    setClinicForm((prev) => {
      if (field === 'state' || field === 'city' || field === 'postalCode') {
        if (prev[field] !== value) {
          return { ...prev, [field]: value, lgdDistrictCode: '' };
        }
      }
      return { ...prev, [field]: value };
    });
    setClinicFormErrors((prev) => ({ ...prev, [field]: '' }));
    setClinicFormSubmitError('');
  };

  const handleSubmitClinicForm = async (event) => {
    event.preventDefault();
    if (!doctorId || !offeringsAllowed || clinicSubmittingRef.current || busyClinicId != null) {
      return;
    }

    const clientErrors = validateClinicFormCompleteness(clinicForm);
    if (Object.keys(clientErrors).length > 0) {
      setClinicFormErrors(clientErrors);
      setClinicFormSubmitError('Please fill in all required clinic fields before saving.');
      return;
    }

    setClinicFormErrors({});
    setClinicFormSubmitError('');

    if (clinicModalMode === 'edit' && editingClinic) {
      const patchPayload = buildClinicPatchPayload(editingClinic, clinicForm);
      if (Object.keys(patchPayload).length === 0) {
        setClinicNotice(`No changes to save for "${editingClinic.clinicName}".`);
        setClinicModalMode(null);
        setEditingClinic(null);
        setClinicActionError('');
        return;
      }
      clinicSubmittingRef.current = true;
      setSavingClinicForm(true);
      try {
        const res = await api.patch(`/doctors/${doctorId}/locations/${editingClinic.id}`, patchPayload);
        const updated = requireDoctorLocation(res, 200);
        onOfferingsChanged?.();
        if (!mountedRef.current) return;
        setClinicNotice(`Clinic "${updated.clinicName}" updated.`);
        setClinicModalMode(null);
        setEditingClinic(null);
        setClinicActionError('');
        await loadClinics(includeInactiveRef.current, doctorId);
      } catch (err) {
        const parsed = await parsePracticeApiError(err, 'Failed to save clinic details.');
        if (!mountedRef.current) return;
        if (Object.keys(parsed.fieldErrors).length > 0) {
          setClinicFormErrors(parsed.fieldErrors);
        }
        setClinicFormSubmitError(parsed.message);
      } finally {
        clinicSubmittingRef.current = false;
        if (mountedRef.current) {
          setSavingClinicForm(false);
        }
      }
      return;
    }

    clinicSubmittingRef.current = true;
    setSavingClinicForm(true);

    try {
      const payload = buildClinicRequestPayload(clinicForm);
      const res = await api.post(`/doctors/${doctorId}/locations`, payload);
      requireDoctorLocation(res, 201);
      onOfferingsChanged?.();
      if (!mountedRef.current) return;
      setClinicNotice(`Clinic "${payload.clinicName}" added.`);
      setClinicModalMode(null);
      setEditingClinic(null);
      setClinicActionError('');
      await loadClinics(includeInactiveRef.current, doctorId);
    } catch (err) {
      const parsed = await parsePracticeApiError(err, 'Failed to save clinic details.');
      if (!mountedRef.current) return;
      if (Object.keys(parsed.fieldErrors).length > 0) {
        setClinicFormErrors(parsed.fieldErrors);
      }
      setClinicFormSubmitError(parsed.message);
    } finally {
      clinicSubmittingRef.current = false;
      if (mountedRef.current) {
        setSavingClinicForm(false);
      }
    }
  };

  const handleViewClinic = async (clinicId) => {
    if (!doctorId) return;
    if (!detailSeqRef.current) {
      detailSeqRef.current = new RequestSequencer();
      detailSeqRef.current.mount();
    }
    setViewingClinicOpen(true);
    setViewingClinic(null);
    setViewingClinicError('');

    await executeSequencedRequest(
      detailSeqRef.current,
      async (signal) => {
        const res = await api.get(`/doctors/${doctorId}/locations/${clinicId}`, { signal });
        return requireDoctorLocation(res, 200);
      },
      {
        onStart: () => {
          if (!mountedRef.current) return;
          setViewingClinicLoading(true);
          setViewingClinicError('');
        },
        onSuccess: (detail) => {
          if (!mountedRef.current) return;
          setViewingClinic(detail);
          setViewingClinicLoading(false);
        },
        onError: async (err) => {
          const parsed = await parsePracticeApiError(err, 'Failed to load clinic details.');
          if (!mountedRef.current) return;
          setViewingClinicError(parsed.message);
          setViewingClinicLoading(false);
        },
      },
    );
  };

  const handleToggleClinicActive = async (clinic) => {
    if (!doctorId || !offeringsAllowed || busyClinicId != null) return;
    const nextActive = !clinic.active;
    setBusyClinicId(clinic.id);
    setClinicActionError('');
    setClinicNotice('');

    try {
      const res = await api.patch(`/doctors/${doctorId}/locations/${clinic.id}`, {
        active: nextActive,
      });
      requireDoctorLocation(res, 200);
      onOfferingsChanged?.();
      if (!mountedRef.current) return;
      setClinicNotice(
        nextActive
          ? `Clinic "${clinic.clinicName}" activated.`
          : includeInactiveRef.current
            ? `Clinic "${clinic.clinicName}" deactivated.`
            : `Clinic "${clinic.clinicName}" deactivated. Enable "Include inactive clinics" to view or reactivate it.`,
      );
      await loadClinics(includeInactiveRef.current, doctorId);
    } catch (err) {
      const parsed = await parsePracticeApiError(
        err,
        `Failed to ${nextActive ? 'activate' : 'deactivate'} clinic.`,
      );
      if (!mountedRef.current) return;
      setClinicActionError(parsed.message);
    } finally {
      if (mountedRef.current) {
        setBusyClinicId(null);
      }
    }
  };

  const openQuickFeeEditor = (clinic) => {
    setQuickFeeClinicId(clinic.id);
    setQuickFeeInput(toFeeInputString(clinic.inClinicFee));
    setQuickFeeError('');
  };

  const handleSaveQuickFee = async (clinic) => {
    if (!doctorId || !offeringsAllowed || savingQuickFee || busyClinicId != null) return;
    const clientErr = validateVideoFeeCompleteness(quickFeeInput);
    if (clientErr) {
      setQuickFeeError(clientErr.replace('video', 'in-clinic').replace('Video', 'In-clinic'));
      return;
    }

    const nextFee = Number(quickFeeInput.trim());
    setSavingQuickFee(true);
    setBusyClinicId(clinic.id);
    cancelPendingClinicsRefresh();
    const clinicsGenAtStart = clinicsGenerationRef.current;
    setQuickFeeError('');
    setClinicActionError('');
    setClinicNotice('');

    try {
      const res = await api.patch(`/doctors/${doctorId}/locations/${clinic.id}`, {
        inClinicFee: nextFee,
      });
      const updated = requireDoctorLocation(res, 200);
      onOfferingsChanged?.();
      if (!mountedRef.current) return;
      if (clinicsGenerationRef.current !== clinicsGenAtStart && activeClinicsRequestRef.current) {
        await activeClinicsRequestRef.current.catch(() => {});
        if (!mountedRef.current) return;
      }
      setClinics((prev) => prev.map((item) => (
        item.id === updated.id
          ? { ...item, inClinicFee: updated.inClinicFee }
          : item
      )));
      setQuickFeeClinicId(null);
      setClinicNotice(
        `In-clinic consultation fee for "${updated.clinicName}" updated to ${formatFeeInr(updated.inClinicFee)}.`,
      );
    } catch (err) {
      const parsed = await parsePracticeApiError(err, 'Failed to update in-clinic fee.');
      if (!mountedRef.current) return;
      setQuickFeeError(parsed.fieldErrors.inClinicFee || parsed.message);
    } finally {
      if (mountedRef.current) {
        setSavingQuickFee(false);
        setBusyClinicId(null);
      }
    }
  };

  const handleConfirmArchive = async () => {
    if (!doctorId || !offeringsAllowed || !archivingClinic || archivingInProgress || busyClinicId != null) return;
    setArchivingInProgress(true);
    setBusyClinicId(archivingClinic.id);
    setArchiveError('');
    setClinicActionError('');
    setClinicNotice('');

    try {
      const res = await api.delete(`/doctors/${doctorId}/locations/${archivingClinic.id}`);
      requireNoContentResponse(res);
      onOfferingsChanged?.();
      if (!mountedRef.current) return;
      const archivedName = archivingClinic.clinicName;
      setArchivingClinic(null);
      setClinicNotice(`Clinic "${archivedName}" has been archived and its future clinic offers were retired.`);
      await loadClinics(includeInactiveRef.current, doctorId);
    } catch (err) {
      const parsed = await parsePracticeApiError(err, 'Failed to archive clinic.');
      if (!mountedRef.current) return;
      setArchiveError(parsed.message);
    } finally {
      if (mountedRef.current) {
        setArchivingInProgress(false);
        setBusyClinicId(null);
      }
    }
  };

  if (profileLoading && !effectiveProfile) {
    return (
      <section className="practice-panel" aria-label="Practice Location and Fee Management">
        <div className="practice-card">
          <div className="loading-state">Loading doctor practice profile...</div>
        </div>
      </section>
    );
  }

  if (!effectiveProfile) {
    return (
      <section className="practice-panel" aria-label="Practice Location and Fee Management">
        <div className="practice-card">
          <div className="dashboard-alert alert-error" role="alert">
            <span>{profileError || 'Doctor practice profile could not be loaded.'}</span>
            <button type="button" className="btn-secondary" onClick={() => loadMyProfile({ announceSuccess: true })}>
              Retry
            </button>
          </div>
        </div>
      </section>
    );
  }

  return (
    <section className="practice-panel" aria-label="Practice Location and Fee Management">
      {/* Section 1: Doctor Practice Profile Overview */}
      <div className="practice-card">
        <div className="practice-card-header">
          <div>
            <h2>Practice Profile &amp; Status</h2>
            <p className="practice-subtitle">
              Manage your registered practice district, consultation fees, and clinic locations.
            </p>
          </div>
          <div className="practice-status-pills">
            <span className={`status-pill ${verificationMeta.className}`}>
              {verificationMeta.label}
            </span>
            <span className={`status-pill ${applicationMeta.className}`}>
              {applicationMeta.label}
            </span>
            <button
              type="button"
              className="btn-secondary"
              disabled={profileLoading}
              onClick={() => loadMyProfile({ announceSuccess: true })}
            >
              {profileLoading ? 'Refreshing...' : 'Refresh Profile'}
            </button>
          </div>
        </div>

        {profileError && (
          <div className="dashboard-alert alert-error" role="alert">
            {profileError}
          </div>
        )}
        {profileNotice && (
          <div className="dashboard-alert alert-success" role="status">
            {profileNotice}
          </div>
        )}

        {effectiveProfile.applicationStatus === 'REJECTED' && (
          <div className="dashboard-alert alert-error" role="alert">
            {applicationMeta.description}
          </div>
        )}

        <div className="practice-meta-grid">
          <div className="practice-meta-item">
            <span className="practice-meta-label">Doctor</span>
            <span className="practice-meta-value">
              Dr. {effectiveProfile.firstName} {effectiveProfile.lastName}
            </span>
            <span className="practice-mono">{effectiveProfile.specialization?.name || 'General Practice'}</span>
          </div>
          <div className="practice-meta-item">
            <span className="practice-meta-label">Verification &amp; Application</span>
            <span className="practice-meta-value">
              {effectiveProfile.verificationStatus || 'UNVERIFIED'} / {effectiveProfile.applicationStatus || 'NO APPLICATION'}
            </span>
          </div>
          <div className="practice-meta-item">
            <span className="practice-meta-label">Registered Practice District</span>
            <span className="practice-meta-value">
              {effectiveProfile.practiceDistrictName && effectiveProfile.practiceStateName
                ? `${effectiveProfile.practiceDistrictName}, ${effectiveProfile.practiceStateName}`
                : 'Not assigned'}
            </span>
            {effectiveProfile.practiceDistrictCode != null && (
              <span className="practice-mono">LGD #{effectiveProfile.practiceDistrictCode}</span>
            )}
          </div>
          <div className="practice-meta-item">
            <span className="practice-meta-label">Video Consultation Fee</span>
            <span className="practice-meta-value">{formatFeeInr(effectiveProfile.videoConsultationFee)}</span>
            {isVideoOnlyActive && (
              <span className="practice-mono">Video-only mode active</span>
            )}
          </div>
        </div>
      </div>

      {/* Section 2 & 3: Registered Practice District + Video Consultation Fee */}
      <div className="practice-split-grid">
        {/* Practice District Editor */}
        <div className="practice-card">
          <div className="practice-card-header">
            <div>
              <h3>Registered Practice State &amp; District</h3>
              <p className="practice-subtitle">
                Used as your default registered practice district in LGD discovery.
              </p>
            </div>
          </div>

          {!districtEligibility.allowed && (
            <div
              className={`dashboard-alert ${
                districtEligibility.code === 'REJECTED_APPLICATION' ? 'alert-error' : 'alert-info'
              }`}
              role="status"
            >
              {districtEligibility.reason}
            </div>
          )}

          {directoryLoading && (
            <div className="loading-state">Loading Indian states and LGD districts...</div>
          )}

          {directoryError && (
            <div className="dashboard-alert alert-error" role="alert">
              <div style={{ flex: 1 }}>{directoryError}</div>
              <button type="button" className="btn-secondary" onClick={loadDirectory}>
                Retry Directory
              </button>
            </div>
          )}

          {districtError && (
            <div className="dashboard-alert alert-error" role="alert">
              {districtError}
            </div>
          )}
          {districtNotice && (
            <div className="dashboard-alert alert-success" role="status">
              {districtNotice}
            </div>
          )}

          <form onSubmit={handleSavePracticeDistrict} noValidate>
            <div className="practice-form-grid">
              <div className="practice-field">
                <label htmlFor="practice-state-select">Practice State / UT *</label>
                <select
                  id="practice-state-select"
                  className="practice-input"
                  value={practiceStateCode}
                  onChange={handlePracticeStateChange}
                  disabled={!districtEligibility.allowed || savingDistrict || !hasDirectoryStates}
                >
                  <option value="">
                    {directoryLoading ? 'Loading states...' : 'Select State / UT'}
                  </option>
                  {directory.map((state) => (
                    <option key={state.code} value={String(state.code)}>
                      {state.name}
                    </option>
                  ))}
                </select>
                {districtFieldErrors.practiceStateCode && (
                  <span className="practice-field-error">{districtFieldErrors.practiceStateCode}</span>
                )}
              </div>

              <div className="practice-field">
                <label htmlFor="practice-district-select">Practice District *</label>
                <select
                  id="practice-district-select"
                  className="practice-input"
                  value={practiceDistrictCode}
                  onChange={handlePracticeDistrictChange}
                  disabled={
                    !districtEligibility.allowed
                    || savingDistrict
                    || !practiceStateCode
                    || availablePracticeDistricts.length === 0
                  }
                >
                  <option value="">Select District</option>
                  {availablePracticeDistricts.map((district) => (
                    <option key={district.code} value={String(district.code)}>
                      {district.name}
                    </option>
                  ))}
                </select>
                {districtFieldErrors.practiceDistrictCode && (
                  <span className="practice-field-error">{districtFieldErrors.practiceDistrictCode}</span>
                )}
              </div>

              <div className="practice-field-full practice-form-actions">
                <button
                  type="submit"
                  className="btn-primary"
                  disabled={!districtEligibility.allowed || savingDistrict || directoryLoading || !hasDirectoryStates}
                >
                  {savingDistrict ? 'Saving District...' : 'Save Practice District'}
                </button>
              </div>
            </div>
          </form>
        </div>

        {/* Video Consultation Fee Editor (supports video-only doctors) */}
        <div className="practice-card">
          <div className="practice-card-header">
            <div>
              <h3>Video Consultation Fee</h3>
              <p className="practice-subtitle">
                Configure online video consultation pricing. Physical clinics are not required for video-only practice.
              </p>
            </div>
          </div>

          {isVideoOnlyActive && (
            <div className="dashboard-alert alert-info" role="status">
              You currently have no active physical clinics. Your video consultation fee ({formatFeeInr(effectiveProfile.videoConsultationFee)}) enables video-only consultations.
            </div>
          )}

          {videoFeeError && (
            <div className="dashboard-alert alert-error" role="alert">
              {videoFeeError}
            </div>
          )}
          {videoFeeNotice && (
            <div className="dashboard-alert alert-success" role="status">
              {videoFeeNotice}
            </div>
          )}

          <form onSubmit={handleSaveVideoFee} noValidate>
            <div className="practice-form-grid">
              <div className="practice-field practice-field-full">
                <label htmlFor="video-consultation-fee-input">Video Fee (INR) *</label>
                <input
                  id="video-consultation-fee-input"
                  type="number"
                  min="0"
                  step="0.01"
                  className="practice-input"
                  placeholder="e.g. 500 or 0 for free video consults"
                  value={videoFeeInput}
                  onChange={(e) => {
                    setVideoFeeDraft({ doctorKey, value: e.target.value });
                    setVideoFeeError('');
                    setVideoFeeNotice('');
                  }}
                  disabled={!offeringsAllowed || savingVideoFee}
                />
              </div>

              <div className="practice-field-full practice-form-actions">
                <button
                  type="submit"
                  className="btn-primary"
                  disabled={!offeringsAllowed || savingVideoFee}
                >
                  {savingVideoFee ? 'Saving Video Fee...' : 'Save Video Fee'}
                </button>
              </div>
            </div>
          </form>
        </div>
      </div>

      {/* Section 4: Clinic Locations & In-Clinic Fees */}
      <div className="practice-card">
        <div className="practice-card-header">
          <div>
            <h3>Clinic Locations &amp; In-Clinic Fees</h3>
            <p className="practice-subtitle">
              Add and manage your physical clinic addresses, status, LGD district tagging, and in-clinic fees.
            </p>
          </div>
          <div className="practice-toolbar">
            <label className="practice-checkbox-label" htmlFor="include-inactive-clinics">
              <input
                id="include-inactive-clinics"
                type="checkbox"
                checked={includeInactive}
                onChange={handleToggleIncludeInactive}
                disabled={clinicsLoading}
              />
              <span>Include inactive clinics</span>
            </label>
            <button
              type="button"
              className="btn-secondary"
              disabled={clinicsLoading}
              onClick={() => loadClinics(includeInactive, doctorId)}
            >
              {clinicsLoading ? 'Loading...' : 'Refresh Clinics'}
            </button>
            <button
              type="button"
              className="btn-primary"
              disabled={!offeringsAllowed}
              onClick={openCreateClinicModal}
            >
              + Add Clinic
            </button>
          </div>
        </div>

        {clinicActionError && (
          <div className="dashboard-alert alert-error" role="alert">
            {clinicActionError}
          </div>
        )}
        {clinicNotice && (
          <div className="dashboard-alert alert-success" role="status">
            {clinicNotice}
          </div>
        )}

        {clinicsLoading ? (
          <div className="loading-state">Loading clinic locations...</div>
        ) : clinicsError ? (
          <div className="dashboard-alert alert-error" role="alert">
            <div style={{ flex: 1 }}>{clinicsError}</div>
            <button type="button" className="btn-secondary" onClick={() => loadClinics(includeInactive, doctorId)}>
              Retry
            </button>
          </div>
        ) : clinics.length === 0 ? (
          <div className="practice-empty-box">
            <strong>
              {includeInactive ? 'No clinic locations added yet.' : 'No active clinic locations found.'}
            </strong>
            <span>
              Physical clinics are optional if you offer video-only consultations. You can add a clinic at any time or toggle "Include inactive clinics".
            </span>
          </div>
        ) : (
          <div className="practice-clinics-list">
            {clinics.map((clinic) => {
              const lgdInfo = clinic.lgdDistrictCode != null
                ? findDistrictByCode(directory, clinic.lgdDistrictCode)
                : null;
              const isBusy = busyClinicId === clinic.id;
              const anyClinicBusy = busyClinicId != null;
              const isQuickFeeOpen = quickFeeClinicId === clinic.id;

              return (
                <article
                  key={clinic.id}
                  className={`clinic-item-card ${!clinic.active ? 'clinic-item-inactive' : ''}`}
                >
                  <div className="clinic-item-header">
                    <div className="clinic-item-title-row">
                      <h4>{clinic.clinicName}</h4>
                      <span className={`status-pill ${clinic.active ? 'status-verified' : 'status-unverified'}`}>
                        {clinic.active ? 'Active' : 'Inactive'}
                      </span>
                    </div>
                    <span className="clinic-fee-badge">
                      In-Clinic: {formatFeeInr(clinic.inClinicFee)}
                    </span>
                  </div>

                  <div className="clinic-item-details">
                    <div>
                      {clinic.addressLine1}
                      {clinic.addressLine2 ? `, ${clinic.addressLine2}` : ''}
                    </div>
                    <div>
                      {clinic.locality}, {clinic.city}, {clinic.state} — {clinic.postalCode}
                    </div>
                    <div>
                      Phone: {clinic.contactPhone}
                      {clinic.lgdDistrictCode != null && (
                        <>
                          {' · '}
                          {lgdInfo
                            ? `District: ${lgdInfo.districtName} (LGD #${clinic.lgdDistrictCode})`
                            : `LGD District #${clinic.lgdDistrictCode}`}
                        </>
                      )}
                    </div>
                  </div>

                  {isQuickFeeOpen && (
                    <div className="clinic-quick-fee-row">
                      <div className="practice-field" style={{ minWidth: '180px' }}>
                        <label htmlFor={`quick-fee-${clinic.id}`}>New In-Clinic Fee (INR)</label>
                        <input
                          id={`quick-fee-${clinic.id}`}
                          type="number"
                          min="0"
                          step="0.01"
                          className="practice-input"
                          value={quickFeeInput}
                          onChange={(e) => {
                            setQuickFeeInput(e.target.value);
                            setQuickFeeError('');
                          }}
                          disabled={savingQuickFee}
                        />
                        {quickFeeError && (
                          <span className="practice-field-error">{quickFeeError}</span>
                        )}
                      </div>
                      <button
                        type="button"
                        className="btn-primary"
                        disabled={savingQuickFee}
                        onClick={() => handleSaveQuickFee(clinic)}
                      >
                        {savingQuickFee ? 'Saving...' : 'Save Fee'}
                      </button>
                      <button
                        type="button"
                        className="btn-secondary"
                        disabled={savingQuickFee}
                        onClick={() => {
                          setQuickFeeClinicId(null);
                          setQuickFeeError('');
                        }}
                      >
                        Cancel
                      </button>
                    </div>
                  )}

                  <div className="clinic-item-actions">
                    <button
                      type="button"
                      className="btn-secondary"
                      disabled={isBusy}
                      onClick={() => handleViewClinic(clinic.id)}
                    >
                      View Details
                    </button>
                    <button
                      type="button"
                      className="btn-secondary"
                      disabled={!offeringsAllowed || anyClinicBusy}
                      onClick={() => openEditClinicModal(clinic)}
                    >
                      Edit Clinic
                    </button>
                    <button
                      type="button"
                      className="btn-secondary"
                      disabled={!offeringsAllowed || anyClinicBusy}
                      onClick={() => openQuickFeeEditor(clinic)}
                    >
                      Update Fee
                    </button>
                    <button
                      type="button"
                      className="btn-secondary"
                      disabled={!offeringsAllowed || anyClinicBusy}
                      onClick={() => handleToggleClinicActive(clinic)}
                    >
                      {isBusy ? 'Updating...' : clinic.active ? 'Deactivate' : 'Activate'}
                    </button>
                    <button
                      type="button"
                      className="practice-btn-danger"
                      disabled={!offeringsAllowed || anyClinicBusy}
                      onClick={() => {
                        setArchivingClinic(clinic);
                        setArchiveError('');
                      }}
                    >
                      Archive
                    </button>
                  </div>
                </article>
              );
            })}
          </div>
        )}
      </div>

      {/* Add / Edit Clinic Modal */}
      {clinicModalMode && (
        <div
          className="modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-labelledby="clinic-form-modal-title"
        >
          <div className="modal-dialog practice-modal-dialog">
            <div className="practice-card-header" style={{ marginBottom: '12px' }}>
              <h3 id="clinic-form-modal-title">
                {clinicModalMode === 'edit' ? 'Edit Clinic Location' : 'Add Clinic Location'}
              </h3>
              {effectiveProfile.practiceStateName && (
                <button
                  type="button"
                  className="btn-secondary"
                  onClick={handleApplyRegisteredPracticeLocation}
                  disabled={savingClinicForm}
                >
                  Use Registered State/District
                </button>
              )}
            </div>

            {clinicFormSubmitError && (
              <div className="dashboard-alert alert-error" role="alert">
                {clinicFormSubmitError}
              </div>
            )}

            <form onSubmit={handleSubmitClinicForm} noValidate>
              <div className="practice-form-grid">
                <div className="practice-field practice-field-full">
                  <label htmlFor="clinic-name-input">Clinic Name *</label>
                  <input
                    id="clinic-name-input"
                    type="text"
                    className="practice-input"
                    value={clinicForm.clinicName}
                    onChange={(e) => handleClinicFieldChange('clinicName', e.target.value)}
                    disabled={savingClinicForm}
                    placeholder="e.g. City Care Heart Clinic"
                  />
                  {clinicFormErrors.clinicName && (
                    <span className="practice-field-error">{clinicFormErrors.clinicName}</span>
                  )}
                </div>

                <div className="practice-field practice-field-full">
                  <label htmlFor="clinic-address1-input">Address Line 1 *</label>
                  <input
                    id="clinic-address1-input"
                    type="text"
                    className="practice-input"
                    value={clinicForm.addressLine1}
                    onChange={(e) => handleClinicFieldChange('addressLine1', e.target.value)}
                    disabled={savingClinicForm}
                    placeholder="e.g. 201 Sunshine Plaza, MG Road"
                  />
                  {clinicFormErrors.addressLine1 && (
                    <span className="practice-field-error">{clinicFormErrors.addressLine1}</span>
                  )}
                </div>

                <div className="practice-field practice-field-full">
                  <label htmlFor="clinic-address2-input">Address Line 2 (Optional)</label>
                  <input
                    id="clinic-address2-input"
                    type="text"
                    className="practice-input"
                    value={clinicForm.addressLine2}
                    onChange={(e) => handleClinicFieldChange('addressLine2', e.target.value)}
                    disabled={savingClinicForm}
                    placeholder="Floor, landmark, suite number"
                  />
                  {clinicFormErrors.addressLine2 && (
                    <span className="practice-field-error">{clinicFormErrors.addressLine2}</span>
                  )}
                </div>

                <div className="practice-field">
                  <label htmlFor="clinic-locality-input">Locality *</label>
                  <input
                    id="clinic-locality-input"
                    type="text"
                    className="practice-input"
                    value={clinicForm.locality}
                    onChange={(e) => handleClinicFieldChange('locality', e.target.value)}
                    disabled={savingClinicForm}
                    placeholder="e.g. Baner"
                  />
                  {clinicFormErrors.locality && (
                    <span className="practice-field-error">{clinicFormErrors.locality}</span>
                  )}
                </div>

                <div className="practice-field">
                  <label htmlFor="clinic-city-input">City *</label>
                  <input
                    id="clinic-city-input"
                    type="text"
                    className="practice-input"
                    value={clinicForm.city}
                    onChange={(e) => handleClinicFieldChange('city', e.target.value)}
                    disabled={savingClinicForm}
                    placeholder="e.g. Pune"
                  />
                  {clinicFormErrors.city && (
                    <span className="practice-field-error">{clinicFormErrors.city}</span>
                  )}
                </div>

                <div className="practice-field">
                  <label htmlFor="clinic-state-input">State / Union Territory *</label>
                  {hasDirectoryStates ? (
                    <select
                      id="clinic-state-input"
                      className="practice-input"
                      value={clinicForm.state}
                      onChange={(e) => handleClinicFieldChange('state', e.target.value)}
                      disabled={savingClinicForm}
                    >
                      <option value="">Select State / UT</option>
                      {clinicForm.state && !clinicStateIsInDirectory && (
                        <option value={clinicForm.state}>{clinicForm.state}</option>
                      )}
                      {directory.map((state) => (
                        <option key={state.code} value={state.name}>
                          {state.name}
                        </option>
                      ))}
                    </select>
                  ) : (
                    <input
                      id="clinic-state-input"
                      type="text"
                      className="practice-input"
                      value={clinicForm.state}
                      onChange={(e) => handleClinicFieldChange('state', e.target.value)}
                      disabled={savingClinicForm}
                      placeholder="e.g. Maharashtra"
                    />
                  )}
                  {clinicFormErrors.state && (
                    <span className="practice-field-error">{clinicFormErrors.state}</span>
                  )}
                </div>

                <div className="practice-field">
                  <label htmlFor="clinic-lgd-district-input">LGD District (Optional)</label>
                  <select
                    id="clinic-lgd-district-input"
                    className="practice-input"
                    value={clinicForm.lgdDistrictCode}
                    onChange={(e) => handleClinicFieldChange('lgdDistrictCode', e.target.value)}
                    disabled={savingClinicForm || !clinicForm.state || clinicStateDistricts.length === 0}
                  >
                    <option value="">Not specified (optional)</option>
                    {clinicStateDistricts.map((district) => (
                      <option key={district.code} value={String(district.code)}>
                        {district.name}
                      </option>
                    ))}
                  </select>
                  {clinicFormErrors.lgdDistrictCode && (
                    <span className="practice-field-error">{clinicFormErrors.lgdDistrictCode}</span>
                  )}
                </div>

                <div className="practice-field">
                  <label htmlFor="clinic-pin-input">6-Digit PIN Code *</label>
                  <input
                    id="clinic-pin-input"
                    type="text"
                    className="practice-input"
                    value={clinicForm.postalCode}
                    onChange={(e) => handleClinicFieldChange('postalCode', e.target.value)}
                    disabled={savingClinicForm}
                    placeholder="e.g. 411045"
                  />
                  {clinicFormErrors.postalCode && (
                    <span className="practice-field-error">{clinicFormErrors.postalCode}</span>
                  )}
                </div>

                <div className="practice-field">
                  <label htmlFor="clinic-phone-input">Contact Phone *</label>
                  <input
                    id="clinic-phone-input"
                    type="text"
                    className="practice-input"
                    value={clinicForm.contactPhone}
                    onChange={(e) => handleClinicFieldChange('contactPhone', e.target.value)}
                    disabled={savingClinicForm}
                    placeholder="e.g. +91 9876543210"
                  />
                  {clinicFormErrors.contactPhone && (
                    <span className="practice-field-error">{clinicFormErrors.contactPhone}</span>
                  )}
                </div>

                <div className="practice-field">
                  <label htmlFor="clinic-fee-input">In-Clinic Fee (INR) *</label>
                  <input
                    id="clinic-fee-input"
                    type="number"
                    min="0"
                    step="0.01"
                    className="practice-input"
                    value={clinicForm.inClinicFee}
                    onChange={(e) => handleClinicFieldChange('inClinicFee', e.target.value)}
                    disabled={savingClinicForm}
                    placeholder="e.g. 600"
                  />
                  {clinicFormErrors.inClinicFee && (
                    <span className="practice-field-error">{clinicFormErrors.inClinicFee}</span>
                  )}
                </div>

                <div className="practice-field" style={{ justifyContent: 'flex-end' }}>
                  <label className="practice-checkbox-label" htmlFor="clinic-active-checkbox">
                    <input
                      id="clinic-active-checkbox"
                      type="checkbox"
                      checked={Boolean(clinicForm.active)}
                      onChange={(e) => handleClinicFieldChange('active', Boolean(e.target.checked))}
                      disabled={savingClinicForm}
                    />
                    <span>Clinic is active</span>
                  </label>
                </div>
              </div>

              <div className="modal-actions" style={{ marginTop: '18px' }}>
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={savingClinicForm}
                  onClick={closeClinicModal}
                >
                  Cancel
                </button>
                <button
                  type="submit"
                  className="btn-primary"
                  disabled={savingClinicForm}
                >
                  {savingClinicForm
                    ? 'Saving Clinic...'
                    : clinicModalMode === 'edit'
                      ? 'Save Clinic Changes'
                      : 'Create Clinic'}
                </button>
              </div>
            </form>
          </div>
        </div>
      )}

      {/* View Single Clinic Details Modal */}
      {viewingClinicOpen && (
        <div
          className="modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-labelledby="clinic-view-modal-title"
        >
          <div className="modal-dialog practice-modal-dialog">
            <h3 id="clinic-view-modal-title">Clinic Details</h3>

            {viewingClinicLoading && (
              <div className="loading-state">Loading clinic details...</div>
            )}

            {viewingClinicError && (
              <div className="dashboard-alert alert-error" role="alert">
                {viewingClinicError}
              </div>
            )}

            {viewingClinic && !viewingClinicLoading && (
              <div className="practice-detail-grid">
                <div className="practice-meta-item">
                  <span className="practice-meta-label">Clinic Name</span>
                  <span className="practice-meta-value">{viewingClinic.clinicName}</span>
                </div>
                <div className="practice-meta-item">
                  <span className="practice-meta-label">Status</span>
                  <span className="practice-meta-value">{viewingClinic.active ? 'Active' : 'Inactive'}</span>
                </div>
                <div className="practice-meta-item">
                  <span className="practice-meta-label">In-Clinic Fee</span>
                  <span className="practice-meta-value">{formatFeeInr(viewingClinic.inClinicFee)}</span>
                </div>
                <div className="practice-meta-item">
                  <span className="practice-meta-label">Contact Phone</span>
                  <span className="practice-meta-value">{viewingClinic.contactPhone}</span>
                </div>
                <div className="practice-meta-item practice-field-full">
                  <span className="practice-meta-label">Full Address</span>
                  <span className="practice-meta-value">
                    {viewingClinic.addressLine1}
                    {viewingClinic.addressLine2 ? `, ${viewingClinic.addressLine2}` : ''}
                    {`, ${viewingClinic.locality}, ${viewingClinic.city}, ${viewingClinic.state} - ${viewingClinic.postalCode}`}
                  </span>
                </div>
                <div className="practice-meta-item">
                  <span className="practice-meta-label">LGD District</span>
                  <span className="practice-meta-value">
                    {viewingClinic.lgdDistrictCode != null
                      ? (findDistrictByCode(directory, viewingClinic.lgdDistrictCode)?.districtName
                        ? `${findDistrictByCode(directory, viewingClinic.lgdDistrictCode).districtName} (LGD #${viewingClinic.lgdDistrictCode})`
                        : `LGD #${viewingClinic.lgdDistrictCode}`)
                      : 'Not specified'}
                  </span>
                </div>
              </div>
            )}

            <div className="modal-actions">
              <button
                type="button"
                className="btn-secondary"
                onClick={() => {
                  detailSeqRef.current?.cancelActive();
                  setViewingClinicOpen(false);
                  setViewingClinic(null);
                  setViewingClinicError('');
                  setViewingClinicLoading(false);
                }}
              >
                Close
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Archive Clinic Confirmation Modal */}
      {archivingClinic && (
        <div
          className="modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-labelledby="clinic-archive-modal-title"
        >
          <div className="modal-dialog">
            <h3 id="clinic-archive-modal-title">Archive Clinic</h3>
            <p>
              Are you sure you want to archive <strong>{archivingClinic.clinicName}</strong>?
            </p>
            <p style={{ fontSize: '13px', color: 'var(--text)' }}>
              Archived clinics are removed from active management and patient discovery, and future available in-clinic slots linked to this clinic will be retired. Existing booked appointments remain preserved.
            </p>

            {archiveError && (
              <div className="dashboard-alert alert-error" role="alert">
                {archiveError}
              </div>
            )}

            <div className="modal-actions">
              <button
                type="button"
                className="btn-secondary"
                disabled={archivingInProgress}
                onClick={() => {
                  setArchivingClinic(null);
                  setArchiveError('');
                }}
              >
                Keep Clinic
              </button>
              <button
                type="button"
                className="practice-btn-danger"
                disabled={archivingInProgress}
                onClick={handleConfirmArchive}
              >
                {archivingInProgress ? 'Archiving...' : 'Confirm Archive'}
              </button>
            </div>
          </div>
        </div>
      )}
    </section>
  );
}
