export const DEFAULT_SCHEDULING_ZONE = 'Asia/Kolkata';

function isValidTimeZone(zoneId) {
  if (typeof zoneId !== 'string' || !zoneId.trim()) {
    return false;
  }
  try {
    new Intl.DateTimeFormat('en-US', { timeZone: zoneId.trim() });
    return true;
  } catch {
    return false;
  }
}

function initialSchedulingZone() {
  const configured = typeof import.meta !== 'undefined' ? import.meta.env?.VITE_SCHEDULING_ZONE_ID : undefined;
  return isValidTimeZone(configured) ? configured.trim() : DEFAULT_SCHEDULING_ZONE;
}

let activeSchedulingZone = initialSchedulingZone();

export function configureSchedulingZone(zoneId) {
  if (isValidTimeZone(zoneId)) {
    activeSchedulingZone = zoneId.trim();
  }
  return activeSchedulingZone;
}

export function getSchedulingZone() {
  return activeSchedulingZone;
}

/**
 * Returns today's calendar date (YYYY-MM-DD) in the backend scheduling time zone
 * rather than relying on the browser's local clock across midnight boundaries.
 */
export function getSchedulingTodayIso(timeZone = activeSchedulingZone, now = new Date()) {
  try {
    const parts = new Intl.DateTimeFormat('en-US', {
      timeZone,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
    }).formatToParts(now);
    const year = parts.find((p) => p.type === 'year')?.value;
    const month = parts.find((p) => p.type === 'month')?.value;
    const day = parts.find((p) => p.type === 'day')?.value;
    if (year && month && day) {
      return `${year}-${month}-${day}`;
    }
  } catch {
    // Fall back to local date components only when Intl timeZone is unsupported.
  }
  const year = now.getFullYear();
  const month = String(now.getMonth() + 1).padStart(2, '0');
  const day = String(now.getDate()).padStart(2, '0');
  return `${year}-${month}-${day}`;
}

export function addDaysIso(isoDate, days) {
  if (typeof isoDate !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(isoDate)) {
    return isoDate;
  }
  const baseMs = Date.parse(`${isoDate}T00:00:00Z`);
  if (!Number.isFinite(baseMs)) {
    return isoDate;
  }
  const target = new Date(baseMs + days * 86400000);
  return target.toISOString().slice(0, 10);
}
