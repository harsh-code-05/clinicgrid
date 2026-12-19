package com.harsh.hospitalmanagement.ai;

import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.service.DoctorDiscoveryService;
import org.springframework.stereotype.Component;
import com.harsh.hospitalmanagement.service.LgdDistrictDirectory;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
class PortalAssistant {
    private final GroqPlanner planner;
    private final SpecializationRepository specialties;
    private final DoctorDiscoveryService doctors;
    private final FaqChatbot faq;
    private final AssistantReads reads;

    PortalAssistant(GroqPlanner planner, SpecializationRepository specialties,
                    DoctorDiscoveryService doctors, FaqChatbot faq) {
        this(planner, specialties, doctors, faq, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    PortalAssistant(GroqPlanner planner, SpecializationRepository specialties,
                    DoctorDiscoveryService doctors, FaqChatbot faq, AssistantReads reads) {
        this.reads = reads;
        this.planner = planner;
        this.specialties = specialties;
        this.doctors = doctors;
        this.faq = faq;
    }

    AiResponse reply(String input, String appointments) {
        String text = normalize(input);
        int lang = PortalPlan.language(input);
        String local = faq.answer(input);
        if (local.equals(FaqChatbot.EMERGENCY_RESPONSE))
            return new AiResponse(local, AiResponseSource.EMERGENCY_ESCALATION);
        if (local.startsWith("I cannot diagnose") || text.matches("(?s).*(दवा|इलाज|दर्द|बुखार|dawai|dava|bukhar|dard).*"))
            return guide(faq.answer("medicine"));
        if (text.matches("(?s).*(reschedul|rebook|move appointment|change appointment).*"))
            return guide(faq.answer("reschedule appointment"));
        if (text.matches("(?U)(?:i am|i'm|my name is|mera naam|मेरा नाम) [\\p{L}\\p{M}]+(?: hai| है)?") && !text.matches("i am (sick|ill|unwell|hurt|dizzy|pregnant|bleeding|depressed|anxious|tired|dying)"))
            return guide(List.of("Nice to meet you! How can I help you today?",
                    "Aapse milkar achha laga! Kaise madad karun?", "आपसे मिलकर अच्छा लगा! कैसे मदद करूँ?").get(lang));
        if (text.matches("(?Us).*(?:can you|could you|please|mere liye|मेरे लिए).*\\b(?:schedule|book|बुक)\\b.*")
                && !text.contains("cancel"))
            return guide(List.of("I can guide you, but I can't book on your behalf.",
                    "Main steps bata sakta hoon. Booking aapko khud confirm karni hogi.",
                    "मैं तरीका बता सकता हूँ। बुकिंग आपको खुद कन्फर्म करनी होगी।").get(lang)
                    + "\n" + PortalPlan.render(List.of(PortalPlan.Step.BOOK), lang));
        var topics = PortalPlan.topics(text);
        if (!topics.contains(PortalPlan.Step.CANCEL) && text.matches("(?s).*(join|connect).*video.*|.*video.*(join|connect).*"))
            topics = List.of(PortalPlan.Step.VIDEO);
        if (appointments != null && topics.contains(PortalPlan.Step.STATUS))
            return guide(PortalPlan.render(List.of(PortalPlan.Step.STATUS), lang) + "\n\n" + appointments);
        boolean tomorrow = text.matches("(?Us).*\\b(tomorrow|kal|कल)\\b.*");
        String lookup = text.replaceAll("(?U)\\b(today|tomorrow|aaj|kal|आज|कल|available|availability|slots?)\\b", " ")
                .replaceAll(" +", " ").strip();
        String directory = directory(normalize(lookup), lang, tomorrow);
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

    private static final Pattern SPECIALTY_PHRASE = Pattern.compile(
            "(?U)\\b(?:eye|eyes|child|children|kids|kidney|brain|lung|lungs|stomach|hormone|bone|bones|"
            + "aankh|bachchon|haddi|आंख|आँख|बच्चों|हड्डी)(?: ka| ke| के| का)? (?:doctor|specialist)\\b");
    private static final Set<String> DIRECTORY_LABELS = Set.of("ophthalmology", "pediatrics", "neurology",
            "nephrology", "pulmonology", "gastroenterology", "endocrinology", "gynecology", "orthopedics");

    static final String DIRECTORY = "ClinicGrid directory\n";
    private static final Pattern LEADING_CITY = Pattern.compile(
        "(?U)^(?:(?:show me|find|search|mujhe|in) )?([\\p{L}\\p{M}]+(?: [\\p{L}\\p{M}]+){0,3}?) (?:mein |me |में |ke )?(?:best |top )?([a-z]+ologists?)\\b(.*)$");

    static String normalize(String input) {
        String q = clean(input).replaceAll("\\s+", " ")
                .replaceAll("(?U)\\b([a-z]{3,}ologis)\\b", "$1t")
                .replaceAll("(?U)\\b(?:heart specialist|heart doctor|कार्डियोलॉजिस्ट|हृदय रोग विशेषज्ञ)\\b", "cardiologist")
                .replaceAll("(?U)\\b(?:skin specialist|skin doctor|त्वचा विशेषज्ञ)\\b", "dermatologist")
                .replaceAll("(?U)\\b(?:डॉक्टर|चाहिए|दिखाओ)\\b", "doctor");
        // Keep consultation mode outside the city capture, including in short replies.
        if (q.endsWith(" video") && q.contains(" in "))
            q = "video " + q.substring(0, q.length() - 6);
        q = q.replaceFirst("(?U)^([a-z]+ologists?)(?: doctor)?+ (?!near |in |from )([\\p{L}\\p{M}]+(?: [\\p{L}\\p{M}]+){0,2}) (?:mein|me|में)(?: dikhao| chahiye| doctor)?$", "$1 in $2");
        q = q.replaceFirst("(?U)^([\\p{L}\\p{M} ]{1,60}?) (?:me|mein|में) ([a-z]+) (?:ke )?(?:kitne|kitney|कितने) doctors?(?: hai| hain| हैं)?$",
                "how many $2 doctors in $1");
        var m = LEADING_CITY.matcher(q);
        if (m.matches() && !CITY.matcher(q).find()
                && !m.group(1).matches(".*\\b(show|me|find|search|doctor|want|need|a|the|an|top|best|good|any|video|please|near|available|local|consult|see|book|my|is|for|looking|chahiye|mujhe)\\b.*"))
            return m.group(2) + m.group(3) + (q.contains("best ") ? " best" : "") + " in " + m.group(1);
        return q;
    }

    private static final Pattern CITY = Pattern.compile(
        "(?U)\\b(?:in|near|from) +([\\p{L}\\p{M}]+(?: +[\\p{L}\\p{M}]+){0,3})[?.! ]*$");

    private static final Pattern SHORT_CITY = Pattern.compile(
        "(?U)(?:(?:and|what about|how about|aur) +)?(?:in +([\\p{L}\\p{M}]+(?: +[\\p{L}\\p{M}]+){0,2})|([\\p{L}\\p{M}]+(?: +[\\p{L}\\p{M}]+){0,2}) +(?:mein|में))");
    private static String clean(String input) {
        return input.strip().toLowerCase(Locale.ROOT).replaceFirst("[ ?!.]+$", "");
    }

    static boolean followUp(String input) {
        String q = clean(input);
        return LgdDistrictDirectory.locationAliases(q).size() > 1 || q.matches("and video|video mein|वीडियो में|video me|video bhi|what about video|how do i book it|book it|how to book it|kaise book karu|how do i join it|how do i cancel it|explain again|phir se batao")
                || (!q.equals("greet me") && !q.equals("near me") && !q.equals("help me")
                    && SHORT_CITY.matcher(q).matches());
    }

    // Reconstruct only contiguous follow-ups locally. Never include chat text in PortalRequest.
    static String resolve(String input, List<String> newestFirst) {
        int i = 0;
        while (i < newestFirst.size() && followUp(newestFirst.get(i))) i++;
        if (i == newestFirst.size()) return input;
        String base = normalize(newestFirst.get(i));
        for (int j = i - 1; j >= -1; j--) {
            String q = clean(j < 0 ? input : newestFirst.get(j));
            if (q.matches("and video|video mein|वीडियो में|video me|video bhi|what about video"))
                base = base.startsWith("video ") ? base : "video " + base;
            else if (q.matches("how do i book it|book it|how to book it|kaise book karu")) base = "book appointment" + (base.contains("video") ? " video" : "");
            else if (q.equals("how do i join it")) base = "join video appointment";
            else if (q.equals("how do i cancel it")) base = "cancel appointment";
            else if (!q.equals("explain again") && !q.equals("phir se batao")) {
                var city = SHORT_CITY.matcher(LgdDistrictDirectory.locationAliases(q).size() > 1 ? "in " + q : q);
                if (!city.matches() || !base.matches("(?Us).*\\b(doctors?|[a-z]+ologists?|specialist)\\b.*")) return input;
                String place = city.group(1) == null ? city.group(2) : city.group(1);
                if (place.endsWith(" video")) {
                    place = place.substring(0, place.length() - 6);
                    if (!base.startsWith("video ")) base = "video " + base;
                }
                base = CITY.matcher(base).replaceFirst("").strip() + " in " + place;
            }
        }
        return base;
    }

    private static String guideCity(int lang) {
        return List.of("Please include the specialty and city, for example, cardiologist in Mumbai.",
            "Specialty aur city saath likhein, jaise cardiologist in Mumbai.",
            "विशेषज्ञता और शहर साथ लिखें, जैसे cardiologist in Mumbai.").get(lang);
    }

    private String directory(String text, int lang, boolean tomorrow) {
        if (!text.matches("(?Us).*\\b(doctor[s]?|find|search|dikhao|chahiye|specialist|[a-z]+ologist[s]?|डॉक्टर|खोजें)\\b.*")) return null;
        try {
            var phrase = SPECIALTY_PHRASE.matcher(text);
            if (phrase.find()) {
                String label = planner.specialty(phrase.group());
                if (label == null || !DIRECTORY_LABELS.contains(label)) return guideCity(lang);
                text = phrase.replaceFirst(label);
            }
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
                var matches = doctors.discoverDoctors(spec.getId(), city, mode);
                boolean count = text.matches(".*(how many|kitne|kitney|कितने).*");
                String names = matches.stream()
                    .limit(3).map(d -> {
                        String places = d.clinics().stream()
                            .filter(c -> c.city() != null && !c.city().isBlank())
                            .map(c -> c.city().strip() + (c.state() == null || c.state().isBlank() ? "" : ", " + c.state().strip()))
                            .distinct().collect(Collectors.joining(" / "));
                        String label = d.displayName() + (places.isEmpty() ? "" : " — " + places);
                        if (reads == null) return label;
                        try {
                            return label + "\n" + reads.availability(d.doctorId(), city, mode, tomorrow, lang);
                        } catch (RuntimeException unavailable) {
                            return label;
                        }
                    }).collect(Collectors.joining("\n"));
                String scope = city == null ? ""
                    : Character.toUpperCase(city.charAt(0)) + city.substring(1) + " · ";
                String header = DIRECTORY + scope + spec.getName() + (mode == null ? "" : " · Video") + "\n";
                if (count) {
                    String total = matches.size() + (matches.size() == DoctorDiscoveryService.MAX_DISCOVERY_RESULTS ? "+" : "");
                    header += List.of("Matching doctors", "ClinicGrid par matching doctors", "मिलने वाले डॉक्टर").get(lang)
                            + ": " + total + (matches.size() > 3 ? " (first 3 shown)" : "") + "\n";
                }
                if (names.isBlank()) return header + List.of(
                    "I couldn't find a matching doctor on ClinicGrid. Try another city or check the specialty in Book Appointment.",
                    "ClinicGrid par matching doctor nahi mila. Dusri city try karein ya Book Appointment mein specialty check karein.",
                    "ClinicGrid पर कोई डॉक्टर नहीं मिला। दूसरा शहर आज़माएँ या Book Appointment में विशेषज्ञता जाँचें।").get(lang);
                String ranking = text.matches("(?Us).*\\b(best|top|highest|सबसे)\\b.*")
                    ? List.of("I can't rank doctors by quality. Here are matching doctors.",
                        "Main doctors ki ranking nahi kar sakta. Ye matching doctors hain.",
                        "मैं डॉक्टरों की रैंकिंग नहीं कर सकता। ये खोज के परिणाम हैं।").get(lang) + "\n" : "";
                return header + ranking + names
                    + "\n" + PortalPlan.render(List.of(PortalPlan.Step.SLOTS), lang);
            }
        } catch (RuntimeException unavailable) {
            return PortalPlan.render(List.of(PortalPlan.Step.FIND), lang);
        }
        return null;
    }
}
