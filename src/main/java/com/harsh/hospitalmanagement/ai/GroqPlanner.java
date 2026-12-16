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
        if (key.isBlank() || !capacity.tryAcquire()) return "";
        try {
            var payload = Map.of(
                "model", "openai/gpt-oss-20b", "reasoning_effort", "low",
                "max_completion_tokens", 850, "temperature", 0.35,
                "messages", List.of(
                    Map.of("role", "system", "content", """
                      You are ClinicGrid's AI assistant for the Patient Portal. Talk directly to the patient.
                      Write a natural reply in the requested language, under 90 words, plain text.
                      Use only the supplied guide. Keep UI button names unchanged. Never mention internal tags.
                      Never offer medical advice, name a provider, invent fees, report personal records,
                      claim an action was completed, or request personal information. No URLs.
                      You can explain how to use the portal but cannot perform bookings or cancellations.
                      """),
                    Map.of("role", "user", "content", requestData.instructions())));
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
            if (!"stop".equals(choice.path("finish_reason").asText())) return "";
            var content = choice.path("message").path("content");
            return content.isString() ? PortalRequest.checked(content.asText()) : "";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "";
        } catch (java.io.IOException | RuntimeException unavailable) {
            return "";
        } finally {
            capacity.release();
        }
    }
}
