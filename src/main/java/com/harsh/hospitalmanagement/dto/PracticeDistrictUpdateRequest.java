package com.harsh.hospitalmanagement.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import tools.jackson.databind.annotation.JsonDeserialize;

public record PracticeDistrictUpdateRequest(
        @NotNull(message = "Practice state is required")
        @Positive(message = "Select a valid practice state")
        @JsonDeserialize(using = StrictIntegerDeserializer.class)
        Integer practiceStateCode,
        @NotNull(message = "Practice district is required")
        @Positive(message = "Select a valid practice district")
        @JsonDeserialize(using = StrictIntegerDeserializer.class)
        Integer practiceDistrictCode) {
}
