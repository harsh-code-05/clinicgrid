package com.harsh.hospitalmanagement.ai;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Only enum constants can cross the inference boundary. */
final class PortalPlan {
    enum Step {
        FIND("doctor|doctors|specialist|find|search|dhundo|dikhao|डॉक्टर|खोजें",
            "In Book Appointment, filter by specialty and select a doctor.",
            "Book Appointment mein specialty se doctor chunein.",
            "Book Appointment में विशेषज्ञता से डॉक्टर चुनें।"),
        BOOK("book|booking|reserve|appointment|appointments|अपॉइंटमेंट|बुक",
            "Complete My Profile. In Book Appointment choose a doctor, date and slot, enter the reason and confirm.",
            "My Profile complete karein. Book Appointment mein doctor, date aur slot chunein, reason likhein aur confirm karein.",
            "My Profile पूरा करें। Book Appointment में डॉक्टर, तारीख और समय चुनें, कारण लिखें और पुष्टि करें।"),
        SLOTS("slot|slots|time|timing|available|availability|खाली|समय|स्लॉट",
            "Select a date in Book Appointment to see current slots. Try another date if none appear.",
            "Book Appointment mein date select karke slots dekhein. Slot na mile toh doosri date try karein.",
            "Book Appointment में तारीख चुनकर समय देखें। स्लॉट न मिले तो दूसरी तारीख चुनें।"),
        CANCEL("cancel|cancellation|cancelled|हटाना|रद्द",
            "In My Appointments, open a confirmed booking. Choose Cancel Appointment and confirm only if you want to cancel.",
            "My Appointments mein confirmed booking kholein. Cancel Appointment tabhi confirm karein jab booking hatani ho.",
            "My Appointments में पक्की बुकिंग खोलें। रद्द करना हो तभी Cancel Appointment की पुष्टि करें।"),
        STATUS("status|upcoming|next|kab|कब|स्थिति",
            "Open My Appointments to check your booking and its status.",
            "Booking ka status My Appointments mein dekhein.",
            "बुकिंग की स्थिति My Appointments में देखें।"),
        VIDEO("video|webrtc|वीडियो",
            "Open your confirmed video booking in My Appointments. Join when available and allow camera and microphone access.",
            "My Appointments mein confirmed video booking kholein. Join ka option milne par camera aur mic allow karein.",
            "My Appointments में पक्की वीडियो बुकिंग खोलें। Join उपलब्ध होने पर कैमरा और माइक की अनुमति दें।"),
        PROFILE("profile|प्रोफाइल|प्रोफ़ाइल",
            "Open My Profile to review your patient details.",
            "Apni details My Profile mein dekhein.",
            "अपनी जानकारी My Profile में देखें।");
        final Pattern pattern;
        final List<String> help;
        Step(String keywords, String... help) {
            pattern = Pattern.compile("(?U)\\b(?:" + keywords + ")\\b");
            this.help = List.of(help);
        }
    }

    static List<Step> topics(String input) {
        String text = input.toLowerCase(Locale.ROOT);
        List<Step> steps = new ArrayList<>();
        for (Step step : Step.values()) if (step.pattern.matcher(text).find()) steps.add(step);
        if (steps.size() > 1 && !text.matches("(?s).*(?:\\bbook\\b|reserve|बुक).*")) steps.remove(Step.BOOK);
        if (steps.contains(Step.BOOK) && text.matches("(?s).*(?:my appointments?|meri appointment|मेरी अपॉइंटमेंट).*")
                && !text.contains("book")) {
            steps.remove(Step.BOOK);
            steps.add(Step.STATUS);
        }
        if (steps.contains(Step.CANCEL)) {
            steps.remove(Step.BOOK);
            steps.remove(Step.STATUS);
        }
        return List.copyOf(steps);
    }

    static int language(String text) {
        if (text.matches("(?s).*\\p{IsDevanagari}.*")) return 2;
        return text.toLowerCase(Locale.ROOT).matches("(?s).*\\b(kitne|kitni|iske|iska|iski|lakshan|bukhar|mere|kaise|karu|kru|kare|karna|krna|hai|chahiye|mujhe|dikhao|kab|meri|mera|kya|mein|kro|batao|btao)\\b.*") ? 1 : 0;
    }

    static List<Step> validate(String response, List<Step> allowed) {
        if (response == null || response.length() > 100) return List.of();
        try {
            var plan = Arrays.stream(response.strip().split(",", -1)).map(String::strip).map(Step::valueOf).toList();
            if (plan.size() > 3 || !allowed.containsAll(plan) || plan.stream().distinct().count() != plan.size()) return List.of();
            if (allowed.contains(Step.CANCEL) && !plan.contains(Step.CANCEL)) return List.of();
            return plan;
        } catch (IllegalArgumentException invalid) {
            return List.of();
        }
    }

    static String render(List<Step> plan, int language) {
        return plan.stream().map(step -> step.help.get(language)).collect(Collectors.joining("\n\n"));
    }
}
