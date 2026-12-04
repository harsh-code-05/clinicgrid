export class UnexpectedApiResponse extends Error {
  constructor() {
    super('The server returned an unexpected response. Refresh to check whether the action took effect.');
  }
}

export const isApiId = (value) => Number.isSafeInteger(value) && value > 0;
const isText = (value) => typeof value === 'string' && value.trim().length > 0;
const isObject = (value) => value !== null && typeof value === 'object' && !Array.isArray(value);
export function isDate(value) {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  const timestamp = Date.parse(`${value}T00:00:00Z`);
  return Number.isFinite(timestamp) && new Date(timestamp).toISOString().slice(0, 10) === value;
}
const isTime = (value) => typeof value === 'string'
  && /^(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:\.\d+)?)?$/.test(value);

export function requireJsonResponse(response, matches) {
  const contentType = response?.headers?.get?.('content-type') ?? response?.headers?.['content-type'];
  const mediaType = typeof contentType === 'string' ? contentType.split(';', 1)[0].trim().toLowerCase() : '';
  if (!mediaType || (mediaType !== 'application/json' && !mediaType.endsWith('+json'))
      || !matches(response.data)) {
    throw new UnexpectedApiResponse();
  }
  return response.data;
}

export function requirePracticeDistrictDirectory(response) {
  const isOption = (option) => isObject(option) && isApiId(option.code) && isText(option.name);
  return requireJsonResponse(response, (data) =>
    Array.isArray(data) && data.length > 0 && data.every((state) =>
      isOption(state) && Array.isArray(state.districts) && state.districts.length > 0
      && state.districts.every(isOption)),
  );
}

export const CANCELLATION_ROLES = ['PATIENT', 'DOCTOR', 'ADMIN'];
export const CANCELLATION_SLOT_OUTCOMES = ['RELEASED', 'WITHHELD', 'RETAINED_UNAVAILABLE', 'OVERLAP'];

function isOptionalCancellationMetadataValid(data) {
  const reasonValid = data.cancellationReason == null
    || (typeof data.cancellationReason === 'string' && data.cancellationReason.length <= 500);
  const cancelledAtValid = data.cancelledAt == null
    || (typeof data.cancelledAt === 'string' && Number.isFinite(Date.parse(data.cancelledAt)));
  const cancelledByRoleValid = data.cancelledByRole == null
    || CANCELLATION_ROLES.includes(data.cancelledByRole);
  const slotOutcomeValid = data.cancellationSlotOutcome == null
    || CANCELLATION_SLOT_OUTCOMES.includes(data.cancellationSlotOutcome);
  return reasonValid && cancelledAtValid && cancelledByRoleValid && slotOutcomeValid;
}

export const CONSULTATION_MODES = ['IN_CLINIC', 'VIDEO'];

const UUID_REGEX = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

export function isUuid(value) {
  return typeof value === 'string' && UUID_REGEX.test(value.trim());
}

function isOptionalOfferSnapshotValid(snapshot) {
  if (snapshot == null) return true;
  return isObject(snapshot)
    && CONSULTATION_MODES.includes(snapshot.consultationMode)
    && (snapshot.locationId == null || isApiId(snapshot.locationId))
    && (snapshot.clinicName == null || typeof snapshot.clinicName === 'string')
    && (snapshot.clinicAddress == null || typeof snapshot.clinicAddress === 'string')
    && (snapshot.consultationFee == null || isNonNegativeAmount(snapshot.consultationFee))
    && (snapshot.offerVersion == null || isUuid(snapshot.offerVersion));
}

export function requireAppointmentResult(response, status, matches) {
  return requireJsonResponse(response, (data) =>
    isObject(data) && isApiId(data.id) && data.status === status
    && isOptionalCancellationMetadataValid(data)
    && isOptionalOfferSnapshotValid(data.offerSnapshot)
    && matches(data),
  );
}

