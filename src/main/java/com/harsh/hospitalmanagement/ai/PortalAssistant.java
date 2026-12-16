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
        var request = PortalRequest.from(text, topics, lang);
        String reply = planner.respond(request);
        if (reply != null && !reply.isBlank()) return guide(PortalRequest.PREFIX + reply);
        if (request.kind() == PortalRequest.Kind.IDENTITY || request.kind() == PortalRequest.Kind.HELLO)
            return guide(List.of("Hi! I'm ClinicGrid's AI assistant. I'm using the local guide right now. Need help finding a doctor or booking a visit?",
                    "Namaste! Main ClinicGrid ka AI assistant hoon. Abhi local guide se help kar raha hoon. Doctor dhundhna hai ya appointment book karni hai?",
                    "नमस्ते! मैं ClinicGrid का AI सहायक हूँ। अभी स्थानीय गाइड उपलब्ध है। डॉक्टर खोजने या अपॉइंटमेंट लेने में मदद चाहिए?").get(lang));
        return guide(topics.isEmpty() ? local : PortalPlan.render(topics, lang));
    }

    private static AiResponse guide(String answer) {
        return new AiResponse(answer, AiResponseSource.FAQ_FALLBACK);
    }

    private static final Pattern CITY = Pattern.compile(
        "(?U)\\b(?:in|near|from) +([\\p{L}\\p{M}]+(?: +[\\p{L}\\p{M}]+){0,3})[?.! ]*$");

    private static String guideCity(int lang) {
        return List.of("Please include the specialty and city, for example, cardiologist in Mumbai.",
            "Specialty aur city saath likhein, jaise cardiologist in Mumbai.",
            "विशेषज्ञता और शहर साथ लिखें, जैसे cardiologist in Mumbai.").get(lang);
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
                var location = CITY.matcher(text);
                String city = location.find() ? location.group(1).replaceFirst(" +please$", "") : null;
                if ("me".equals(city) || "my area".equals(city)
                        || (city == null && text.matches("(?Us).*\\b(in|near|from|nearby|mein|में)\\b.*")))
                    return guideCity(lang);
                String names = doctors.discoverDoctors(spec.getId(), city, mode).stream()
                    .limit(3).map(d -> d.displayName()).collect(Collectors.joining(", "));
                String scope = city == null ? List.of("All locations", "Sabhi locations", "सभी स्थान").get(lang)
                    : Character.toUpperCase(city.charAt(0)) + city.substring(1);
                String header = scope + " · " + spec.getName() + (mode == null ? "" : " · Video") + "\n";
                if (names.isBlank()) return header + List.of(
                    "I couldn't find a matching doctor on ClinicGrid. Try another city or check the specialty in Book Appointment.",
                    "ClinicGrid par matching doctor nahi mila. Dusri city try karein ya Book Appointment mein specialty check karein.",
                    "ClinicGrid पर कोई डॉक्टर नहीं मिला। दूसरा शहर आज़माएँ या Book Appointment में विशेषज्ञता जाँचें।").get(lang);
                String ranking = text.matches("(?Us).*\\b(best|top|highest|सबसे)\\b.*")
                    ? List.of("I can't rank doctors by quality. Here are matching doctors.",
                        "Main doctors ki ranking nahi kar sakta. Ye matching doctors hain.",
                        "मैं डॉक्टरों की रैंकिंग नहीं कर सकता। ये खोज के परिणाम हैं।").get(lang) + "\n" : "";
                return ranking + header + names
                    + "\n" + PortalPlan.render(List.of(PortalPlan.Step.SLOTS), lang);
            }
        } catch (RuntimeException unavailable) {
            return PortalPlan.render(List.of(PortalPlan.Step.FIND), lang);
        }
        return null;
    }
}
