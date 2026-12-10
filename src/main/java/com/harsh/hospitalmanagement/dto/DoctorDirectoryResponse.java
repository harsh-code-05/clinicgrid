package com.harsh.hospitalmanagement.dto;

import com.harsh.hospitalmanagement.dto.DoctorDiscoveryResponse.SpecializationInfo;

/** Approved directory profile with no account or verification data. */
public record DoctorDirectoryResponse(
        Long id,
        String firstName,
        String lastName,
        String qualification,
        Integer experience,
        SpecializationInfo specialization
) {
    public DoctorDirectoryResponse(Long id, String firstName, String lastName, String qualification,
                                   Integer experience, Long specializationId, String specializationName) {
        this(id, firstName, lastName, qualification, experience, new SpecializationInfo(specializationId, specializationName));
    }
}
