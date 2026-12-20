package com.harsh.hospitalmanagement.ai;

import com.harsh.hospitalmanagement.entity.*;
import com.harsh.hospitalmanagement.enums.*;
import com.harsh.hospitalmanagement.repository.BillRepository;
import com.harsh.hospitalmanagement.service.AppointmentSlotService;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AssistantReadsTest {
    private final BillRepository bills = mock(BillRepository.class);
    private final AppointmentSlotService slots = mock(AppointmentSlotService.class);
    private final AssistantReads reads = new AssistantReads(bills, slots, "Asia/Kolkata");

    @Test void slotsMatchDoctorModeAndCity() {
        var offer = new AppointmentSlot();
        offer.setStartTime(LocalTime.NOON);
        offer.setConsultationMode(ConsultationMode.IN_CLINIC);
        var clinic = new DoctorLocation();
        clinic.setCity("Kanpur Nagar");
        offer.setLocation(clinic);
        when(slots.getDiscoverableOffers(eq(4L), any())).thenReturn(List.of(offer));
        assertThat(reads.availability(4L, "kanpur", null, true, 0)).contains("12:00 IN_CLINIC");
        verify(slots).getDiscoverableOffers(4L, LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(1));
        assertThat(reads.availability(4L, "Delhi", null, false, 0)).contains("No open slots");
        assertThat(reads.availability(4L, "Kanpur", "VIDEO", false, 0)).contains("No open slots");
    }

    @Test void billSummaryExcludesPaymentReferences() {
        var bill = new Bill();
        bill.setIssuedAt(LocalDateTime.now());
        bill.setStatus(BillStatus.PAID);
        bill.setAmount(BigDecimal.TEN);
        bill.setPaymentReference("PRIVATE");
        when(bills.findTop3ByPatient_User_IdOrderByIssuedAtDescIdDesc(7L)).thenReturn(List.of(bill));
        assertThat(reads.bills(7L, 0)).contains("INR 10", "PAID").doesNotContain("PRIVATE");
        assertThat(reads.bills(8L, 0)).contains("No bills");
    }
}
