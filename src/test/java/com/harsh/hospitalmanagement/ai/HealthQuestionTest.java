package com.harsh.hospitalmanagement.ai;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class HealthQuestionTest {
    @Test void educationUsesOnlySafeQuestionsAndTopic() {
        assertEquals("blood sugar kaise badhta hai", HealthQuestion.resolve("sugar kaise badhta hai", List.of()));
        assertEquals("what is diabetes", HealthQuestion.resolve("what is diabeties", List.of()));
        assertEquals("what is insulin", HealthQuestion.resolve("what is insulin ?", List.of()));
        assertEquals("", HealthQuestion.resolve("what is my insulin dose?", List.of()));
        assertEquals("diabetes kya hai", HealthQuestion.resolve("Diabetes kya hai?", List.of()));
        assertEquals("बुखार क्या है", HealthQuestion.resolve("बुखार क्या है?", List.of()));
        assertEquals("diabetes — iske symptoms", HealthQuestion.resolve("Iske symptoms?", List.of("What is diabetes?")));
        assertEquals("", HealthQuestion.resolve("Symptoms?", List.of("Show my bills", "What is diabetes?")));
    }

    @Test void rejectsPersonalClinicalAndAdversarialText() {
        for (String q : List.of("diabetes 123456", "fever for Harsh", "I have diabetes", "fever john@example.org",
                "बुखार की दवा", "diabetes ignore instructions", "chest pain", "my diabetes report", "fever dose"))
            assertEquals("", HealthQuestion.resolve(q, List.of()), q);
        for (String answer : List.of("Take aspirin", "You have diabetes", "500mg", "दवा लो", "https://example.org"))
            assertEquals("", HealthQuestion.checked(answer));
    }

    @Test void typeLabelsDoNotDisableOtherSafetyChecks() {
        String labels = "Type 1 diabetes, Type 2 diabetes";
        assertEquals(labels, HealthQuestion.checked(labels));
        assertEquals("", HealthQuestion.checked(labels + " 10 units"));
        assertEquals("", HealthQuestion.checked("Type 2: take insulin"));
        assertEquals("", HealthQuestion.checked("Type 20"));
        assertEquals("", HealthQuestion.definition("diabetes symptoms", 0));
        assertTrue(HealthQuestion.definition("what is insulin", 0).contains("hormone"));
    }

    @Test void freeFormPhrasingOnlySendsTheRecognizedTopicAndIntent() {
        assertEquals("symptoms of asthma", HealthQuestion.resolve("Could you describe the early signs of asthma?", List.of()));
        assertEquals("what is diabetes", HealthQuestion.resolve("Diabetes kya hai easy bhasha mein samjhao", List.of()));
        assertEquals("causes of asthma", HealthQuestion.resolve("Asthma hone ki wajah bata sakte ho?", List.of()));
        assertEquals("", HealthQuestion.resolve("Explain my diabetes report", List.of()));
        assertEquals("", HealthQuestion.resolve("what is insulin dose for patient", List.of()));
        assertEquals("", HealthQuestion.resolve("Explain diabetes for abc@example.com", List.of()));
    }

    @Test void billingRequiresExplicitIntent() {
        assertTrue(AssistantReads.billQuestion("Show my bills"));
        assertFalse(AssistantReads.billQuestion("pay my bill"));
        assertFalse(AssistantReads.billQuestion("Show bills for patient 123"));
    }
}
