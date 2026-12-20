package com.harsh.hospitalmanagement.dto;

public record PracticeDistrictResponse(
        Integer practiceStateCode,
        String practiceStateName,
        Integer practiceDistrictCode,
        String practiceDistrictName) {
}
