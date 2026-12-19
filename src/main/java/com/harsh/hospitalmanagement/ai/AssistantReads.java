package com.harsh.hospitalmanagement.ai;

import com.harsh.hospitalmanagement.repository.BillRepository;
import com.harsh.hospitalmanagement.service.AppointmentSlotService;
import com.harsh.hospitalmanagement.service.LgdDistrictDirectory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

@Service
class AssistantReads {
    private final BillRepository bills;
    private final AppointmentSlotService slots;
    private final Clock clock;

    AssistantReads(BillRepository bills, AppointmentSlotService slots,
                   @Value("${hms.scheduling.zone-id:Asia/Kolkata}") String zone) {
        this.bills = bills;
        this.slots = slots;
        this.clock = Clock.system(ZoneId.of(zone));
    }

    static boolean billQuestion(String text) {
        return text.strip().toLowerCase(Locale.ROOT).matches(
            "(?U)(show |show me |view )?(my |mere |mera |मेरे |मेरा )?(recent |latest )?(bills?|invoices?|बिल)( status| history| dikhao| दिखाओ)?[?!.]*");
    }

    @Transactional(readOnly = true)
    public String bills(Long userId, int lang) {
        var rows = bills.findTop3ByPatient_User_IdOrderByIssuedAtDescIdDesc(userId);
        if (rows.isEmpty()) return List.of("No bills found.", "Koi bill nahi mila.", "कोई बिल नहीं मिला।").get(lang);
        return List.of("Recent bills", "Aapke recent bills", "हाल के बिल").get(lang) + "\n"
                + rows.stream().map(b -> b.getIssuedAt().toLocalDate() + " · " + b.getCurrency()
                    + " " + b.getAmount() + " · " + b.getStatus()).collect(Collectors.joining("\n"));
    }

    @Transactional(readOnly = true)
    public String availability(Long doctorId, String city, String mode, boolean tomorrow, int lang) {
        LocalDate date = LocalDate.now(clock).plusDays(tomorrow ? 1 : 0);
        var cities = city == null ? Set.<String>of() : LgdDistrictDirectory.locationAliases(city);
        String offers = slots.getDiscoverableOffers(doctorId, date).stream()
                .filter(s -> mode == null || mode.equals(s.getConsultationMode().name()))
                .filter(s -> city == null || s.getLocation() == null && s.getConsultationMode().name().equals("VIDEO")
                        || s.getLocation() != null && !Collections.disjoint(cities, LgdDistrictDirectory.locationAliases(s.getLocation().getCity())))
                .map(s -> s.getStartTime() + " " + s.getConsultationMode()).distinct().limit(3)
                .collect(Collectors.joining(", "));
        return date + " (" + clock.getZone() + ") · " + (offers.isEmpty()
                ? List.of("No open slots", "Koi slot khali nahi hai", "कोई स्लॉट खाली नहीं है").get(lang) : offers);
    }
}
