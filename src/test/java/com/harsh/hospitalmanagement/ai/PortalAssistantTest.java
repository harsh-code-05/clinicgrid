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
        var request = new PortalRequest(PortalRequest.Kind.GUIDE, 1, List.of(BOOK, VIDEO));
        when(groq.respond(request)).thenReturn("Book Appointment kholein.");
        var answer = assistant.reply("Asha 9999999999 video appointment kaise book karu?", "PRIVATE");
        verify(groq).respond(request);
        assertTrue(answer.content().startsWith(PortalRequest.PREFIX));
        assertFalse(answer.content().contains("PRIVATE"));
        assertFalse(answer.content().contains("9999999999"));
    }

    @Test void screenshotPromptsUseGroqWithoutIdentityData() {
        when(groq.respond(any())).thenReturn("Hi, I am the ClinicGrid AI assistant.");
        assertTrue(assistant.reply("hi this side harsh", null).content().startsWith(PortalRequest.PREFIX));
        assistant.reply("are you faq chat bot or ai assistant ?", null);
        assistant.reply("how do I book?", null);
        verify(groq).respond(new PortalRequest(PortalRequest.Kind.HELLO, 0, List.of()));
        verify(groq).respond(new PortalRequest(PortalRequest.Kind.IDENTITY, 0, List.of()));
        verify(groq).respond(new PortalRequest(PortalRequest.Kind.GUIDE, 0, List.of(BOOK)));
        assertEquals("", PortalRequest.checked("visit https://example.org"));
    }

    @Test void safetyAndSummaryStayLocal() {
        assertEquals(AiResponseSource.EMERGENCY_ESCALATION, assistant.reply("chest pain", null).source());
        assertTrue(assistant.reply("मेरी अपॉइंटमेंट कब है?", "PRIVATE").content().contains("PRIVATE"));
        assertTrue(assistant.reply("medicine dosage", null).content().contains("cannot diagnose"));
        verifyNoInteractions(groq);
    }

    @Test void noProviderReturnsLocalSteps() {
        when(groq.respond(any())).thenReturn("");
        var result = assistant.reply("video appointment kaise book karu?", null);
        assertTrue(result.content().contains("My Profile"));
        assertFalse(result.content().contains("Groq"));
    }
}
