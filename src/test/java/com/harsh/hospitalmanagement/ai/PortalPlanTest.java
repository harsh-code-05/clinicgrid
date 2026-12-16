package com.harsh.hospitalmanagement.ai;

import java.util.List;
import org.junit.jupiter.api.Test;
import static com.harsh.hospitalmanagement.ai.PortalPlan.Step.*;
import static org.junit.jupiter.api.Assertions.*;

class PortalPlanTest {
    @Test void onlyKnownTagsLeaveThePortal() {
        assertEquals(List.of(BOOK,VIDEO), PortalPlan.topics("Asha 9999999999 video appointment kaise book karu?"));
        assertEquals(List.of(STATUS), PortalPlan.topics("मेरी अपॉइंटमेंट कब है?"));
        assertEquals(List.of(CANCEL), PortalPlan.topics("cancel my appointment"));
        assertEquals(1, PortalPlan.language("appointment kaise book karu?"));
        assertEquals(2, PortalPlan.language("वीडियो कॉल"));
    }
    @Test void arbitraryModelOutputNeverBecomesInstructions() {
        assertEquals(List.of(FIND,BOOK), PortalPlan.validate("FIND, BOOK", List.of(BOOK,FIND)));
        for (String invalid : List.of("BOOK,BOOK","BOOK,PROFILE","Take a pill","BOOK,","")) {
            assertTrue(PortalPlan.validate(invalid, List.of(BOOK)).isEmpty());
        }
        assertTrue(FaqChatbot.isEmergency("सीने में दर्द"));
        assertTrue(FaqChatbot.isEmergency("saans nahi aa rahi"));
    }
}
