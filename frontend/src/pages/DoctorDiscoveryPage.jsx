import { useEffect, useRef, useState } from 'react';
import { useSearchParams, useNavigate } from 'react-router-dom';
import api from '../api/axios';
import { isDate, requireV2DiscoveryDoctors, requireV2SlotOffers } from '../api/responseValidation';
import { useAuth } from '../context/useAuth';
import { RequestSequencer, executeSequencedRequest } from '../utils/requestSequencer';
import { getSchedulingTodayIso } from '../utils/schedulingDate';
import { LOCATION_FILTER_DEFAULTS, discoveryQuery } from '../utils/discoveryLocation';
import DiscoverySearchForm from '../components/DiscoverySearchForm';
import { PublicFooter, PublicHeader } from '../components/PublicLayout';
import { SectionHeading } from './HomePage';
import './PublicPages.css';

const FILTER_DEFAULTS = { ...LOCATION_FILTER_DEFAULTS, specializationId: '', mode: '' };

function asFilterState(params) {
  return { ...FILTER_DEFAULTS, ...Object.fromEntries([...params.entries()].filter(([key]) => key in FILTER_DEFAULTS)) };
}

function doctorQuery(filters) {
  const { city, locationId, locationType, locationName, locationState, locationParentCity, specializationId, mode } = filters;
  const location = locationId || locationType || locationName || locationState || locationParentCity
    ? { locationId, locationType, locationName, locationState, locationParentCity }
    : { city: city.trim() };
  return discoveryQuery({ ...location, specializationId, mode }).toString();
}

// A city is more specific than its district. Only widen a confirmed empty city search.
function districtFallback(query) {
  if (query.locationType !== 'CITY' || query.locationName?.trim().toLowerCase() !== 'kanpur'
      || query.locationState?.trim().toLowerCase() !== 'uttar pradesh') return null;
  const { specializationId, mode } = query;
  return Object.fromEntries(discoveryQuery({
    locationId: '157', locationType: 'DISTRICT', locationName: 'Kanpur Nagar',
    locationState: 'Uttar Pradesh', specializationId, mode,
  }));
}

const getTodayIso = () => getSchedulingTodayIso();

function formatSlotTime(timeStr) {
  if (!timeStr) return '';
  const parts = String(timeStr).split(':');
  if (parts.length < 2) return timeStr;
  const hours = parseInt(parts[0], 10);
  const minutes = parts[1];
  const ampm = hours >= 12 ? 'PM' : 'AM';
  const displayHours = hours % 12 || 12;
  return `${displayHours}:${minutes} ${ampm}`;
}

