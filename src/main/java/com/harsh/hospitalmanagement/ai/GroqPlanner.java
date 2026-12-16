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

    List<PortalPlan.Step> plan(List<PortalPlan.Step> topics) {
        if (key.isBlank() || topics.isEmpty() || !capacity.tryAcquire()) return List.of();
        try {
            var payload = Map.of(
                "model", "openai/gpt-oss-20b", "reasoning_effort", "low",
                "max_completion_tokens", 512, "temperature", 0,
                "messages", List.of(
                    Map.of("role", "system", "content", """
                      Plan a patient portal walkthrough. Input is a list of detected actions.
                      Return only a comma-separated sequence of up to three distinct input codes.
                      Order prerequisites first: PROFILE, FIND, SLOTS, BOOK, STATUS, VIDEO.
                      If CANCEL occurs, prioritize cancellation over creating a new booking.
                      Never add explanations or codes absent from the input.
                      """),
                    Map.of("role", "user", "content", topics.toString())));
            var request = HttpRequest.newBuilder(URI.create("https://api.groq.com/openai/v1/chat/completions"))
                .timeout(Duration.ofSeconds(8)).header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload))).build();
            var result = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (result.statusCode() != 200) return List.of();
            var choice = mapper.readTree(result.body()).path("choices").path(0);
            if (!"stop".equals(choice.path("finish_reason").asText())) return List.of();
            return PortalPlan.validate(choice.path("message").path("content").asText(), topics);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (java.io.IOException | RuntimeException unavailable) {
            return List.of();
        } finally {
            capacity.release();
        }
    }
}
