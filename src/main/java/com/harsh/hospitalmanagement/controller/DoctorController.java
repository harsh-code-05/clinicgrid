package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.config.SensitiveResponseHeaders;
import com.harsh.hospitalmanagement.dto.DoctorManagementProfileResponse;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.dto.DoctorRequest;
import com.harsh.hospitalmanagement.dto.DoctorResponse;
import com.harsh.hospitalmanagement.dto.DoctorUpdateRequest;
import com.harsh.hospitalmanagement.dto.SpecializationResponse;
import com.harsh.hospitalmanagement.dto.UserResponse;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.service.DoctorService;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/doctors")
public class DoctorController {

    private final DoctorService doctorService;

    public DoctorController(DoctorService doctorService) {
        this.doctorService = doctorService;
    }

    @PostMapping("/register")
    public ResponseEntity<DoctorResponse> registerDoctor(
            @Valid @RequestBody com.harsh.hospitalmanagement.dto.DoctorRegisterRequest request) {

        Doctor doctor = doctorService.registerDoctor(request);
        return ResponseEntity.status(org.springframework.http.HttpStatus.CREATED).body(toResponse(doctor));
    }

    @PostMapping
    public ResponseEntity<DoctorResponse> createDoctor(
            @Valid @RequestBody DoctorRequest request,
            Authentication authentication) {

        String adminEmail = LocalAccount.require(authentication).email();
        Doctor doctor = doctorService.createDoctor(request, adminEmail);

        return ResponseEntity.ok(toResponse(doctor));
    }

    @PutMapping("/{id}")
    public ResponseEntity<DoctorResponse> updateDoctor(
            @PathVariable Long id,
            @Valid @RequestBody DoctorUpdateRequest request,
            Authentication authentication) {

        String adminEmail = LocalAccount.require(authentication).email();
        Doctor doctor = doctorService.updateDoctor(id, request, adminEmail);

        return ResponseEntity.ok(toResponse(doctor));
    }

    @GetMapping("/me")
    public ResponseEntity<DoctorManagementProfileResponse> getMyManagementProfile(
            Authentication authentication) {
        DoctorManagementProfileResponse profile = doctorService.getMyManagementProfile(
                LocalAccount.require(authentication));
        return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(profile);
    }

    @GetMapping
    public ResponseEntity<?> getAllDoctors(@RequestParam(defaultValue = "0") int page,
                                           Authentication authentication) {
        if (isAdministrator(authentication)) {
            List<DoctorResponse> responses = doctorService.getAdminDoctors(LocalAccount.require(authentication))
                    .stream()
                    .map(this::toResponse)
                    .toList();
            return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(responses);
        }
        return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(doctorService.getDirectoryDoctors(page));
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getDoctorById(@PathVariable Long id, Authentication authentication) {
        if (isAdministrator(authentication)) {
            Doctor doctor = doctorService.getAdminDoctor(id, LocalAccount.require(authentication));
            return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(toResponse(doctor));
        }
        return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(doctorService.getDirectoryDoctor(id));
    }

    private static boolean isAdministrator(Authentication authentication) {
        return authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
    }

    private DoctorResponse toResponse(Doctor doctor) {

        User user = doctor.getUser();

        UserResponse userResponse = new UserResponse();
        userResponse.setId(user.getId());
        userResponse.setEmail(user.getEmail());
        userResponse.setRole(user.getRole());

        Specialization specialization = doctor.getSpecialization();

        SpecializationResponse specializationResponse =
                new SpecializationResponse();

        specializationResponse.setId(specialization.getId());
        specializationResponse.setName(specialization.getName());
        specializationResponse.setDescription(specialization.getDescription());

        DoctorResponse response = new DoctorResponse();

        response.setId(doctor.getId());
        response.setFirstName(doctor.getFirstName());
        response.setLastName(doctor.getLastName());
        response.setQualification(doctor.getQualification());
        response.setExperience(doctor.getExperience());
        response.setVerificationStatus(doctor.getVerificationStatus());
        response.setUser(userResponse);
        response.setSpecialization(specializationResponse);

        return response;
    }
}