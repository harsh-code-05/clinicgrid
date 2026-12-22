package com.harsh.hospitalmanagement.ai;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;

@Component
class GroqPlanner {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final Semaphore capacity = new Semaphore(3);
    private final String key;
    private final ObjectMapper mapper;

    GroqPlanner(@Value("${GROQ_API_KEY:}") String key, ObjectMapper mapper) {
        this.key = key.strip();
        this.mapper = mapper;
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(GroqPlanner.class);

    @Value("${HMS_GROQ_SMOKE_TEST:false}")
    private boolean probeEnabled;

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void checkProvider() {
        if (probeEnabled) {
            Thread.startVirtualThread(() -> {
                var sample = new PortalRequest(PortalRequest.Kind.HELLO, 0, List.of());
                LOG.info("Groq synthetic greeting check: {}", respond(sample).isBlank() ? "FAILED" : "PASS");
            });
        }
    }

    // Fixed server-authored context only. No chat strings or directory results accepted.
    String respond(PortalRequest requestData) {
        return complete("""
                      You are ClinicGrid's AI assistant for the Patient Portal. Talk directly to the patient.
                      Write a natural reply in the requested language, using as much detail as needed, plain text.
                      Use only the supplied guide. Keep UI button names unchanged. Never mention internal tags.
                      Never offer medical advice, name a provider, invent fees, report personal records,
                      claim an action was completed, or request personal information. No URLs.
                      You can explain how to use the portal but cannot perform bookings or cancellations.
                      """, requestData.instructions());
    }

    String educate(String safeQuestion, int language) {
        String system = PatientAiEngine.SYSTEM_PROMPT + """
            Answer only the general educational question. Use plain text, no links, statistics,
            numbers, medications, treatment instructions, personal conclusions or record details.
            Explain simply. Adjust detail to the question. If uncertain, refer to a clinician.
            Reply in """ + " " + List.of("English", "natural Hinglish in Latin script", "Hindi in Devanagari").get(language);
        String generated = complete(system, safeQuestion);
        String checked = HealthQuestion.checked(generated);
        if (!generated.isBlank() && checked.isBlank()) {
            LOG.warn("Education fallback: health_filter");
        }
        return checked;
    }

    // The caller supplies a controlled specialty phrase, never a patient message or city.
    String specialty(String phrase) {
        return complete("Translate this specialty phrase to exactly one lowercase directory label: "
                + "ophthalmology, pediatrics, neurology, nephrology, pulmonology, gastroenterology, "
                + "endocrinology, gynecology, orthopedics. If unsure return unknown.", phrase);
    }

    private static String unavailable(String reason) {
        LOG.warn("Groq fallback: {}", reason);
        return "";
    }

    private String complete(String system, String question) {
        if (key.isBlank()) return unavailable("not_configured");
        if (!capacity.tryAcquire()) return unavailable("busy");
        try {
            var payload = Map.of(
                "model", "openai/gpt-oss-20b", "reasoning_effort", "low",
                "max_completion_tokens", 1100, "temperature", 0.2,
                "messages", List.of(Map.of("role", "system", "content", system),
                                    Map.of("role", "user", "content", question)));
            var request = HttpRequest.newBuilder(URI.create("https://api.groq.com/openai/v1/chat/completions"))
                .timeout(Duration.ofSeconds(8)).header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload))).build();
            var result = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (result.statusCode() != 200) {
                LOG.warn("Groq portal request returned HTTP {}", result.statusCode());
                return "";
            }
            var choice = mapper.readTree(result.body()).path("choices").path(0);
            if (!"stop".equals(choice.path("finish_reason").asText())) return unavailable("incomplete");
            var content = choice.path("message").path("content");
            if (!content.isString() || content.asText().isBlank()) return unavailable("empty_response");
            String answer = PortalRequest.checked(content.asText());
            return answer.isBlank() ? unavailable("portal_filter") : answer;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return unavailable("interrupted");
        } catch (java.net.http.HttpTimeoutException timeout) {
            return unavailable("timeout");
        } catch (java.io.IOException | RuntimeException failure) {
            return unavailable("transport_or_decode");
        } finally {
            capacity.release();
        }
    }
}
