import { parseApiErrorDetails } from './doctorVerification.js';

export const APPLICATION_STATUS_META = {
  APPROVED: {
    label: 'Application Approved',
    className: 'status-verified',
    description: 'Your registration application is approved. Patients can discover active clinics and video offerings once you are verified.',
  },
  PENDING: {
    label: 'Application Pending',
    className: 'status-submitted',
    description: 'You can set up your practice district, clinics, and consultation fees while your application is pending review.',
  },
  REJECTED: {
    label: 'Application Rejected',
    className: 'status-rejected',
    description: 'Rejected profiles cannot modify registered practice districts, physical clinics, or consultation fees.',
  },
  NONE: {
    label: 'Direct Profile (No Application)',
    className: 'status-unverified',
    description: 'This doctor profile was created directly without a registration application. Clinics and video fees remain editable.',
  },
};

export const EMPTY_CLINIC_FORM = {
  clinicName: '',
  addressLine1: '',
  addressLine2: '',
  locality: '',
  city: '',
  state: '',
  postalCode: '',
  contactPhone: '',
  inClinicFee: '',
  active: true,
  lgdDistrictCode: '',
};

const REQUIRED_CLINIC_FIELDS = [
  ['clinicName', 'Clinic name is required.'],
  ['addressLine1', 'Address line 1 is required.'],
  ['locality', 'Locality is required.'],
  ['city', 'City is required.'],
  ['state', 'State / Union Territory is required.'],
  ['postalCode', 'Postal PIN code is required.'],
  ['contactPhone', 'Contact phone number is required.'],
];

export function getApplicationStatusMeta(applicationStatus) {
  if (!applicationStatus) {
    return APPLICATION_STATUS_META.NONE;
  }
  return APPLICATION_STATUS_META[applicationStatus] || APPLICATION_STATUS_META.NONE;
}

/**
 * Practice-district updates apply only to doctor profiles linked to a non-rejected DoctorApplication.
 * Profiles provisioned without an application (applicationStatus == null) return 409 PRACTICE_DISTRICT_UNSUPPORTED.
 */
export function canEditPracticeDistrict(profile) {
  if (!profile) {
    return { allowed: false, code: 'NO_PROFILE', reason: 'Doctor profile is not loaded yet.' };
  }
  if (profile.applicationStatus === 'REJECTED') {
    return {
      allowed: false,
      code: 'REJECTED_APPLICATION',
      reason: 'Practice district cannot be updated because this doctor application was rejected.',
    };
  }
  if (profile.applicationStatus == null) {
    return {
      allowed: false,
      code: 'PRACTICE_DISTRICT_UNSUPPORTED',
      reason: 'Registered practice district editing is available only for profiles created through a doctor registration application.',
    };
  }
  return { allowed: true, code: null, reason: '' };
}

export function canManagePracticeOfferings(profile) {
  return Boolean(profile) && profile.applicationStatus !== 'REJECTED';
}

export function formatFeeInr(amount) {
  if (amount == null || amount === '') {
    return 'Not set';
  }
  const numeric = Number(amount);
  if (!Number.isFinite(numeric) || numeric < 0) {
    return 'Not set';
  }
  return `₹${numeric.toFixed(2)}`;
}

export function toFeeInputString(amount) {
  if (amount == null || amount === '') {
    return '';
  }
  return String(amount);
}

export function findStateOptionByCode(directory, stateCode) {
  if (!Array.isArray(directory) || !stateCode) return null;
  const target = Number(stateCode);
  return directory.find((state) => state.code === target) || null;
}

export function findStateOptionByName(directory, stateName) {
  if (!Array.isArray(directory) || !stateName) return null;
  const normalized = stateName.trim().toLowerCase();
  if (!normalized) return null;
  return directory.find((state) => state.name.trim().toLowerCase() === normalized) || null;
}

export function findDistrictsForStateName(directory, stateName) {
  return findStateOptionByName(directory, stateName)?.districts ?? [];
}

export function findDistrictByCode(directory, districtCode) {
  if (!Array.isArray(directory) || !districtCode) return null;
  const target = Number(districtCode);
  for (const state of directory) {
    const match = state.districts?.find((d) => d.code === target);
    if (match) {
      return {
        stateCode: state.code,
        stateName: state.name,
        districtCode: match.code,
        districtName: match.name,
      };
    }
  }
  return null;
}

export function clinicToFormValues(clinic) {
  if (!clinic) {
    return { ...EMPTY_CLINIC_FORM };
  }
  return {
    clinicName: clinic.clinicName ?? '',
    addressLine1: clinic.addressLine1 ?? '',
    addressLine2: clinic.addressLine2 ?? '',
    locality: clinic.locality ?? '',
    city: clinic.city ?? '',
    state: clinic.state ?? '',
    postalCode: clinic.postalCode ?? '',
    contactPhone: clinic.contactPhone ?? '',
    inClinicFee: toFeeInputString(clinic.inClinicFee),
    active: Boolean(clinic.active),
    lgdDistrictCode: clinic.lgdDistrictCode != null ? String(clinic.lgdDistrictCode) : '',
  };
}

/**
 * Lightweight UI completeness check only; canonical state, 6-digit PIN, phone format,
 * decimal precision, and LGD district membership are enforced authoritatively by the backend.
 */
