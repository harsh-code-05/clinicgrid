import { useCallback, useEffect, useRef, useState } from 'react';
import api from '../api/axios';
import { isDate, isUuid, requireV2SlotOffers } from '../api/responseValidation';
import { RequestSequencer, executeSequencedRequest } from '../utils/requestSequencer';

function emptySelection(doctorId, date) {
  return {
    doctorId, date, status: doctorId && isDate(date) ? 'loading' : 'idle',
    slots: [], selectedSlotId: null, offerReplaced: false,
  };
}

export default function usePatientSlots(draft, today) {
  const [initial] = useState(() => ({
    doctorId: String(draft?.selectedDoctorId ?? ''),
    date: draft?.selectedDate ?? today,
    slotId: draft?.selectedSlotId != null && draft?.selectedSlotId !== '' ? Number(draft.selectedSlotId) : null,
    offerVersion: isUuid(draft?.selectedOfferVersion) ? String(draft.selectedOfferVersion) : null,
  }));
  const [selection, setSelection] = useState(() => emptySelection(initial.doctorId, initial.date));
  // Event handlers can run before React commits the next render.
  const current = useRef(selection);
  const [sequencer] = useState(() => new RequestSequencer());

  const commit = useCallback((next) => {
    current.current = next;
    setSelection(next);
  }, []);

  const requestSlots = useCallback((pending, slotToRestore = null, versionToRestore = null) => {
    const { doctorId, date } = pending;
    return executeSequencedRequest(sequencer, async (signal) => {
      const response = await api.get(`/v2/discovery/doctors/${doctorId}/slots`, {
        params: { date },
        signal,
      });
      return requireV2SlotOffers(response, date);
    }, {
      onSuccess: (slots) => {
        const hasExactMatch = slotToRestore != null && versionToRestore != null
          && slots.some((slot) => slot.slotId === slotToRestore && slot.offerVersion === versionToRestore);
        const offerWasReplaced = slotToRestore != null && !hasExactMatch;
        commit({
          ...pending,
          status: 'ready',
          slots,
          selectedSlotId: hasExactMatch ? slotToRestore : null,
          offerReplaced: offerWasReplaced,
        });
      },
      onError: () => commit({ ...pending, status: 'error', offerReplaced: false }),
    });
  }, [commit, sequencer]);

  useEffect(() => {
    sequencer.mount();
    const pending = emptySelection(initial.doctorId, initial.date);
    if (pending.status === 'loading') requestSlots(pending, initial.slotId, initial.offerVersion);
    return () => sequencer.dispose();
  }, [initial, requestSlots, sequencer]);

  const loadSlots = useCallback((doctorId, date) => {
    if (!sequencer.isMounted) return;
    const pending = emptySelection(doctorId, date);
    commit(pending);
    if (pending.status === 'idle') {
      sequencer.cancelActive();
      return;
    }
    return requestSlots(pending);
  }, [commit, requestSlots, sequencer]);

  const selectDoctor = useCallback((doctorId) => loadSlots(doctorId, current.current.date), [loadSlots]);
  const selectDate = useCallback((date) => loadSlots(current.current.doctorId, date), [loadSlots]);
  const refreshSlots = useCallback(() => loadSlots(current.current.doctorId, current.current.date), [loadSlots]);

  const selectSlot = useCallback((slotId) => {
    if (!sequencer.isMounted) return;
    const latest = current.current;
    if (slotId === null || latest.slots.some((slot) => slot.slotId === slotId)) {
      commit({ ...latest, selectedSlotId: slotId, offerReplaced: false });
    }
  }, [commit, sequencer]);

  function getCurrentSlot(doctorId, date, slotId) {
    const latest = current.current;
    if (latest.status !== 'ready' || latest.doctorId !== doctorId || latest.date !== date
        || latest.selectedSlotId !== slotId) return undefined;
    return latest.slots.find((slot) => slot.slotId === slotId && slot.date === date && Boolean(slot.offerVersion));
  }

  return { selection, selectDoctor, selectDate, refreshSlots, selectSlot, getCurrentSlot };
}
