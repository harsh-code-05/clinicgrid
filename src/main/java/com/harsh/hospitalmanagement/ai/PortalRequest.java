package com.harsh.hospitalmanagement.ai;

import java.util.*;
import java.util.regex.Pattern;

/** Bounded context for conversational generation. Never serialize patient input. */
record PortalRequest(Kind kind, int language, List<PortalPlan.Step> topics) {
    enum Kind { HELLO, IDENTITY, THANKS, GUIDE, LOGIN, BILLING, CLARIFY }
    static final String PREFIX = "Groq AI • ClinicGrid\n";
    private static final Pattern UNSAFE = Pattern.compile(
        "(?iu)https?://|www\\.|<[^>]+>|\\b(mg|dosage|prescribe|diagnosis is|password is|otp is)\\b|\\d{7,}");
    PortalRequest { topics = List.copyOf(topics); }

    static PortalRequest from(String text, List<PortalPlan.Step> topics, int language) {
        Kind kind;
        if (text.matches("(?s).*(faq|chat ?bot|who are you|what are you|are you (an? )?ai|what can you do|kaun ho|कौन हो).*")) kind = Kind.IDENTITY;
        else if (!topics.isEmpty()) kind = Kind.GUIDE;
        else if (text.matches("(?s).*(login|log in|sign in|password|लॉगिन).*")) kind = Kind.LOGIN;
        else if (text.matches("(?s).*(bill|invoice|बिल).*")) kind = Kind.BILLING;
        else if (text.matches("(?s).*(thank you|thanks|shukriya|धन्यवाद).*")) kind = Kind.THANKS;
        else if (text.matches("(?Us)^(hi|hey|hello|hlo|helo|greet me|say hello|namaste|नमस्ते|हाय)\\b.*")) kind = Kind.HELLO;
        else kind = Kind.CLARIFY;
        return new PortalRequest(kind, language, topics);
    }

    String instructions() {
        String task = switch (kind) {
            case HELLO -> "Greet the patient warmly, introduce yourself as ClinicGrid's AI assistant and ask how you can help. One or two sentences.";
            case IDENTITY -> "Answer whether you are AI or an FAQ bot. You are ClinicGrid's AI assistant powered by Groq with local portal guides as backup. You can help find doctors and explain appointments.";
            case THANKS -> "Respond briefly to the patient's thanks.";
            case LOGIN -> "Explain signing in with email and password or Sign in with Google. Never ask for credentials.";
            case BILLING -> "Guide the patient to the My Bills tab. You cannot access bill details.";
            case GUIDE -> "Explain the requested task using these confirmed instructions only: " + PortalPlan.render(topics, 0);
            case CLARIFY -> "Explain briefly that you only handle ClinicGrid portal questions. Invite a portal question. Do not assume a booking request or give steps.";
        };
        return "Reply in " + List.of("English", "conversational Hinglish in Latin letters", "Hindi in Devanagari").get(language) + ". " + task;
    }

    static String checked(String answer) {
        return answer == null || answer.isBlank() || answer.length() > 1600 || UNSAFE.matcher(answer).find()
            ? "" : answer.strip().replace("**", "");
    }
}
