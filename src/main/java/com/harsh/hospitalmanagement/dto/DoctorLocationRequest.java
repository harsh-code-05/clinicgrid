package com.harsh.hospitalmanagement.dto;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.math.BigDecimal;

public record DoctorLocationRequest(
        @NotBlank @Size(max = 255) String clinicName,
        @NotBlank @Size(max = 255) String addressLine1,
        @Size(max = 255) String addressLine2,
        @NotBlank @Size(max = 120) String locality,
        @NotBlank @Size(max = 120) String city,
        @NotBlank @Size(max = 120) String state,
        @NotBlank @Size(max = 20)
        @Pattern(regexp = INDIAN_PIN_REGEX, message = INDIAN_PIN_MESSAGE)
        String postalCode,
        @NotBlank @Size(max = 32)
        @Pattern(regexp = CONTACT_PHONE_REGEX, message = CONTACT_PHONE_MESSAGE)
        String contactPhone,
        @NotNull @PositiveOrZero @Digits(integer = 10, fraction = 2) BigDecimal inClinicFee,
        @NotNull Boolean active,
        @Positive @JsonDeserialize(using = StrictIntegerDeserializer.class) Integer lgdDistrictCode) {

    public static final String NON_BLANK_TEXT_REGEX = ".*\\S.*";
    public static final String INDIAN_PIN_REGEX = "^\\s*[1-9][0-9]{5}\\s*$";
    public static final String INDIAN_PIN_MESSAGE = "Postal code must be a valid 6-digit Indian PIN code";
    public static final String CONTACT_PHONE_REGEX =
            "^\\s*(?:(?:\\(\\s*\\+91\\s*\\)|\\+91)[\\s\\-()]*[1-9](?:[\\s\\-()]*\\d){9}"
                    + "|(?:\\(\\s*\\+(?!91\\b)|\\+(?!91\\b))[\\s\\-()]*[1-9](?:[\\s\\-()]*\\d){7,14}"
                    + "|(?!\\(?0+[\\s\\-()]*$)[\\s\\-()]*\\d(?:[\\s\\-()]*\\d){6,14})\\s*$";
    public static final String CONTACT_PHONE_MESSAGE = "Contact phone must be a valid phone number";
}
