package com.harsh.hospitalmanagement.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class RedirectValidationUtilsTest {

    @Test
    @DisplayName("Valid /patient path is accepted")
    void validPatientRoot() {
        assertThat(RedirectValidationUtils.isValidPatientRedirect("/patient")).isTrue();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect("/patient")).isEqualTo("/patient");
    }

    @Test
    @DisplayName("Valid /patient query parameters are accepted")
    void validPatientQueries() {
        assertThat(RedirectValidationUtils.isValidPatientRedirect("/patient?doctorId=42")).isTrue();
        assertThat(RedirectValidationUtils.isValidPatientRedirect("/patient?doctorId=42&specialtyId=1")).isTrue();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect("/patient?doctorId=42"))
                .isEqualTo("/patient?doctorId=42");
    }

    @Test
    @DisplayName("Valid nested patient routes are accepted")
    void validNestedRoutes() {
        assertThat(RedirectValidationUtils.isValidPatientRedirect("/patient/appointments")).isTrue();
        assertThat(RedirectValidationUtils.isValidPatientRedirect("/patient/profile")).isTrue();
        assertThat(RedirectValidationUtils.isValidPatientRedirect("/patient/appointments/new")).isTrue();
    }

    @ParameterizedTest(name = "Host-confusion prefix {0} is rejected")
    @ValueSource(strings = {
            "/patient.evil.com",
            "/patients",
            "/patient-portal",
            "/patient_dashboard"
    })
    void hostConfusionPrefixesRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "Double slash path {0} is rejected")
    @ValueSource(strings = {
            "/patient//evil.com",
            "/patient//appointments",
            "//patient",
            "//evil.example"
    })
    void doubleSlashesRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "Backslash and percent-encoded backslash {0} is rejected")
    @ValueSource(strings = {
            "/patient\\evil.com",
            "/patient\\..\\evil.com",
            "/patient%5cevil.com",
            "/patient%5Cevil.com"
    })
    void backslashesRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "Parent directory traversal and encoded dots {0} is rejected")
    @ValueSource(strings = {
            "/patient/../doctor",
            "/patient/..",
            "/patient/..%2fadmin",
            "/patient/%2e%2e/doctor",
            "/patient/%2E%2E/doctor",
            "/patient/%2e/profile",
            "/patient/.\t./doctor",
            "/patient/.\n./admin",
            "/patient/.\r./doctor",
            "/patient/\r..\r/doctor",
            "/patient/\0../admin"
    })
    void traversalRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "Control characters {0} are rejected")
    @ValueSource(strings = {
            "/patient/\0../admin",
            "/patient/\u0001test",
            "/patient/\u001Ftest",
            "/patient/\u007Ftest"
    })
    void controlCharactersRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "Percent-encoded control characters {0} are rejected")
    @ValueSource(strings = {
            "/patient%00admin",
            "/patient%0d%0aSet-Cookie:evil",
            "/patient%0D%0Atest",
            "/patient%1ftest",
            "/patient%1Ftest",
            "/patient%7ftest",
            "/patient%7Ftest"
    })
    void percentEncodedControlCharactersRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "Malformed percent-encoding {0} is rejected")
    @ValueSource(strings = {
            "/patient%",
            "/patient%2",
            "/patient%G0",
            "/patient%zz"
    })
    void malformedPercentEncodingRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "External URLs with schemes {0} are rejected")
    @ValueSource(strings = {
            "https://evil.example/patient",
            "http://evil.example/patient",
            "javascript:alert(1)",
            "data:text/html,evil",
            "file:///etc/passwd"
    })
    void externalSchemesRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "Surrounding Unicode whitespace {0} is rejected")
    @ValueSource(strings = {
            "\u00A0/patient",
            "/patient\u00A0",
            "\u3000/patient",
            "\u2000/patient",
            "/patient\u2028"
    })
    void unicodeWhitespaceRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "Double-encoded attack {0} is rejected")
    @ValueSource(strings = {
            "/patient/%252e%252e/doctor",
            "/patient/%255cadmin",
            "/patient/%2500",
            "/patient/%252fadmin",
            "/patient?dest=%252e%252e%252fdoctor"
    })
    void doubleEncodedAttacksRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "Malformed UTF-8 sequences {0} are rejected")
    @ValueSource(strings = {
            "/patient/%C0%AF",
            "/patient/%FF",
            "/patient/%E0%80%AF"
    })
    void malformedUtf8Rejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "U+FEFF and U+FFFD sequences {0} are rejected")
    @ValueSource(strings = {
            "/patient\uFEFF",
            "\uFEFF/patient",
            "/patient?q=\uFEFF",
            "/patient?q=%EF%BB%BF",
            "/patient?q=%ef%bb%bf",
            "/patient\uFFFD",
            "\uFFFD/patient",
            "/patient?q=\uFFFD",
            "/patient?q=%EF%BF%BD",
            "/patient?q=%ef%bf%bd"
    })
    void feffAndFffdRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @ParameterizedTest(name = "Fullwidth hex digits and invalid percent escapes {0} are rejected")
    @ValueSource(strings = {
            "/patient?q=%\uFF11\uFF12",
            "/patient?q=%\uFF21\uFF22",
            "/patient?q=%\uFF41\uFF42",
            "/patient?q=%2",
            "/patient?q=%",
            "/patient?q=%G0",
            "/patient?q=%ZZ"
    })
    void fullwidthHexAndInvalidEscapesRejected(String target) {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(target)).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(target)).isNull();
    }

    @Test
    @DisplayName("Null, empty, or whitespace-only inputs are rejected")
    void emptyInputsRejected() {
        assertThat(RedirectValidationUtils.isValidPatientRedirect(null)).isFalse();
        assertThat(RedirectValidationUtils.isValidPatientRedirect("")).isFalse();
        assertThat(RedirectValidationUtils.isValidPatientRedirect("   ")).isFalse();
        assertThat(RedirectValidationUtils.isValidPatientRedirect("\u00A0")).isFalse();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect(null)).isNull();
        assertThat(RedirectValidationUtils.sanitizePatientRedirect("")).isNull();
    }
}