export function requireAppointmentsList(response) {
  return requireJsonResponse(response, (data) =>
    Array.isArray(data)
    && data.every((item) =>
      isObject(item)
      && isApiId(item.id)
      && isOptionalCancellationMetadataValid(item)
      && isOptionalOfferSnapshotValid(item.offerSnapshot)),
  );
}

export function requirePatientProfileResult(response, userId) {
  return requireJsonResponse(response, (data) =>
    isObject(data) && isApiId(data.id) && data.user?.id === userId
    && isText(data.firstName) && isText(data.lastName)
    && isDate(data.dateOfBirth) && isText(data.gender) && isText(data.phone),
  );
}

function isScheduleInterval(data) {
  return isObject(data) && isApiId(data.id) && isApiId(data.doctor?.id)
    && isDate(data.date) && isTime(data.startTime) && isTime(data.endTime);
}

export function requireAvailabilityResult(response, request) {
  return requireJsonResponse(response, (data) => {
    if (!isScheduleInterval(data) || data.doctor.id !== request.doctorId || data.date !== request.date) {
      return false;
    }
    if (request.consultationMode != null && data.consultationMode !== request.consultationMode) {
      return false;
    }
    if (request.locationId !== undefined && (data.locationId ?? null) !== (request.locationId ?? null)) {
      return false;
    }
    return true;
  });
}

export function requireAvailableSlots(response, doctorId, date) {
  return requireJsonResponse(response, (data) => Array.isArray(data)
    && data.every((slot) => isScheduleInterval(slot) && slot.status === 'AVAILABLE'
      && slot.doctor.id === doctorId && (date == null || slot.date === date)));
}

export function requireAvailabilityList(response, doctorId) {
  return requireJsonResponse(response, (data) => Array.isArray(data)
    && data.every((item) => isScheduleInterval(item)
      && (doctorId == null || item.doctor.id === Number(doctorId))
      && (item.consultationMode == null || CONSULTATION_MODES.includes(item.consultationMode))
      && (item.locationId == null || isApiId(item.locationId))
      && (item.hasRetiredOffers == null || typeof item.hasRetiredOffers === 'boolean')));
}

export function requireDoctorsList(response) {
  return requireJsonResponse(response, (data) => Array.isArray(data)
    && data.every((doc) => isObject(doc) && isApiId(doc.id) && isText(doc.firstName) && isText(doc.lastName)));
}

export function requireSlotGenerationResult(response, availability) {
  return requireAvailableSlots(response, availability.doctor.id, availability.date);
}

function isDiscoveryClinicItem(clinic) {
  return isObject(clinic)
    && isApiId(clinic.id)
    && isText(clinic.clinicName)
    && (clinic.address == null || typeof clinic.address === 'string')
    && (clinic.addressLine1 == null || typeof clinic.addressLine1 === 'string')
    && (clinic.addressLine2 == null || typeof clinic.addressLine2 === 'string')
    && (clinic.locality == null || typeof clinic.locality === 'string')
    && (clinic.city == null || typeof clinic.city === 'string')
    && (clinic.state == null || typeof clinic.state === 'string')
    && (clinic.postalCode == null || typeof clinic.postalCode === 'string')
    && (clinic.lgdDistrictCode == null || isApiId(clinic.lgdDistrictCode))
    && (clinic.active == null || typeof clinic.active === 'boolean')
    && (clinic.inClinicFee == null || isNonNegativeAmount(clinic.inClinicFee));
}

