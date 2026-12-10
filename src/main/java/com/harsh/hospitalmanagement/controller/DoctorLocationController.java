package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.config.SensitiveResponseHeaders;
import com.harsh.hospitalmanagement.dto.DoctorLocationPatchRequest;
import com.harsh.hospitalmanagement.dto.DoctorLocationRequest;
import com.harsh.hospitalmanagement.dto.DoctorLocationResponse;
import com.harsh.hospitalmanagement.dto.DoctorVideoFeeRequest;
import com.harsh.hospitalmanagement.dto.PracticeDistrictResponse;
import com.harsh.hospitalmanagement.dto.PracticeDistrictUpdateRequest;
import com.harsh.hospitalmanagement.entity.DoctorLocation;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.service.DoctorLocationService;
import com.harsh.hospitalmanagement.service.DoctorLocationService.ClinicDetails;
import com.harsh.hospitalmanagement.service.DoctorLocationService.PartialClinicDetails;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.net.URI;
import java.util.List;
import java.util.Map;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/doctors/{doctorId}")
public class DoctorLocationController {

    private final DoctorLocationService locationService;

    public DoctorLocationController(DoctorLocationService locationService) {
        this.locationService = locationService;
    }

    @PostMapping("/locations")
    public ResponseEntity<DoctorLocationResponse> create(
            @PathVariable long doctorId,
            @Valid @RequestBody DoctorLocationRequest request,
            Authentication authentication) {
        var clinic = locationService.create(positiveId(doctorId, "Doctor ID"), toDetails(request), authentication);
        var location = URI.create("/api/doctors/" + doctorId + "/locations/" + clinic.getId());
        return SensitiveResponseHeaders.apply(ResponseEntity.created(location)).body(toResponse(clinic));
    }

    @GetMapping("/locations")
    public ResponseEntity<List<DoctorLocationResponse>> list(
            @PathVariable long doctorId,
            @RequestParam(defaultValue = "false") boolean includeInactive,
            Authentication authentication) {
        var body = locationService.list(positiveId(doctorId, "Doctor ID"), includeInactive, authentication).stream()
                .map(DoctorLocationController::toResponse)
                .toList();
        return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(body);
    }

    @GetMapping("/locations/{locationId}")
    public ResponseEntity<DoctorLocationResponse> get(
            @PathVariable long doctorId,
            @PathVariable long locationId,
            Authentication authentication) {
        return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(toResponse(locationService.get(
                positiveId(doctorId, "Doctor ID"),
                positiveId(locationId, "Clinic ID"),
                authentication)));
    }

    @PutMapping("/locations/{locationId}")
    public ResponseEntity<DoctorLocationResponse> update(
            @PathVariable long doctorId,
            @PathVariable long locationId,
            @Valid @RequestBody DoctorLocationRequest request,
            Authentication authentication) {
        return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(toResponse(locationService.update(
                positiveId(doctorId, "Doctor ID"),
                positiveId(locationId, "Clinic ID"), toDetails(request), authentication)));
    }

    @PatchMapping("/locations/{locationId}")
    public ResponseEntity<DoctorLocationResponse> patch(
            @PathVariable long doctorId,
            @PathVariable long locationId,
            @Valid @RequestBody DoctorLocationPatchRequest request,
            Authentication authentication) {
        return SensitiveResponseHeaders.apply(ResponseEntity.ok()).body(toResponse(locationService.patch(
                positiveId(doctorId, "Doctor ID"),
                positiveId(locationId, "Clinic ID"),
                toPartialDetails(request),
                authentication)));
    }

    @DeleteMapping("/locations/{locationId}")
    public ResponseEntity<Void> archive(
            @PathVariable long doctorId, @PathVariable long locationId, Authentication authentication) {
        locationService.archive(positiveId(doctorId, "Doctor ID"), positiveId(locationId, "Clinic ID"), authentication);
        return SensitiveResponseHeaders.apply(ResponseEntity.noContent()).build();
    }

    @PutMapping("/video-fee")
    public ResponseEntity<Void> setVideoFee(
            @PathVariable long doctorId,
            @Valid @RequestBody DoctorVideoFeeRequest request,
            Authentication authentication) {
        locationService.setVideoFee(positiveId(doctorId, "Doctor ID"), request.fee(), authentication);
        return SensitiveResponseHeaders.apply(ResponseEntity.noContent()).build();
    }

    @PutMapping("/practice-district")
    public ResponseEntity<PracticeDistrictResponse> updatePracticeDistrict(
            @PathVariable long doctorId,
            @Valid @RequestBody PracticeDistrictUpdateRequest request,
            Authentication authentication) {
        var details = locationService.updatePracticeDistrict(
                positiveId(doctorId, "Doctor ID"),
                request.practiceStateCode(),
                request.practiceDistrictCode(),
                authentication);
        return SensitiveResponseHeaders.apply(ResponseEntity.ok())
                .body(new PracticeDistrictResponse(
                        details.stateCode(),
                        details.stateName(),
                        details.districtCode(),
                        details.districtName()));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Map<String, Object>> handleInvalidParameter(MethodArgumentTypeMismatchException failure) {
        return SensitiveResponseHeaders.apply(ResponseEntity.badRequest())
                .body(Map.of(
                        "status", 400,
                        "message", "Invalid value for parameter '" + failure.getName() + "'"));
    }

    private static long positiveId(long id, String field) {
        if (id <= 0) {
            throw new BadRequestException(field + " must be a positive integer");
        }
        return id;
    }

    private static ClinicDetails toDetails(DoctorLocationRequest request) {
        return new ClinicDetails(request.clinicName(), request.addressLine1(), request.addressLine2(),
                request.locality(), request.city(), request.state(), request.postalCode(), request.contactPhone(),
                request.inClinicFee(), request.active(), request.lgdDistrictCode());
    }

    private static PartialClinicDetails toPartialDetails(DoctorLocationPatchRequest request) {
        return new PartialClinicDetails(request.clinicName(), request.addressLine1(), request.addressLine2(),
                request.locality(), request.city(), request.state(), request.postalCode(), request.contactPhone(),
                request.inClinicFee(), request.active(), request.lgdDistrictCode(), request.clearLgdDistrict());
    }

    private static DoctorLocationResponse toResponse(DoctorLocation clinic) {
        return new DoctorLocationResponse(clinic.getId(), clinic.getClinicName(), clinic.getAddressLine1(),
                clinic.getAddressLine2(), clinic.getLocality(), clinic.getCity(), clinic.getState(),
                clinic.getPostalCode(), clinic.getContactPhone(), clinic.getInClinicFee(), clinic.isActive(),
                clinic.getLgdDistrictCode());
    }
}
