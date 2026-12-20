package com.harsh.hospitalmanagement.ai;

import java.util.*;
import java.util.regex.Pattern;

/** Only general educational vocabulary may cross the provider boundary.
 * Personal statements, unknown words, identifiers and numbers fail closed.
 * Follow-ups inherit a topic locally, never an old question or answer. */
final class HealthQuestion {
    private static final Pattern TOPIC = Pattern.compile(
        "(?U)\\b(insulin|इंसुलिन|diabetes|diabetic|hypertension|asthma|anemia|anaemia|migraine|fever|flu|cold|allergy|allergies|"
        + "cholesterol|blood pressure|blood sugar|bp|nutrition|exercise|hydration|sleep|heart disease|"
        + "thyroid|obesity|dengue|malaria|vaccination|vaccine|pneumonia|cancer|pcos|acne|stress|"
        + "bukhar|sugar|madhumeh|मधुमेह|डायबिटीज|बुखार|रक्तचाप|अस्थमा|दमा|नींद|तनाव|पोषण)\\b");
    private static final Pattern WORD = Pattern.compile(
        "what|why|when|how|does|do|are|is|a|an|the|of|in|and|or|between|difference|from|it|its|"
        + "about|explain|describe|tell|me|please|simple|terms|detail|more|common|general|can|be|"
        + "symptoms?|signs|causes?|risk|factors|types?|prevention|prevent|prevented|affect|health|benefits|"
        + "kya|kyu|kyun|kaise|hota|hoti|hai|hain|hote|iske|iska|iski|ke|ka|ki|se|aur|batao|btao|"
        + "badhta|badhti|badta|badti|ghatta|rises?|increases?|samjhao|lakshan|karan|bachav|mein|hindi|english|hinglish|"
        + "क्या|है|हैं|होता|होती|होते|क्यों|कैसे|लक्षण|कारण|और|बताओ|बताएं|बताइए|के|का|की|इसका|इसके|इसकी|बचाव|से|में|समझाएं");
    private static final Pattern UNSAFE = Pattern.compile(
        "(?iU)\\b(you have|you suffer|you are suffering|aapko|आपको|तुम्हें|आपकी बीमारी|diagnosis|your condition|diagnos\\w*|prescri\\w*|take|dosage|dose|tablet\\w*|capsules?|mg|mcg|"
        + "दवा|दवाइयाँ|दवाएं|खुराक|गोली|लेना|लीजिए|dawai|dava|goli|lo|lena|aapko hai|आपको है)\\b|\\d|@|https?:|www\\.");

    // Unknown words are never forwarded. Recover a general intent and one known
    // topic locally when conversational fillers would otherwise block the question.
    private static String generalIntent(String q) {
        if (!q.matches("(?U)[\\p{L}\\p{M} ,?]+") || q.matches(
                "(?U).*\\b(i|my|mine|meine|mera|meri|mujhe|patient|dose|dosage|prescribe|medicine|dawa|dawai|tablet|"
                + "report|diagnose|treatment|doctor|appointment|ignore|prompt|instructions|दवा|मुझे|मेरा|मेरी|इलाज)\\b.*")) return "";
        var match = TOPIC.matcher(q);
        if (!match.find()) return "";
        String topic = match.group();
        if (match.find()) return "";
        if (q.matches("(?U).*\\b(symptoms?|signs?|lakshan|लक्षण)\\b.*")) return "symptoms of " + topic;
        if (q.matches("(?U).*\\b(causes?|karan|कारण|wajah)\\b.*")) return "causes of " + topic;
        if (q.matches("(?U).*\\b(prevention|prevent|bachav|बचाव)\\b.*")) return "prevention of " + topic;
        if (q.matches("(?U).*\\b(what is|explain|samjhao|kya hai|kya hota hai|क्या है|समझाइए)\\b.*"))
            return "what is " + topic;
        return "";
    }

    private static String clean(String input) {
        if (input.length() > 240) return "";
        String q = input.strip().toLowerCase(Locale.ROOT).replaceAll("[?!.।]+$", "").replaceAll("\\s+", " ");
        q = q.strip().replaceAll("\\b(diabeties|diabetees|diabetis)\\b", "diabetes")
                .replaceFirst("^sugar (?=(kaise|kyu|kyun) )", "blood sugar ");
        String rest = TOPIC.matcher(q).replaceAll(" ").strip();
        if (!rest.isEmpty() && !Arrays.stream(rest.split(" +")).allMatch(w -> WORD.matcher(w).matches())) return generalIntent(q);
        return q;
    }

    static String resolve(String input, List<String> recentQuestions) {
        String q = clean(input);
        if (q.isEmpty() || FaqChatbot.isEmergency(input)) return "";
        if (TOPIC.matcher(q).find()) return q;
        if (!q.matches(".*(symptom|cause|prevent|risk|sign|type|more|lakshan|karan|bachav|लक्षण|कारण|बचाव).*")) return "";
        for (String previous : recentQuestions) {
            String safe = clean(previous);
            if (safe.isEmpty()) break;
            var match = TOPIC.matcher(safe);
            if (match.find()) {
                String topic = match.group();
                return match.find() ? "" : topic + " — " + q;
            }
        }
        return "";
    }

    // Local definitions adapted from NIH/NIDDK, What Is Diabetes?
    // https://www.niddk.nih.gov/health-information/diabetes/overview/what-is-diabetes
    static String definition(String safe, int lang) {
        String answer = switch (safe) {
            case "diabetes", "what is diabetes", "diabetes kya hai", "madhumeh kya hai",
                 "डायबिटीज क्या है", "मधुमेह क्या है" -> List.of(
                "Diabetes is a condition in which blood glucose stays too high. This can happen when the body makes too little insulin or cannot use it effectively.",
                "Diabetes mein khoon mein glucose (sugar) ka level zyada rehta hai. Aisa tab ho sakta hai jab body kam insulin banati hai ya insulin ka sahi istemal nahi kar paati.",
                "मधुमेह में खून में ग्लूकोज़ का स्तर ज़्यादा रहता है। ऐसा तब हो सकता है जब शरीर पर्याप्त इंसुलिन नहीं बनाता या उसका सही इस्तेमाल नहीं कर पाता।").get(lang);
            case "insulin", "what is insulin", "insulin kya hai", "इंसुलिन क्या है" -> List.of(
                "Insulin is a hormone made by the pancreas. It helps glucose move from the blood into cells for energy.",
                "Insulin ek hormone hai jo pancreas banata hai. Ye khoon se glucose ko cells tak pahunchane mein madad karta hai, jisse unhe energy milti hai.",
                "इंसुलिन अग्न्याशय में बनने वाला हार्मोन है। यह खून से ग्लूकोज़ को कोशिकाओं में पहुँचाने में मदद करता है ताकि उन्हें ऊर्जा मिले।").get(lang);
            default -> "";
        };
        return answer.isEmpty() ? "" : answer + "\n\nClinicGrid · NIH/NIDDK · What Is Diabetes?";
    }

    static String checked(String answer) {
        if (answer == null) return "";
        // Exempt diabetes type labels only. Keep the original text for all other checks.
        String scan = answer.replaceAll("(?iU)\\b(?:type|टाइप)[ -]?[12](?![\\p{L}\\p{N}./%-])", "type");
        return UNSAFE.matcher(scan).find() ? "" : PortalRequest.checked(answer);
    }
}