function isV2DiscoveryDoctor(doc) {
  return isObject(doc)
    && isApiId(doc.doctorId)
    && (doc.displayName == null || typeof doc.displayName === 'string')
    && (doc.firstName == null || typeof doc.firstName === 'string')
    && (doc.lastName == null || typeof doc.lastName === 'string')
    && (doc.qualification == null || typeof doc.qualification === 'string')
    && (doc.bio == null || typeof doc.bio === 'string')
    && (doc.gender == null || typeof doc.gender === 'string')
    && (doc.profilePhotoUrl == null || typeof doc.profilePhotoUrl === 'string')
    && (doc.currency == null || typeof doc.currency === 'string')
    && (doc.practiceDistrictName == null || typeof doc.practiceDistrictName === 'string')
    && (doc.practiceStateName == null || typeof doc.practiceStateName === 'string')
    && (doc.experience == null || (Number.isInteger(doc.experience) && doc.experience >= 0))
    && (doc.specialization == null || (
      isObject(doc.specialization)
      && (doc.specialization.id == null || isApiId(doc.specialization.id))
      && (doc.specialization.name == null || typeof doc.specialization.name === 'string')
    ))
    && Array.isArray(doc.consultationModes)
    && doc.consultationModes.every((mode) => CONSULTATION_MODES.includes(mode))
    && (doc.videoConsultationFee == null || isNonNegativeAmount(doc.videoConsultationFee))
    && (doc.startingInClinicFee == null || isNonNegativeAmount(doc.startingInClinicFee))
    && Array.isArray(doc.clinics)
    && doc.clinics.every(isDiscoveryClinicItem);
}

export function requireV2DiscoveryDoctors(response) {
  return requireJsonResponse(response, (data) =>
    Array.isArray(data) && data.every(isV2DiscoveryDoctor),
  );
}

export function requireV2DiscoveryDoctor(response, expectedDoctorId = null) {
  return requireJsonResponse(response, (data) =>
    isV2DiscoveryDoctor(data)
    && (expectedDoctorId == null || data.doctorId === Number(expectedDoctorId)),
  );
}

export function requireV2SlotOffers(response, expectedDate) {
  return requireJsonResponse(response, (data) =>
    Array.isArray(data)
    && data.every((offer) =>
      isObject(offer)
      && isApiId(offer.slotId)
      && isDate(offer.date)
      && (expectedDate == null || offer.date === expectedDate)
      && isTime(offer.startTime)
      && isTime(offer.endTime)
      && CONSULTATION_MODES.includes(offer.consultationMode)
      && (offer.consultationMode === 'VIDEO' ? offer.locationId == null : isApiId(offer.locationId))
      && isNonNegativeAmount(offer.fee)
      && isText(offer.currency)
      && isUuid(offer.offerVersion)),
  );
}

function normalizeDecimalAmount(value) {
  if (typeof value === 'number') {
    if (!Number.isFinite(value) || value < 0) return null;
    value = String(value);
  }
  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  const match = /^(\d+)(?:\.(\d+))?$/.exec(trimmed);
  if (!match) return null;
  const whole = match[1].replace(/^0+(?=\d)/, '');
  const frac = (match[2] ?? '').replace(/0+$/, '');
  return `${whole}.${frac}`;
}

function amountsEqual(left, right) {
  const normalizedLeft = normalizeDecimalAmount(left);
  return normalizedLeft !== null && normalizedLeft === normalizeDecimalAmount(right);
}

export function requireV2BookingResult(response, expected) {
  if (response?.status != null && response.status !== 200 && response.status !== 201) {
    throw new UnexpectedApiResponse();
  }
  return requireJsonResponse(response, (data) =>
    isObject(data)
    && isApiId(data.appointmentId)
    && data.status === 'CONFIRMED'
    && data.slotId === expected.slotId
    && data.date === expected.expectedDate
    && data.offerVersion === expected.offerVersion
    && CONSULTATION_MODES.includes(data.consultationMode)
    && (expected.expectedConsultationMode == null
      || data.consultationMode === expected.expectedConsultationMode)
    && (data.consultationMode === 'VIDEO'
      ? data.locationId == null && expected.expectedLocationId == null
      : (isApiId(data.locationId)
        && (expected.expectedLocationId == null || data.locationId === expected.expectedLocationId)))
    && (data.clinicName == null || typeof data.clinicName === 'string')
    && (data.clinicAddress == null || typeof data.clinicAddress === 'string')
    && (expected.expectedFee != null
      ? amountsEqual(data.consultationFee, expected.expectedFee)
      : (data.consultationFee == null || isNonNegativeAmount(data.consultationFee))),
  );
}

