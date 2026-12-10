package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.dto.*;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.service.DoctorApplicationService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/doctor-applications")
public class DoctorApplicationController {

    private final DoctorApplicationService doctorApplicationService;
    private final UserRepository userRepository;

    public DoctorApplicationController(DoctorApplicationService doctorApplicationService) {
        this(doctorApplicationService, null);
    }

    @Autowired
    public DoctorApplicationController(
            DoctorApplicationService doctorApplicationService,
            @Autowired(required = false) UserRepository userRepository) {
        this.doctorApplicationService = doctorApplicationService;
        this.userRepository = userRepository;
    }

    /**
     * Public: unauthenticated doctor registration.
     * Creates a User (PATIENT role) and a pending DoctorApplication.
     */
    @PostMapping("/register")
    public ResponseEntity<DoctorApplicationResponse> registerDoctor(
            @Valid @RequestBody DoctorRegisterRequest request) {

        DoctorApplication application =
                doctorApplicationService.registerDoctor(request);

        return ResponseEntity.ok(toResponse(application));
    }

    /**
     * Authenticated: existing PATIENT (e.g. Google OAuth user) submits a doctor application.
     */
    @PostMapping("/apply")
    public ResponseEntity<DoctorApplicationResponse> applyForDoctor(
            @Valid @RequestBody DoctorApplyRequest request,
            Authentication authentication) {

        DoctorApplication application =
                doctorApplicationService.applyForDoctor(
                        request,
                        LocalAccount.require(authentication).id()
                );

        return ResponseEntity.ok(toResponse(application));
    }

    /**
     * Authenticated: applicant checks their own application status.
     */
    @GetMapping("/me")
    public ResponseEntity<DoctorApplicationResponse> getMyApplication(
            Authentication authentication) {

        DoctorApplication application =
                doctorApplicationService.getMyApplication(LocalAccount.require(authentication).id());

        return ResponseEntity.ok(toResponse(application));
    }

    /**
     * ADMIN only: list all pending doctor applications.
     */
    @GetMapping("/pending")
    public ResponseEntity<List<DoctorApplicationResponse>> getPendingApplications(
            Authentication authentication) {
        requireAdminAccess(authentication);

        List<DoctorApplicationResponse> responses =
                doctorApplicationService.getPendingApplications()
                        .stream()
                        .map(this::toResponse)
                        .toList();

        return ResponseEntity.ok(responses);
    }

    /**
     * ADMIN only: view a specific application by ID.
     */
    @GetMapping("/{id}")
    public ResponseEntity<DoctorApplicationResponse> getApplicationById(
            @PathVariable Long id,
            Authentication authentication) {
        requireAdminAccess(authentication);

        DoctorApplication application =
                doctorApplicationService.getApplicationById(id);

        return ResponseEntity.ok(toResponse(application));
    }

    private void requireAdminAccess(Authentication authentication) {
        LocalAccount actor = LocalAccount.require(authentication);
        if (userRepository != null) {
            if (userRepository.findRoleById(actor.id()).orElse(null) != Role.ADMIN) {
                throw new ForbiddenException("Only admins can review doctor applications");
            }
            return;
        }
        boolean hasAdminAuthority = authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
        if (!hasAdminAuthority) {
            throw new ForbiddenException("Only admins can review doctor applications");
        }
    }

    /**
     * ADMIN only: approve a pending application.
     */
    @PatchMapping("/{id}/approve")
    public ResponseEntity<DoctorApplicationResponse> approveApplication(
            @PathVariable Long id,
            Authentication authentication) {

        DoctorApplication application =
                doctorApplicationService.approveApplication(
                        id,
                        LocalAccount.require(authentication).id()
                );

        return ResponseEntity.ok(toResponse(application));
    }

    /**
     * ADMIN only: reject a pending application with an optional reason.
     */
    @PatchMapping("/{id}/reject")
    public ResponseEntity<DoctorApplicationResponse> rejectApplication(
            @PathVariable Long id,
            @Valid @RequestBody RejectApplicationRequest request,
            Authentication authentication) {

        DoctorApplication application =
                doctorApplicationService.rejectApplication(
                        id,
                        request.getReason(),
                        LocalAccount.require(authentication).id()
                );

        return ResponseEntity.ok(toResponse(application));
    }

    // -----------------------------------------------------------------------
    // Mapping helper
    // -----------------------------------------------------------------------

    private DoctorApplicationResponse toResponse(DoctorApplication application) {

        UserResponse userResponse = new UserResponse();
        userResponse.setId(application.getUser().getId());
        userResponse.setEmail(application.getUser().getEmail());
        userResponse.setRole(application.getUser().getRole());

        SpecializationResponse specializationResponse = new SpecializationResponse();
        specializationResponse.setId(application.getSpecialization().getId());
        specializationResponse.setName(application.getSpecialization().getName());
        specializationResponse.setDescription(application.getSpecialization().getDescription());

        DoctorApplicationResponse response = new DoctorApplicationResponse();
        response.setId(application.getId());
        response.setStatus(application.getStatus());
        response.setRejectionReason(application.getRejectionReason());
        response.setCreatedAt(application.getCreatedAt());
        response.setReviewedAt(application.getReviewedAt());
        response.setFirstName(application.getFirstName());
        response.setLastName(application.getLastName());
        response.setQualification(application.getQualification());
        response.setExperience(application.getExperience());
        response.setPracticeDistrictCode(application.getPracticeLgdDistrictCode());
        response.setUser(userResponse);
        response.setSpecialization(specializationResponse);

        return response;
    }
}
