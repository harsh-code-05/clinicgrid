package com.harsh.hospitalmanagement.ai;

import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.service.DoctorDiscoveryService;
import com.harsh.hospitalmanagement.dto.DoctorDiscoveryResponse;
import com.harsh.hospitalmanagement.service.LgdDistrictDirectory;
import java.util.List;
import org.junit.jupiter.api.Test;
import static com.harsh.hospitalmanagement.ai.PortalPlan.Step.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PortalAssistantTest {
    private final GroqPlanner groq = mock(GroqPlanner.class);
    private final PortalAssistant assistant = new PortalAssistant(groq, null, null, new FaqChatbot());

    @Test void specialtyTranslationOnlyReceivesTheMatchedPhrase() {
        var specialties = mock(SpecializationRepository.class);
        var doctors = mock(DoctorDiscoveryService.class);
        var spec = mock(Specialization.class);
        when(spec.getName()).thenReturn("Ophthalmology");
        when(spec.getId()).thenReturn(9L);
        when(specialties.findAllByOrderByNameAsc()).thenReturn(List.of(spec));
        when(groq.specialty("eye doctor")).thenReturn("ophthalmology", "untrusted");
        var portal = new PortalAssistant(groq, specialties, doctors, new FaqChatbot());
        portal.reply("Find an eye doctor in Kanpur", null);
        verify(groq).specialty("eye doctor");
        verify(doctors).discoverDoctors(9L, "kanpur", null);
        portal.reply("Find an eye doctor in Pune", null);
        verifyNoMoreInteractions(doctors);
    }

    @Test void cityAliasesAndClinicLabels() {
        var aliases = LgdDistrictDirectory.locationAliases("Kanpur");
        assertTrue(aliases.contains("kanpur nagar"));
        assertEquals(aliases, LgdDistrictDirectory.locationAliases("Kanpur Nagar"));
        assertFalse(aliases.contains("kanpur dehat"));
        assertEquals("cardiologist in kanpur", PortalAssistant.resolve("Kanpur", List.of("cardiologist in Mumbai")));
        var specialties = mock(SpecializationRepository.class);
        var doctors = mock(DoctorDiscoveryService.class);
        var spec = mock(Specialization.class);
        when(spec.getName()).thenReturn("Cardiology");
        when(spec.getId()).thenReturn(1L);
        when(specialties.findAllByOrderByNameAsc()).thenReturn(List.of(spec));
        var doc = mock(DoctorDiscoveryResponse.class);
        var clinic = mock(DoctorDiscoveryResponse.ClinicLocationInfo.class);
        when(doc.displayName()).thenReturn("Dr Test");
        when(doc.clinics()).thenReturn(List.of(clinic));
        when(clinic.city()).thenReturn("Kanpur Nagar");
        when(clinic.state()).thenReturn("Uttar Pradesh");
        when(doctors.discoverDoctors(1L, null, null)).thenReturn(List.of(doc));
        when(doctors.discoverDoctors(1L, "kanpur", null)).thenReturn(List.of(doc));
        var portal = new PortalAssistant(groq, specialties, doctors, new FaqChatbot());
        String count = portal.reply("kanpur me cardiology ke kitne doctor hai ?", null).content();
        assertTrue(count.contains("Kanpur · Cardiology") && count.contains("doctors: 1"), count);
        for (String query : List.of("cardiologist", "cardiologist in Kanpur")) {
            String reply = portal.reply(query, null).content();
            assertTrue(reply.contains("Dr Test — Kanpur Nagar, Uttar Pradesh"));
            assertFalse(reply.contains("All locations"));
        }
    }

    @Test void videoModeAndCityStaySeparate() {
        assertEquals("video cardiologist in kanpur", PortalAssistant.normalize("cardiologist in Kanpur video"));
        assertEquals("cardiologist in kanpur nagar", PortalAssistant.normalize("cardiologist Kanpur Nagar mein dikhao"));
        assertEquals("video cardiologist in delhi", PortalAssistant.resolve("in Delhi video?", List.of("cardiologist in Pune")));
        assertEquals("video cardiologist in delhi", PortalAssistant.resolve("and video?", List.of("and video", "cardiologist in Delhi")));
        assertEquals(PortalRequest.Kind.HELLO, PortalRequest.from("hlo", List.of(), 0).kind());
    }

    @Test void videoQueries() {
        assertEquals("cardiologist doctor in kanpur nagar", PortalAssistant.normalize("Kanpur Nagar Cardiologist doctor"));
        assertEquals("show me the best cardiologist doctor in mumbai", PortalAssistant.normalize("show me the best cardiologis doctor in Mumbai"));
        assertEquals("cardiologist in pune", PortalAssistant.resolve("in Pune?", List.of("Kanpur Nagar cardiologist")));
        assertEquals("cardiologist in kanpur", PortalAssistant.normalize("Kanpur mein cardiologist"));
        assertTrue(assistant.reply("I am Harsh", null).content().contains("Nice to meet"));
        assertTrue(assistant.reply("Can you schedule doctor appointment?", null).content().contains("can't book"));
        verifyNoInteractions(groq);
    }

    @Test void explicitGreetingUsesHello() {
        assistant.reply("greet me", null);
        verify(groq).respond(new PortalRequest(PortalRequest.Kind.HELLO, 0, List.of()));
    }

    @Test void citySearchDoesNotBroadenOrSuggestSlotsForMissingDoctors() {
        var specialties = mock(SpecializationRepository.class);
        var doctors = mock(DoctorDiscoveryService.class);
        var cardiology = mock(Specialization.class);
        when(cardiology.getId()).thenReturn(1L);
        when(cardiology.getName()).thenReturn("Cardiology");
        when(specialties.findAllByOrderByNameAsc()).thenReturn(List.of(cardiology));
        var portal = new PortalAssistant(groq, specialties, doctors, new FaqChatbot());
        var reply = portal.reply("show me the best cardiologist doctor in mumbai", null).content();
        verify(doctors).discoverDoctors(1L, "mumbai", null);
        assertTrue(reply.contains("Mumbai"));
        assertFalse(reply.contains("All locations"));
        assertFalse(reply.contains("Select a date"));
        portal.reply("cardiologist near me", null);
        portal.reply("cardiologist doctor near me", null);
        verifyNoMoreInteractions(doctors);
        verifyNoInteractions(groq);
    }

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