export const VERIFICATION_STATUSES = ['UNVERIFIED', 'SUBMITTED', 'UNDER_REVIEW', 'VERIFIED', 'REJECTED'];
export const APPLICATION_STATUSES = ['PENDING', 'APPROVED', 'REJECTED'];
export const ADMIN_QUEUE_STATUSES = ['UNVERIFIED', 'SUBMITTED', 'UNDER_REVIEW', 'VERIFIED', 'REJECTED'];
export const VERIFICATION_DOCUMENT_KINDS = ['ID_PROOF', 'QUALIFICATION'];

function isNonNegativeAmount(value) {
  if (typeof value === 'number') {
    return Number.isFinite(value) && value >= 0;
  }
  if (typeof value === 'string') {
    const trimmed = value.trim();
    if (!/^\d+(?:\.\d+)?$/.test(trimmed)) return false;
    return Number.isFinite(Number(trimmed));
  }
  return false;
}

function isDoctorLocationItem(item) {
  return isObject(item)
    && isApiId(item.id)
    && isText(item.clinicName)
    && typeof item.addressLine1 === 'string'
    && (item.addressLine2 == null || typeof item.addressLine2 === 'string')
    && typeof item.locality === 'string'
    && typeof item.city === 'string'
    && typeof item.state === 'string'
    && typeof item.postalCode === 'string'
    && typeof item.contactPhone === 'string'
    && isNonNegativeAmount(item.inClinicFee)
    && typeof item.active === 'boolean'
    && (item.lgdDistrictCode == null || isApiId(item.lgdDistrictCode));
}

export function requireDoctorManagementProfile(response) {
  if (response?.status !== 200) {
    throw new UnexpectedApiResponse();
  }
  return requireJsonResponse(response, (data) =>
    isObject(data)
    && isApiId(data.id)
    && isText(data.firstName)
    && isText(data.lastName)
    && (data.verificationStatus == null || VERIFICATION_STATUSES.includes(data.verificationStatus))
    && (data.applicationStatus == null || APPLICATION_STATUSES.includes(data.applicationStatus))
    && (data.practiceStateCode == null || isApiId(data.practiceStateCode))
    && (data.practiceStateName == null || typeof data.practiceStateName === 'string')
    && (data.practiceDistrictCode == null || isApiId(data.practiceDistrictCode))
    && (data.practiceDistrictName == null || typeof data.practiceDistrictName === 'string')
    && (data.videoConsultationFee == null || isNonNegativeAmount(data.videoConsultationFee)),
  );
}

export function requirePracticeDistrictUpdate(response) {
  if (response?.status !== 200) {
    throw new UnexpectedApiResponse();
  }
  return requireJsonResponse(response, (data) =>
    isObject(data)
    && isApiId(data.practiceStateCode)
    && isText(data.practiceStateName)
    && isApiId(data.practiceDistrictCode)
    && isText(data.practiceDistrictName),
  );
}

export function requireDoctorLocationsList(response) {
  if (response?.status !== 200) {
    throw new UnexpectedApiResponse();
  }
  return requireJsonResponse(response, (data) =>
    Array.isArray(data) && data.every(isDoctorLocationItem),
  );
}

export function requireDoctorLocation(response, expectedStatus = 200) {
  if (response?.status !== expectedStatus) {
    throw new UnexpectedApiResponse();
  }
  return requireJsonResponse(response, isDoctorLocationItem);
}
export const VERIFICATION_IMAGE_MIME_TYPES = ['image/png', 'image/jpeg'];

function extractMediaType(headers) {
  const contentType = headers?.get?.('content-type') ?? headers?.['content-type'];
  return typeof contentType === 'string' ? contentType.split(';', 1)[0].trim().toLowerCase() : '';
}

