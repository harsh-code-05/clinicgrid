package com.harsh.hospitalmanagement.dto;

import jakarta.validation.constraints.*;
import lombok.Getter;
import lombok.Setter;
import tools.jackson.databind.annotation.JsonDeserialize;

@Getter
@Setter
public class DoctorRegisterRequest {

    @NotBlank(message = "Email is required")
    @Email(message = "Invalid email format")
    @Size(max = 255, message = "Email must be at most 255 characters")
    private String email;

    @NotBlank(message = "Password is required")
    @Size(min = 8, message = "Password must be at least 8 characters")
    @ValidBcryptPassword
    private String password;

    @NotBlank(message = "First name is required")
    @Size(max = 255, message = "First name must be at most 255 characters")
    private String firstName;

    @NotBlank(message = "Last name is required")
    @Size(max = 255, message = "Last name must be at most 255 characters")
    private String lastName;

    @NotNull(message = "Specialization ID is required")
    private Long specializationId;

    @NotBlank(message = "Qualification is required")
    @Size(max = 255, message = "Qualification must be at most 255 characters")
    private String qualification;

    @NotNull(message = "Experience is required")
    @PositiveOrZero(message = "Experience cannot be negative")
    private Integer experience;

    @NotNull(message = "Practice state is required")
    @Positive(message = "Select a valid practice state")
    @JsonDeserialize(using = StrictIntegerDeserializer.class)
    private Integer practiceStateCode;

    @NotNull(message = "Practice district is required")
    @Positive(message = "Select a valid practice district")
    @JsonDeserialize(using = StrictIntegerDeserializer.class)
    private Integer practiceDistrictCode;
}
