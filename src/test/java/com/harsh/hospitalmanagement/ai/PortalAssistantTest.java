package com.harsh.hospitalmanagement.ai;

import java.util.List;
import org.junit.jupiter.api.Test;
import static com.harsh.hospitalmanagement.ai.PortalPlan.Step.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PortalAssistantTest {
    private final GroqPlanner groq = mock(GroqPlanner.class);
    private final PortalAssistant assistant = new PortalAssistant(groq, null, null, new FaqChatbot());

    @Test void multiStepRoutingPassesOnlyCodes() {
        when(groq.plan(List.of(BOOK, VIDEO))).thenReturn(List.of(BOOK, VIDEO));
        var answer = assistant.reply("Asha 9999999999 video appointment kaise book karu?", "PRIVATE");
        verify(groq).plan(List.of(BOOK, VIDEO));
        assertTrue(answer.content().startsWith("Groq • ClinicGrid"));
        assertFalse(answer.content().contains("PRIVATE"));
        assertFalse(answer.content().contains("9999999999"));
    }

    @Test void safetyAndSummaryStayLocal() {
        assertEquals(AiResponseSource.EMERGENCY_ESCALATION, assistant.reply("chest pain", null).source());
        assertTrue(assistant.reply("मेरी अपॉइंटमेंट कब है?", "PRIVATE").content().contains("PRIVATE"));
        assertTrue(assistant.reply("medicine dosage", null).content().contains("cannot diagnose"));
        verifyNoInteractions(groq);
    }

    @Test void noProviderReturnsLocalSteps() {
        when(groq.plan(anyList())).thenReturn(List.of());
        var result = assistant.reply("video appointment kaise book karu?", null);
        assertTrue(result.content().contains("My Profile"));
        assertFalse(result.content().contains("Groq"));
    }
}
