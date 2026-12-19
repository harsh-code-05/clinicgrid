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

    private static String clean(String input) {
        if (input.length() > 240) return "";
        String q = input.strip().toLowerCase(Locale.ROOT).replaceAll("[?!.।]+$", "").replaceAll("\\s+", " ");
        q = q.strip().replaceAll("\\b(diabeties|diabetees|diabetis)\\b", "diabetes")
                .replaceFirst("^sugar (?=(kaise|kyu|kyun) )", "blood sugar ");
        String rest = TOPIC.matcher(q).replaceAll(" ").strip();
        if (!rest.isEmpty() && !Arrays.stream(rest.split(" +")).allMatch(w -> WORD.matcher(w).matches())) return "";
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

    static String checked(String answer) {
        return answer == null || UNSAFE.matcher(answer).find() ? "" : PortalRequest.checked(answer);
    }
}
