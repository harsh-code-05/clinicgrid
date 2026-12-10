package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.config.SensitiveResponseHeaders;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.dto.DoctorAvailabilityRequest;
import com.harsh.hospitalmanagement.dto.DoctorAvailabilityResponse;
import com.harsh.hospitalmanagement.dto.DoctorResponse;
import com.harsh.hospitalmanagement.dto.SpecializationResponse;
import com.harsh.hospitalmanagement.dto.UserResponse;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorAvailability;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.service.DoctorAvailabilityService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/doctor-availability")
public class DoctorAvailabilityController {

    private final DoctorAvailabilityService doctorAvailabilityService;
    private final String schedulingZoneId;

    public DoctorAvailabilityController(
            DoctorAvailabilityService doctorAvailabilityService) {
        this(doctorAvailabilityService, "Asia/Kolkata");
    }

    @Autowired
    public DoctorAvailabilityController(
            DoctorAvailabilityService doctorAvailabilityService,
            @Value("${hms.scheduling.zone-id:Asia/Kolkata}") String schedulingZoneId) {
        this.doctorAvailabilityService = doctorAvailabilityService;
        this.schedulingZoneId = ZoneId.of(schedulingZoneId != null && !schedulingZoneId.isBlank()
                ? schedulingZoneId.trim() : "Asia/Kolkata").getId();
    }

    @ModelAttribute
    void applySchedulingZoneHeader(HttpServletResponse response) {
        if (response != null) {
            response.setHeader("X-HMS-Scheduling-Zone", schedulingZoneId);
        }
    }

    @PostMapping
    public ResponseEntity<DoctorAvailabilityResponse> createAvailability(
            @Valid @RequestBody DoctorAvailabilityRequest request,
            Authentication authentication) {

        DoctorAvailability availability =
                doctorAvailabilityService.createAvailability(
                        request,
                        LocalAccount.require(authentication),
                        isAdmin(authentication)
                );

        return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(toResponse(availability, false));
    }

    @GetMapping
    public ResponseEntity<List<DoctorAvailabilityResponse>> listAvailabilities(
            @RequestParam Long doctorId,
            @RequestParam(required = false) LocalDate fromDate,
            @RequestParam(required = false) LocalDate toDate,
            Authentication authentication) {

        List<DoctorAvailability> availabilities = doctorAvailabilityService.listAvailabilitiesForManager(
                doctorId, fromDate, toDate, LocalAccount.require(authentication), isAdmin(authentication));
        Set<Long> retiredIds = doctorAvailabilityService.findRetiredAvailabilityIds(availabilities);
        List<DoctorAvailabilityResponse> body = availabilities.stream()
                .map(item -> toResponse(item, retiredIds.contains(item.getId())))
                .toList();
        return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(body);
    }

    @GetMapping("/{id}")
    public ResponseEntity<DoctorAvailabilityResponse> getAvailabilityById(
            @PathVariable Long id,
            Authentication authentication) {

        DoctorAvailability availability =
                doctorAvailabilityService.getAvailabilityByIdForManager(
                        id,
                        LocalAccount.require(authentication),
                        isAdmin(authentication));
        Set<Long> retiredIds = doctorAvailabilityService.findRetiredAvailabilityIds(List.of(availability));

        return SensitiveResponseHeaders.apply(ResponseEntity.ok())
                .body(toResponse(availability, retiredIds.contains(availability.getId())));
    }

    @PutMapping("/{id}")
    public ResponseEntity<DoctorAvailabilityResponse> updateAvailability(
            @PathVariable Long id,
            @Valid @RequestBody DoctorAvailabilityRequest request,
            Authentication authentication) {

        DoctorAvailability availability =
                doctorAvailabilityService.updateAvailability(
                        id,
                        request,
                        LocalAccount.require(authentication),
                        isAdmin(authentication)
                );
        Set<Long> retiredIds = doctorAvailabilityService.findRetiredAvailabilityIds(List.of(availability));

        return SensitiveResponseHeaders.apply(ResponseEntity.ok())
                .body(toResponse(availability, retiredIds.contains(availability.getId())));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Map<String, Object>> handleInvalidParameter(MethodArgumentTypeMismatchException failure) {
        return SensitiveResponseHeaders.apply(ResponseEntity.badRequest())
                .body(Map.of(
                        "status", 400,
                        "message", "Invalid value for parameter '" + failure.getName() + "'"));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    ResponseEntity<Map<String, Object>> handleMissingParameter(MissingServletRequestParameterException failure) {
        return SensitiveResponseHeaders.apply(ResponseEntity.badRequest())
                .body(Map.of(
                        "status", 400,
                        "message", "Missing required parameter '" + failure.getParameterName() + "'"));
    }

    private static boolean isAdmin(Authentication authentication) {
        return authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
    }

    private DoctorAvailabilityResponse toResponse(
            DoctorAvailability availability,
            boolean hasRetiredOffers) {

        Doctor doctor = availability.getDoctor();
        User user = doctor.getUser();
        Specialization specialization = doctor.getSpecialization();

        UserResponse userResponse = new UserResponse();
        userResponse.setId(user.getId());
        userResponse.setEmail(user.getEmail());
        userResponse.setRole(user.getRole());

        SpecializationResponse specializationResponse =
                new SpecializationResponse();
        specializationResponse.setId(specialization.getId());
        specializationResponse.setName(specialization.getName());
        specializationResponse.setDescription(
                specialization.getDescription());

        DoctorResponse doctorResponse = new DoctorResponse();
        doctorResponse.setId(doctor.getId());
        doctorResponse.setFirstName(doctor.getFirstName());
        doctorResponse.setLastName(doctor.getLastName());
        doctorResponse.setQualification(doctor.getQualification());
        doctorResponse.setExperience(doctor.getExperience());
        doctorResponse.setUser(userResponse);
        doctorResponse.setSpecialization(specializationResponse);

        DoctorAvailabilityResponse response =
                new DoctorAvailabilityResponse();

        response.setId(availability.getId());
        response.setDate(availability.getDate());
        response.setStartTime(availability.getStartTime());
        response.setEndTime(availability.getEndTime());
        response.setLocationId(availability.getLocation() == null ? null : availability.getLocation().getId());
        response.setConsultationMode(availability.getConsultationMode());
        response.setHasRetiredOffers(hasRetiredOffers);
        response.setDoctor(doctorResponse);

        return response;
    }
}
