package com.harsh.hospitalmanagement.dto;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.math.BigDecimal;

public record DoctorLocationPatchRequest(
        @Size(max = 255)
        @Pattern(regexp = DoctorLocationRequest.NON_BLANK_TEXT_REGEX, message = "Clinic name must not be blank")
        String clinicName,
        @Size(max = 255)
        @Pattern(regexp = DoctorLocationRequest.NON_BLANK_TEXT_REGEX, message = "Address line 1 must not be blank")
        String addressLine1,
        @Size(max = 255) String addressLine2,
        @Size(max = 120)
        @Pattern(regexp = DoctorLocationRequest.NON_BLANK_TEXT_REGEX, message = "Locality must not be blank")
        String locality,
        @Size(max = 120)
        @Pattern(regexp = DoctorLocationRequest.NON_BLANK_TEXT_REGEX, message = "City must not be blank")
        String city,
        @Size(max = 120)
        @Pattern(regexp = DoctorLocationRequest.NON_BLANK_TEXT_REGEX, message = "State must not be blank")
        String state,
        @Size(max = 20)
        @Pattern(regexp = DoctorLocationRequest.INDIAN_PIN_REGEX, message = DoctorLocationRequest.INDIAN_PIN_MESSAGE)
        String postalCode,
        @Size(max = 32)
        @Pattern(regexp = DoctorLocationRequest.CONTACT_PHONE_REGEX, message = DoctorLocationRequest.CONTACT_PHONE_MESSAGE)
        String contactPhone,
        @PositiveOrZero @Digits(integer = 10, fraction = 2) BigDecimal inClinicFee,
        Boolean active,
        @Positive @JsonDeserialize(using = StrictIntegerDeserializer.class) Integer lgdDistrictCode,
        Boolean clearLgdDistrict) {
}