export default function DoctorDiscoveryPage() {
  const [params, setParams] = useSearchParams();
  const navigate = useNavigate();
  let user = null;
  try {
    const auth = useAuth();
    user = auth?.user;
  } catch {
    user = null;
  }

  const [specializations, setSpecializations] = useState([]);
  const [specError, setSpecError] = useState('');

  const [doctors, setDoctors] = useState([]);
  const [pending, setDoctorsLoading] = useState(true);
  const [resultKey, setResultKey] = useState(null);
  const [districtQuery, setWiderQuery] = useState(null);
  const [doctorsError, setDoctorsError] = useState('');
  const [doctorSearchAttempt, setDoctorSearchAttempt] = useState(0);
  const [doctorsPage, setDoctorsPage] = useState(0);
  const [hasMoreDoctors, setHasMoreDoctors] = useState(false);
  const [loadingMoreDoctors, setLoadingMoreDoctors] = useState(false);
  const [sequencer] = useState(() => new RequestSequencer());
  const loadMoreAbortRef = useRef(null);
  const discoveryEpochRef = useRef(0);

  // Expandable Doctor Details & Slot Preview state (Checkpoint B -> C handoff)
  const [expandedDoctorId, setExpandedDoctorId] = useState(null);
  const [detailMode, setDetailMode] = useState('');
  const [detailLocationId, setDetailLocationId] = useState('');
  const [detailDate, setDetailDate] = useState(() => getTodayIso());
  const [detailSlotId, setDetailSlotId] = useState(null);
  const [detailSlotsState, setDetailSlotsState] = useState({ doctorId: null, date: '', items: [] });
  const [detailSlotsLoading, setDetailSlotsLoading] = useState(false);
  const [detailSlotsError, setDetailSlotsError] = useState('');
  const [slotPreviewSeq] = useState(() => new RequestSequencer());
  const detailSlots = expandedDoctorId != null
    && isDate(detailDate)
    && detailSlotsState.doctorId === expandedDoctorId
    && detailSlotsState.date === detailDate
    ? detailSlotsState.items
    : [];

  const filters = asFilterState(params);
  const searchKey = doctorQuery(filters);
  const doctorsLoading = pending || resultKey !== searchKey;
  const widerQuery = doctorsLoading ? null : districtQuery;
  const hasLocation = Boolean(filters.city.trim() || filters.locationId);

  useEffect(() => {
    sequencer.mount();
    slotPreviewSeq.mount();
    return () => {
      loadMoreAbortRef.current?.abort();
      loadMoreAbortRef.current = null;
      sequencer.dispose();
      slotPreviewSeq.dispose();
    };
  }, [sequencer, slotPreviewSeq]);

  useEffect(() => {
    let active = true;
    api.get('/specializations')
      .then((response) => {
        if (!Array.isArray(response.data)) throw new Error('Unexpected specialization response.');
        if (active) {
          setSpecializations(
            response.data.filter((item) =>
              Number.isFinite(item?.id) &&
              typeof item?.name === 'string' &&
              !item.name.toLowerCase().startsWith('doc ') &&
              !item.name.toLowerCase().includes('catalog spec') &&
              !item.name.toLowerCase().includes('svc spec'),
            ),
          );
        }
      })
      .catch(() => {
        if (active) setSpecError('Specialties could not be loaded right now. Please try again later.');
      });
    return () => {
      active = false;
    };
  }, []);

  useEffect(() => {
    if (typeof window !== 'undefined') window.scrollTo?.({ top: 0, left: 0, behavior: 'instant' });
    setExpandedDoctorId(null);
    setWiderQuery(null);
    setDoctors([]);
    setHasMoreDoctors(false);
    discoveryEpochRef.current += 1;
    if (loadMoreAbortRef.current) {
      loadMoreAbortRef.current.abort();
      loadMoreAbortRef.current = null;
    }
    if (!searchKey) {
      sequencer.cancelActive();
      setDoctorsLoading(false);
      setLoadingMoreDoctors(false);
      setDoctorsError('');
      return;
    }
    const queryParams = Object.fromEntries(new URLSearchParams(searchKey));
    executeSequencedRequest(
      sequencer,
      async (signal) => {
        const response = await api.get('/v2/discovery/doctors', { params: queryParams, signal });
        const items = requireV2DiscoveryDoctors(response);
        const wider = !items.length && !signal?.aborted && districtFallback(queryParams);
        if (!wider) return { items, wider: null };
        const districtResponse = await api.get('/v2/discovery/doctors', { params: wider, signal });
        return { items: requireV2DiscoveryDoctors(districtResponse), wider };
      },
      {
        onStart: () => {
          setDoctorsLoading(true);
          setLoadingMoreDoctors(false);
          setDoctorsError('');
        },
        onSuccess: ({ items: data, wider }) => {
          setResultKey(searchKey);
          setWiderQuery(wider);
          setDoctors(data);
          setDoctorsPage(0);
          setHasMoreDoctors(data.length >= 50);
          setDoctorsLoading(false);
          setDoctorsError('');
        },
        onError: (err) => {
          if (err?.code === 'ERR_CANCELED') return;
          setResultKey(searchKey);
          setDoctorsError('Doctor listings could not be loaded right now. Please try again later.');
          setDoctorsLoading(false);
        },
      },
    );
  }, [searchKey, doctorSearchAttempt, sequencer]);

  useEffect(() => {
    slotPreviewSeq.cancelActive();
    if (!expandedDoctorId || !isDate(detailDate)) {
      return;
    }
    const targetDoctorId = expandedDoctorId;
    const targetDate = detailDate;
    executeSequencedRequest(
      slotPreviewSeq,
      async (signal) => {
        const response = await api.get(`/v2/discovery/doctors/${targetDoctorId}/slots`, {
          params: { date: targetDate },
          signal,
        });
        return requireV2SlotOffers(response, targetDate);
      },
      {
        onStart: () => {
          setDetailSlotsLoading(true);
          setDetailSlotsError('');
          setDetailSlotId(null);
          setDetailSlotsState({ doctorId: targetDoctorId, date: targetDate, items: [] });
        },
        onSuccess: (offers) => {
          setDetailSlotsState({ doctorId: targetDoctorId, date: targetDate, items: offers });
          setDetailSlotsLoading(false);
        },
        onError: (err) => {
          if (err?.code === 'ERR_CANCELED') return;
          setDetailSlotsState({ doctorId: targetDoctorId, date: targetDate, items: [] });
          setDetailSlotsError('Unable to load available time slots for that date.');
          setDetailSlotsLoading(false);
        },
      },
    );
  }, [expandedDoctorId, detailDate, slotPreviewSeq]);

  const updateSearch = (search) => setParams(discoveryQuery({ ...filters, ...search }));

  const handleOpenDetails = (doctor) => {
    if (expandedDoctorId === doctor.doctorId) {
      setExpandedDoctorId(null);
      slotPreviewSeq.cancelActive();
      setDetailSlotsState({ doctorId: null, date: '', items: [] });
      setDetailSlotsLoading(false);
      setDetailSlotsError('');
      setDetailSlotId(null);
      return;
    }
    const availableModes = doctor.consultationModes || [];
    const defaultMode = filters.mode && availableModes.includes(filters.mode)
      ? filters.mode
      : (availableModes[0] || '');
    const firstClinicId = Array.isArray(doctor.clinics) && doctor.clinics.length > 0
      ? String(doctor.clinics[0].id)
      : '';
    setExpandedDoctorId(doctor.doctorId);
    setDetailMode(defaultMode);
    setDetailLocationId(defaultMode === 'IN_CLINIC' ? firstClinicId : '');
    setDetailDate(getTodayIso());
    setDetailSlotsState({ doctorId: null, date: '', items: [] });
    setDetailSlotsError('');
    setDetailSlotId(null);
  };

  const handleBook = (doctor, overrides = {}) => {
    const isPatient = user && user.role?.replace(/^ROLE_/i, '').toUpperCase() === 'PATIENT';
    const bookingParams = new URLSearchParams();
    bookingParams.set('doctorId', String(doctor.doctorId));
    if (doctor.specialization?.id) {
      bookingParams.set('specialtyId', String(doctor.specialization.id));
    }
    const chosenMode = overrides.mode ?? filters.mode;
    if (chosenMode) {
      bookingParams.set('mode', chosenMode);
    }
    if (overrides.locationId != null && overrides.locationId !== '') {
      bookingParams.set('locationId', String(overrides.locationId));
    }
    const validDate = isDate(overrides.date) ? overrides.date : '';
    if (validDate) {
      bookingParams.set('date', validDate);
    }
    const selectedOffer = overrides.offer && isDate(overrides.offer.date) && overrides.offer.date === validDate
      ? overrides.offer
      : null;
    if (selectedOffer && selectedOffer.slotId != null && selectedOffer.offerVersion) {
      bookingParams.set('slotId', String(selectedOffer.slotId));
      bookingParams.set('offerVersion', String(selectedOffer.offerVersion));
    }
    const target = `/patient?${bookingParams.toString()}`;
    if (isPatient) {
      navigate(target);
    } else {
      navigate(`/login?redirect=${encodeURIComponent(target)}`);
    }
  };

  const selectedSpecialty = specializations.find((item) => String(item.id) === filters.specializationId)?.name;
  const locationLabel = filters.locationName.trim() || filters.city.trim();
  const heading = selectedSpecialty
    ? `${selectedSpecialty} doctors${locationLabel ? ` in ${locationLabel}` : ''}`
    : 'Find doctors and clinics';

  return (
    <div className="hms-public">
      <PublicHeader />
      <main className="discovery-page">
        <section className="discovery-hero">
          <div className="hms-container">
            <p className="breadcrumb">Home <span>/</span> Find doctors</p>
            <h1>{widerQuery ? `${selectedSpecialty || "Verified"} doctors in Kanpur Nagar district` : heading}</h1>
            <p className="discovery-hero__summary">
              Verified doctor listings, clinic practices, and appointment booking across India.
            </p>
            <DiscoverySearchForm key={params.toString()} compact initialSearch={filters} specializations={specializations} onSubmit={updateSearch} />
          </div>
        </section>

        <section className="hms-container discovery-layout discovery-layout--full">
          <div className="discovery-results">
            {!searchKey ? (
              <SectionHeading title="Find a doctor" description="Choose a location, specialty or consultation mode to start your search." />
            ) : (
              <>
            <div className="discovery-results__top">
              <SectionHeading
                title={doctorsLoading ? 'Searching…' : doctors.length ? `${doctors.length} verified doctor${doctors.length === 1 ? '' : 's'} available` : 'Matching doctors'}
                description="Explore credentials, clinic locations, and available consultation modes."
              />
            </div>

            {widerQuery && !doctorsLoading && (
              <p role="status">No exact city matches. {doctors.length
                ? 'Showing matches across Kanpur Nagar district.'
                : 'No matches in Kanpur Nagar district either.'}</p>
            )}

            {doctorsLoading && (
              <div className="discovery-loading" role="status">
                <div className="discovery-spinner" />
                <p>Searching for verified doctors...</p>
              </div>
            )}

            {!doctorsLoading && doctorsError && (
              <div className="discovery-error" role="alert">
                <h3>Unable to load doctors</h3>
                <p>{doctorsError}</p>
                <button className="hms-button" type="button" onClick={() => setDoctorSearchAttempt((attempt) => attempt + 1)}>
                  Try Again
                </button>
              </div>
            )}

            {!doctorsLoading && !doctorsError && doctors.length === 0 && (
              <div className="discovery-empty">
                <span className="discovery-empty__icon" aria-hidden="true">⌕</span>
                <h3>{hasLocation ? 'No verified doctors found in this location.' : 'No doctors found'}</h3>
                <p>We couldn't find any verified doctors matching your search. Try a different location or specialty.</p>
                <button
                  className="hms-button hms-button--outline"
                  type="button"
                  onClick={() => setParams(discoveryQuery(FILTER_DEFAULTS))}
                >
                  Clear search
                </button>
              </div>
            )}

            {!doctorsLoading && !doctorsError && doctors.length > 0 && (
              <div className="doctor-cards-list">
                {doctors.map((doctor) => {
                  const displayName = doctor.displayName || `Dr. ${doctor.firstName} ${doctor.lastName}`;
                  const modes = doctor.consultationModes || [];
                  const clinics = Array.isArray(doctor.clinics) ? doctor.clinics : [];
                  const startingFee = doctor.startingInClinicFee ?? doctor.videoConsultationFee;
                  const isExpanded = expandedDoctorId === doctor.doctorId;

                  const hasValidPreviewDate = isDate(detailDate);
                  const filteredPreviewSlots = isExpanded && hasValidPreviewDate
                    ? detailSlots.filter((offer) => {
                      if (offer.date !== detailDate) return false;
                      if (detailMode && offer.consultationMode !== detailMode) return false;
                      if (detailMode === 'IN_CLINIC' && detailLocationId) {
                        return String(offer.locationId) === String(detailLocationId);
                      }
                      if (detailMode === 'VIDEO') {
                        return offer.locationId == null;
                      }
                      return true;
                    })
                    : [];
                  const selectedPreviewOffer = isExpanded && detailSlotId != null
                    ? filteredPreviewSlots.find((offer) => offer.slotId === detailSlotId) || null
                    : null;

                  return (
                    <article className="doctor-card" key={doctor.doctorId}>
                      <div className="doctor-card__avatar-col">
                        {doctor.profilePhotoUrl ? (
                          <img className="doctor-card__avatar" src={doctor.profilePhotoUrl} alt={displayName} />
                        ) : (
                          <div className="doctor-card__avatar-placeholder">Dr</div>
                        )}
                      </div>

                      <div className="doctor-card__info-col">
                        <div className="doctor-card__header">
                          <h3 className="doctor-card__name">{displayName}</h3>
                          <span className="doctor-card__verified" title="Verified Medical Practitioner">✓ Verified</span>
                        </div>

                        <p className="doctor-card__meta">
                          <span className="doctor-card__specialty">{doctor.specialization?.name || 'General Practitioner'}</span>
                          {doctor.qualification && <span> · {doctor.qualification}</span>}
                          {Number.isFinite(doctor.experience) && <span> · {doctor.experience} yrs exp</span>}
                        </p>

                        {doctor.bio && <p className="doctor-card__bio">{doctor.bio}</p>}

                        <div className="doctor-card__badges">
                          {modes.includes('IN_CLINIC') && (
                            <span className="mode-badge mode-badge--clinic">
                              In-Clinic{doctor.startingInClinicFee != null ? ` · ₹${doctor.startingInClinicFee}` : ''}
                            </span>
                          )}
                          {modes.includes('VIDEO') && (
                            <span className="mode-badge mode-badge--video">
                              Video Consult{doctor.videoConsultationFee != null ? ` · ₹${doctor.videoConsultationFee}` : ''}
                            </span>
                          )}
                        </div>

                        {clinics.length > 0 ? (
                          <div className="doctor-card__clinics">
                            <strong>Practice Clinics:</strong>
                            <ul className="doctor-card__clinics-list">
                              {clinics.map((clinic) => {
                                const addressText = clinic.address || [
                                  clinic.addressLine1,
                                  clinic.addressLine2,
                                  clinic.locality,
                                  clinic.city,
                                  clinic.state,
                                  clinic.postalCode,
                                ].filter(Boolean).join(', ');
                                return (
                                  <li key={clinic.id}>
                                    <strong>{clinic.clinicName}</strong>
                                    {clinic.locality ? ` — ${clinic.locality}, ` : ' — '}
                                    {clinic.city}
                                    {clinic.inClinicFee != null ? ` (₹${clinic.inClinicFee})` : ''}
                                    {addressText && (
                                      <span className="doctor-card__clinic-address">{addressText}</span>
                                    )}
                                  </li>
                                );
                              })}
                            </ul>
                          </div>
                        ) : modes.includes('VIDEO') ? (
                          <p className="doctor-card__video-only">
                            Video-only consultations available (no physical clinic required).
                          </p>
                        ) : null}
                      </div>

                      <div className="doctor-card__actions-col">
                        {startingFee != null && (
                          <div className="doctor-card__fee-display">
                            <span className="doctor-card__fee-label">Consultation from</span>
                            <span className="doctor-card__fee-amount">₹{startingFee}</span>
                          </div>
                        )}
                        <button
                          type="button"
                          className="hms-button doctor-card__book-button"
                          onClick={() => handleBook(doctor)}
                        >
                          Book Appointment
                        </button>
                        <button
                          type="button"
                          className="hms-button doctor-card__secondary-btn"
                          onClick={() => handleOpenDetails(doctor)}
                        >
                          {isExpanded ? 'Hide Details' : 'Select Clinic & Slots'}
                        </button>
                      </div>

                      {isExpanded && (
                        <div className="doctor-card__details-drawer">
                          <div className="discovery-drawer__controls">
                            <label>
                              Consultation Mode
                              <select
                                value={detailMode}
                                onChange={(e) => {
                                  const nextMode = e.target.value;
                                  setDetailMode(nextMode);
                                  setDetailSlotId(null);
                                  if (nextMode === 'IN_CLINIC') {
                                    setDetailLocationId(clinics[0] ? String(clinics[0].id) : '');
                                  } else {
                                    setDetailLocationId('');
                                  }
                                }}
                              >
                                {modes.map((m) => (
                                  <option key={m} value={m}>
                                    {m === 'IN_CLINIC'
                                      ? `In-Clinic${doctor.startingInClinicFee != null ? ` (from ₹${doctor.startingInClinicFee})` : ''}`
                                      : `Video Consultation${doctor.videoConsultationFee != null ? ` (₹${doctor.videoConsultationFee})` : ''}`}
                                  </option>
                                ))}
                              </select>
                            </label>

                            {detailMode === 'IN_CLINIC' && (
                              <label>
                                Select Clinic
                                <select
                                  value={detailLocationId}
                                  onChange={(e) => {
                                    setDetailLocationId(e.target.value);
                                    setDetailSlotId(null);
                                  }}
                                >
                                  {clinics.map((clinic) => (
                                    <option key={clinic.id} value={String(clinic.id)}>
                                      {clinic.clinicName} — {clinic.city} (₹{clinic.inClinicFee})
                                    </option>
                                  ))}
                                </select>
                              </label>
                            )}

                            <label>
                              Check Slot Date
                              <input
                                type="date"
                                value={detailDate}
                                min={getTodayIso()}
                                onChange={(e) => {
                                  setDetailDate(e.target.value);
                                  setDetailSlotId(null);
                                  setDetailSlotsState({ doctorId: null, date: '', items: [] });
                                  setDetailSlotsLoading(false);
                                  setDetailSlotsError('');
                                }}
                              />
                            </label>
                          </div>

                          <div>
                            {!hasValidPreviewDate ? (
                              <p className="practice-subtitle">Select a date to preview available V2 slots.</p>
                            ) : detailSlotsLoading ? (
                              <p className="practice-subtitle">Loading available V2 slots...</p>
                            ) : detailSlotsError ? (
                              <p className="page-error" role="alert">{detailSlotsError}</p>
                            ) : filteredPreviewSlots.length === 0 ? (
                              <p className="practice-subtitle">
                                No bookable slots available for the selected mode{detailMode === 'IN_CLINIC' ? '/clinic' : ''} on {detailDate}.
                              </p>
                            ) : (
                              <div className="discovery-slots-list">
                                {filteredPreviewSlots.map((offer) => (
                                  <button
                                    key={offer.slotId}
                                    type="button"
                                    className={`discovery-slot-btn ${selectedPreviewOffer?.slotId === offer.slotId ? 'is-selected' : ''}`}
                                    onClick={() => setDetailSlotId(offer.slotId)}
                                  >
                                    {formatSlotTime(offer.startTime)} · ₹{offer.fee}
                                  </button>
                                ))}
                              </div>
                            )}
                          </div>

                          <div>
                            <button
                              type="button"
                              className="hms-button"
                              onClick={() =>
                                handleBook(doctor, {
                                  mode: detailMode,
                                  locationId: detailMode === 'IN_CLINIC' ? detailLocationId : null,
                                  date: hasValidPreviewDate ? detailDate : '',
                                  offer: selectedPreviewOffer,
                                })
                              }
                            >
                              {selectedPreviewOffer ? 'Continue with Selected Slot' : 'Continue to Booking'}
                            </button>
                          </div>
                        </div>
                      )}
                    </article>
                  );
                })}
              </div>
            )}
            {!doctorsLoading && hasMoreDoctors && !doctorsError && (
              <div style={{ marginTop: '20px', display: 'flex', justifyContent: 'center' }}>
                <button
                  type="button"
                  className="hms-button doctor-card__secondary-btn"
                  disabled={loadingMoreDoctors || doctorsLoading}
                  onClick={async () => {
                    const requestEpoch = discoveryEpochRef.current;
                    if (loadMoreAbortRef.current) {
                      loadMoreAbortRef.current.abort();
                    }
                    const controller = typeof AbortController !== 'undefined' ? new AbortController() : null;
                    loadMoreAbortRef.current = controller;
                    const nextPage = doctorsPage + 1;
                    const queryParams = widerQuery ? { ...widerQuery } : Object.fromEntries(new URLSearchParams(searchKey));
                    setLoadingMoreDoctors(true);
                    try {
                      const response = await api.get('/v2/discovery/doctors', {
                        params: { ...queryParams, page: nextPage },
                        signal: controller?.signal,
                      });
                      const nextDoctors = requireV2DiscoveryDoctors(response);
                      if (discoveryEpochRef.current !== requestEpoch || controller?.signal?.aborted) {
                        return;
                      }
                      setDoctors((prev) => {
                        const byId = new Map(prev.map((d) => [String(d.doctorId), d]));
                        nextDoctors.forEach((d) => byId.set(String(d.doctorId), d));
                        return Array.from(byId.values());
                      });
                      setDoctorsPage(nextPage);
                      setHasMoreDoctors(nextDoctors.length >= 50);
                    } catch (err) {
                      if (
                        discoveryEpochRef.current !== requestEpoch
                        || controller?.signal?.aborted
                        || err?.code === 'ERR_CANCELED'
                        || err?.name === 'CanceledError'
                      ) {
                        return;
                      }
                      setDoctorsError('Additional doctor listings could not be loaded right now. Please try again.');
                    } finally {
                      if (discoveryEpochRef.current === requestEpoch) {
                        setLoadingMoreDoctors(false);
                      }
                    }
                  }}
                >
                  {loadingMoreDoctors ? 'Loading more doctors...' : 'Load more doctors'}
                </button>
              </div>
            )}
              </>
            )}
            {specError && <p className="page-error" role="alert">{specError}</p>}
          </div>
        </section>

      </main>
      <PublicFooter />
    </div>
  );
}