export function validateClinicFormCompleteness(form) {
  const errors = {};
  for (const [field, message] of REQUIRED_CLINIC_FIELDS) {
    if (!String(form?.[field] ?? '').trim()) {
      errors[field] = message;
    }
  }
  const rawFee = String(form?.inClinicFee ?? '').trim();
  if (!rawFee) {
    errors.inClinicFee = 'In-clinic consultation fee is required.';
  } else {
    const feeNum = Number(rawFee);
    if (!Number.isFinite(feeNum) || feeNum < 0) {
      errors.inClinicFee = 'Enter a non-negative consultation fee (0 or higher).';
    }
  }
  return errors;
}

export function validateVideoFeeCompleteness(rawFee) {
  const trimmed = String(rawFee ?? '').trim();
  if (!trimmed) {
    return 'Video consultation fee is required.';
  }
  const numeric = Number(trimmed);
  if (!Number.isFinite(numeric) || numeric < 0) {
    return 'Enter a non-negative video fee (0 or higher).';
  }
  return '';
}

export function validatePracticeDistrictCompleteness(stateCode, districtCode) {
  const errors = {};
  if (!String(stateCode ?? '').trim()) {
    errors.practiceStateCode = 'Select a practice State / Union Territory.';
  }
  if (!String(districtCode ?? '').trim()) {
    errors.practiceDistrictCode = 'Select a practice LGD district.';
  }
  return errors;
}

export function buildClinicRequestPayload(form) {
  const trimmedLine2 = String(form.addressLine2 ?? '').trim();
  const parsedDistrict = String(form.lgdDistrictCode ?? '').trim();
  return {
    clinicName: String(form.clinicName ?? '').trim(),
    addressLine1: String(form.addressLine1 ?? '').trim(),
    addressLine2: trimmedLine2 || null,
    locality: String(form.locality ?? '').trim(),
    city: String(form.city ?? '').trim(),
    state: String(form.state ?? '').trim(),
    postalCode: String(form.postalCode ?? '').trim(),
    contactPhone: String(form.contactPhone ?? '').trim(),
    inClinicFee: Number(String(form.inClinicFee ?? '').trim()),
    active: Boolean(form.active),
    lgdDistrictCode: parsedDistrict ? Number(parsedDistrict) : null,
  };
}

/**
 * Builds a sparse PATCH payload containing only fields modified compared to the existing clinic.
 * When location identity fields (state/city/locality/postalCode) change without an explicit district selection,
 * omitting lgdDistrictCode lets the backend clear stale district associations unless the doctor picks one.
 */
export function buildClinicPatchPayload(initialClinic, form) {
  const initial = clinicToFormValues(initialClinic);
  const full = buildClinicRequestPayload(form);
  const patch = {};

  if (full.clinicName !== initial.clinicName.trim()) patch.clinicName = full.clinicName;
  if (full.addressLine1 !== initial.addressLine1.trim()) patch.addressLine1 = full.addressLine1;
  if ((full.addressLine2 ?? '') !== initial.addressLine2.trim()) {
    patch.addressLine2 = full.addressLine2 ?? '';
  }
  if (full.locality !== initial.locality.trim()) patch.locality = full.locality;
  if (full.city !== initial.city.trim()) patch.city = full.city;
  if (full.state !== initial.state.trim()) patch.state = full.state;
  if (full.postalCode !== initial.postalCode.trim()) patch.postalCode = full.postalCode;
  if (full.contactPhone !== initial.contactPhone.trim()) patch.contactPhone = full.contactPhone;

  const initialFee = initial.inClinicFee.trim() === '' ? null : Number(initial.inClinicFee.trim());
  if (initialFee == null || full.inClinicFee !== initialFee) {
    patch.inClinicFee = full.inClinicFee;
  }
  if (full.active !== initial.active) {
    patch.active = full.active;
  }

  const initialDistrict = initial.lgdDistrictCode ? Number(initial.lgdDistrictCode) : null;
  const addressFieldsChanged = patch.locality !== undefined
    || patch.city !== undefined
    || patch.postalCode !== undefined;
  const locationChanged = addressFieldsChanged || patch.state !== undefined;
  if (full.lgdDistrictCode != null && (full.lgdDistrictCode !== initialDistrict || locationChanged)) {
    patch.lgdDistrictCode = full.lgdDistrictCode;
  } else if (full.lgdDistrictCode == null && initialDistrict != null && !addressFieldsChanged) {
    patch.clearLgdDistrict = true;
  }

  return patch;
}

export async function parsePracticeApiError(error, fallback) {
  const details = await parseApiErrorDetails(error);
  const { status, code, message, errors } = details;
  let summary = message || fallback;

  if (status === 401) {
    summary = 'Your session has expired. Please sign in again to continue.';
  } else if (status === 403) {
    summary = message || 'You do not have permission to update this doctor profile.';
  } else if (status === 409 && code === 'PRACTICE_DISTRICT_UNSUPPORTED') {
    summary = message || 'Registered practice district can only be updated for profiles created with a doctor application.';
  } else if (status === 400 && errors && !message) {
    summary = Object.values(errors).join(' ');
  } else if (status === 400 && errors && message === 'Validation failed') {
    summary = 'Please fix the highlighted fields below.';
  }

  return {
    status,
    code,
    message: summary,
    fieldErrors: errors || {},
  };
}
