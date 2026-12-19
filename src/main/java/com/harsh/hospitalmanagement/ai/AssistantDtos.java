package com.harsh.hospitalmanagement.ai;

import jakarta.validation.constraints.*;

import java.time.Instant;
import static java.time.ZoneOffset.UTC;
import java.util.List;
import java.util.UUID;

public final class AssistantDtos {
    private AssistantDtos() {
    }

    public record CreateSession(@Size(max = 80) String title) {
    }

    public record SendMessage(
            @NotNull UUID requestId,
            @NotBlank @Size(max = 2000) String content,
            Boolean includeAppointments, Boolean includeBills, Boolean allowEducation) {
        public SendMessage {
            includeBills = Boolean.TRUE.equals(includeBills);
            allowEducation = Boolean.TRUE.equals(allowEducation);
        }

        public SendMessage(UUID requestId, String content, Boolean includeAppointments) {
            this(requestId, content, includeAppointments, false, false);
        }

        public SendMessage(UUID requestId, String content) {
            this(requestId, content, false);
        }

        public boolean optInAppointments() {
            return Boolean.TRUE.equals(includeAppointments);
        }
    }

    public record Session(Long id, String title, Instant createdAt, Instant updatedAt) {
        static Session of(AiChatSession session) {
            return new Session(session.getId(), session.getTitle(), session.getCreatedAt().toInstant(UTC), session.getUpdatedAt().toInstant(UTC));
        }
    }

    public record Message(Long id, UUID requestId, AiChatMessage.Role role, String content, String source, Instant createdAt) {
        public Message(Long id, UUID requestId, AiChatMessage.Role role, String content, Instant createdAt) {
            this(id, requestId, role, content, null, createdAt);
        }

        static Message of(AiChatMessage message) {
            String src = message.getSource() != null ? message.getSource().name() : null;
            if (message.getRole() == AiChatMessage.Role.ASSISTANT
                    && message.getSource() == AiResponseSource.FAQ_FALLBACK
                    && message.getContent().startsWith(PortalAssistant.DIRECTORY))
                return new Message(message.getId(), message.getRequestId(), message.getRole(),
                        message.getContent().substring(PortalAssistant.DIRECTORY.length()), "DOCTOR_DIRECTORY", message.getCreatedAt().toInstant(UTC));
            // Decode only server-authored assistant messages, including idempotent replays.
            if (message.getRole() == AiChatMessage.Role.ASSISTANT
                    && message.getSource() == AiResponseSource.FAQ_FALLBACK
                    && message.getContent().startsWith(PortalRequest.PREFIX)) {
                return new Message(message.getId(), message.getRequestId(), message.getRole(),
                        message.getContent().substring(PortalRequest.PREFIX.length()), "GROQ_LLM", message.getCreatedAt().toInstant(UTC));
            }
            return new Message(message.getId(), message.getRequestId(), message.getRole(), message.getContent(), src, message.getCreatedAt().toInstant(UTC));
        }
    }

    public record Turn(List<Message> messages) {
    }
}
