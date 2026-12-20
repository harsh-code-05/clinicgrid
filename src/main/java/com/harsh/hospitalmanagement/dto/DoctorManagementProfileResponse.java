package com.harsh.hospitalmanagement.dto;

import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.VerificationStatus;

import java.math.BigDecimal;

public record DoctorManagementProfileResponse(
        Long id,
        String firstName,
        String lastName,
        String qualification,
        Integer experience,
        SpecializationResponse specialization,
        VerificationStatus verificationStatus,
        ApplicationStatus applicationStatus,
        Integer practiceStateCode,
        String practiceStateName,
        Integer practiceDistrictCode,
        String practiceDistrictName,
        BigDecimal videoConsultationFee) {
}
