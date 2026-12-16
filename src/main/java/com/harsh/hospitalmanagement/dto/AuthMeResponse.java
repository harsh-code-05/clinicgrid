package com.harsh.hospitalmanagement.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class AuthMeResponse {

    private Long id;
    private String email;
    private String role;
    private String schedulingZoneId;

    public AuthMeResponse(Long id, String email, String role) {
        this(id, email, role, "Asia/Kolkata");
    }
}
