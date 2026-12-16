package com.harsh.hospitalmanagement.ai;

import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.service.DoctorDiscoveryService;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
class PortalAssistant {
    private final GroqPlanner planner;
    private final SpecializationRepository specialties;
    private final DoctorDiscoveryService doctors;
    private final FaqChatbot faq;

    PortalAssistant(GroqPlanner planner, SpecializationRepository specialties,
                    DoctorDiscoveryService doctors, FaqChatbot faq) {
        this.planner = planner;
        this.specialties = specialties;
        this.doctors = doctors;
        this.faq = faq;
    }

    AiResponse reply(String input, String appointments) {
        String text = input.toLowerCase(Locale.ROOT);
        int lang = PortalPlan.language(text);
        String local = faq.answer(input);
        if (local.equals(FaqChatbot.EMERGENCY_RESPONSE))
            return new AiResponse(local, AiResponseSource.EMERGENCY_ESCALATION);
        if (local.startsWith("I cannot diagnose") || text.matches("(?s).*(दवा|इलाज|दर्द|बुखार|dawai|dava|bukhar|dard).*"))
            return guide(faq.answer("medicine"));
        if (text.matches("(?s).*(reschedul|rebook|move appointment|change appointment).*"))
            return guide(faq.answer("reschedule appointment"));
        var topics = PortalPlan.topics(text);
        if (appointments != null && topics.contains(PortalPlan.Step.STATUS))
            return guide(PortalPlan.render(List.of(PortalPlan.Step.STATUS), lang) + "\n\n" + appointments);
        String directory = directory(text, lang);
        if (directory != null) return guide(directory);
        if (topics.isEmpty()) return guide(local);
        if (topics.size() == 1) return guide(PortalPlan.render(topics, lang));
        var selected = planner.plan(topics);
        if (selected.isEmpty()) return guide(PortalPlan.render(topics, lang));
        // All persisted prose comes from the local guide. No provider-written text is stored.
        return guide("Groq • ClinicGrid\n" + PortalPlan.render(selected, lang));
    }

    private static AiResponse guide(String answer) {
        return new AiResponse(answer, AiResponseSource.FAQ_FALLBACK);
    }

    private String directory(String text, int lang) {
        if (!text.matches("(?Us).*\\b(doctor[s]?|find|search|dikhao|chahiye|specialist|[a-z]+ologist[s]?|डॉक्टर|खोजें)\\b.*")) return null;
        try {
            for (var spec : specialties.findAllByOrderByNameAsc()) {
                String name = spec.getName().strip().toLowerCase(Locale.ROOT);
                if (name.isBlank()) continue;
                String alias = name.endsWith("ology") ? name.substring(0, name.length()-1) + "ists?" : Pattern.quote(name);
                if (!Pattern.compile("(?U)\\b(?:" + Pattern.quote(name) + "|" + alias + ")\\b").matcher(text).find()) continue;
                String mode = text.contains("video") || text.contains("वीडियो") ? "VIDEO" : null;
                String names = doctors.discoverDoctors(spec.getId(), null, mode).stream()
                    .limit(3).map(d -> d.displayName()).collect(Collectors.joining(", "));
                String scope = List.of("All locations", "Sabhi locations", "सभी स्थान").get(lang);
                return scope + " · " + spec.getName() + (mode == null ? "" : " · Video") + "\n"
                    + (names.isBlank() ? List.of("No matches.", "Koi doctor nahi mila.", "कोई डॉक्टर नहीं मिला।").get(lang) : names)
                    + "\n" + PortalPlan.render(List.of(PortalPlan.Step.SLOTS), lang);
            }
        } catch (RuntimeException unavailable) {
            return PortalPlan.render(List.of(PortalPlan.Step.FIND), lang);
        }
        return null;
    }
}