function isVerificationDocumentItem(doc, expectedDoctorId, expectedKind) {
  return isObject(doc)
    && isApiId(doc.doctorId)
    && (expectedDoctorId == null || doc.doctorId === expectedDoctorId)
    && VERIFICATION_DOCUMENT_KINDS.includes(doc.documentKind)
    && (expectedKind == null || doc.documentKind === expectedKind)
    && VERIFICATION_IMAGE_MIME_TYPES.includes(doc.mediaType)
    && Number.isSafeInteger(doc.fileSize) && doc.fileSize > 0
    && isText(doc.createdAt);
}

export function requireNoContentResponse(response) {
  if (response?.status !== 204) {
    throw new UnexpectedApiResponse();
  }
}

export function requireDoctorVerificationDetails(response, expectedDoctorId) {
  if (response?.status !== 200) {
    throw new UnexpectedApiResponse();
  }
  return requireJsonResponse(response, (data) =>
    isObject(data)
    && isApiId(data.doctorId)
    && (expectedDoctorId == null || data.doctorId === expectedDoctorId)
    && VERIFICATION_STATUSES.includes(data.status)
    && (data.latestRejectionReason == null || typeof data.latestRejectionReason === 'string')
    && isText(data.reviewVersion)
    && Array.isArray(data.history)
    && data.history.every((entry) =>
      isObject(entry)
      && VERIFICATION_STATUSES.includes(entry.previousStatus)
      && VERIFICATION_STATUSES.includes(entry.newStatus)
      && ['DOCTOR', 'ADMIN', 'SYSTEM'].includes(entry.actorRole)
      && isText(entry.occurredAt)),
  );
}

export function requireVerificationDocuments(response, expectedDoctorId) {
  if (response?.status !== 200) {
    throw new UnexpectedApiResponse();
  }
  return requireJsonResponse(response, (data) =>
    Array.isArray(data) && data.every((doc) => isVerificationDocumentItem(doc, expectedDoctorId, null)),
  );
}

export function requireUploadedVerificationDocument(response, expectedDoctorId, expectedKind) {
  if (response?.status !== 201) {
    throw new UnexpectedApiResponse();
  }
  return requireJsonResponse(response, (data) => isVerificationDocumentItem(data, expectedDoctorId, expectedKind));
}

export function requireVerificationQueue(response) {
  if (response?.status !== 200) {
    throw new UnexpectedApiResponse();
  }
  return requireJsonResponse(response, (data) =>
    isObject(data)
    && Array.isArray(data.items)
    && Number.isSafeInteger(data.page) && data.page >= 0
    && Number.isSafeInteger(data.size) && data.size >= 1
    && Number.isSafeInteger(data.totalElements) && data.totalElements >= 0
    && Number.isSafeInteger(data.totalPages) && data.totalPages >= 0
    && typeof data.hasNext === 'boolean'
    && typeof data.hasPrevious === 'boolean'
    && data.items.every((item) =>
      isObject(item)
      && isApiId(item.doctorId)
      && isText(item.doctorName)
      && ADMIN_QUEUE_STATUSES.includes(item.status)
      && (item.latestRejectionReason == null || typeof item.latestRejectionReason === 'string')),
  );
}

export function requirePreviewImageBlob(response) {
  if (response?.status !== 200) {
    throw new UnexpectedApiResponse();
  }
  const mediaType = extractMediaType(response?.headers);
  const blob = response?.data;
  const blobType = typeof blob?.type === 'string' ? blob.type.split(';', 1)[0].trim().toLowerCase() : '';
  const hasBlob = typeof Blob !== 'undefined' ? blob instanceof Blob : isObject(blob);
  const hasBytes = Number.isFinite(blob?.size) ? blob.size > 0 : true;
  if (!VERIFICATION_IMAGE_MIME_TYPES.includes(mediaType)
      || !hasBlob
      || !hasBytes
      || (blobType && !VERIFICATION_IMAGE_MIME_TYPES.includes(blobType))) {
    throw new UnexpectedApiResponse();
  }
  return blob;
}

export function mutationErrorMessage(error, fallback) {
  if (error instanceof UnexpectedApiResponse) return error.message;
  return error.response?.data?.message || fallback;
}
