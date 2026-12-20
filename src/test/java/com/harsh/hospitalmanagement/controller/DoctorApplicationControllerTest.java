package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.security.WithMvcSecurity;
import com.harsh.hospitalmanagement.dto.*;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.GlobalExceptionHandler;
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;
import com.harsh.hospitalmanagement.service.DoctorApplicationService;
import com.harsh.hospitalmanagement.service.LgdDistrictDirectory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import com.harsh.hospitalmanagement.security.WithLocalUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.List;

import static com.harsh.hospitalmanagement.security.WithLocalUser.Factory.account;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = {DoctorApplicationController.class, PracticeDistrictController.class, GlobalExceptionHandler.class})
@Import(LgdDistrictDirectory.class)
@WithMvcSecurity
class DoctorApplicationControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DoctorApplicationService doctorApplicationService;

    @Test
    void publicPracticeDirectoryGroupsDistrictsByOfficialStateCode() throws Exception {
        mockMvc.perform(get("/api/v2/discovery/districts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(36))
                .andExpect(jsonPath("$[?(@.code == 9)].districts[*].code", hasItem(157)))
                .andExpect(jsonPath("$[?(@.code == 27)].districts[*].code", not(hasItem(157))));
    }

    // -----------------------------------------------------------------------
    // Helper: build a minimal DoctorApplication with all non-null fields
    // -----------------------------------------------------------------------

    private DoctorApplication buildApplication() {
        User user = new User();
        user.setId(1L);
        user.setEmail("applicant@example.com");
        user.setRole(Role.PATIENT);

        Specialization spec = new Specialization();
        spec.setId(1L);
        spec.setName("Cardiology");
        spec.setDescription("Heart diseases");

        DoctorApplication app = new DoctorApplication();
        app.setId(1L);
        app.setUser(user);
        app.setSpecialization(spec);
        app.setFirstName("Alice");
        app.setLastName("Smith");
        app.setQualification("MBBS");
        app.setExperience(5);
        app.setPracticeLgdDistrictCode(157);
        app.setStatus(ApplicationStatus.PENDING);
        app.setCreatedAt(LocalDateTime.now());
        return app;
    }

    // -----------------------------------------------------------------------
    // POST /api/doctor-applications/register — public endpoint
    // -----------------------------------------------------------------------

    @Test
    void registerDoctor_shouldReturn200_whenPublicAndValid() throws Exception {

        when(doctorApplicationService.registerDoctor(any(DoctorRegisterRequest.class)))
                .thenReturn(buildApplication());

        String json = """
                {
                    "email": "new@example.com",
                    "password": "password123",
                    "firstName": "Alice",
                    "lastName": "Smith",
                    "specializationId": 1,
                    "qualification": "MBBS",
                    "experience": 5,
                    "practiceStateCode": 9,
                    "practiceDistrictCode": 157
                }
                """;

        mockMvc.perform(post("/api/doctor-applications/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.firstName").value("Alice"))
                .andExpect(jsonPath("$.practiceDistrictCode").value(157));
    }

    @Test
    void registerDoctor_shouldReturn400_whenValidationFails() throws Exception {

        String json = """
                {
                    "email": "not-an-email",
                    "password": "short"
                }
                """;

        mockMvc.perform(post("/api/doctor-applications/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isBadRequest());
    }

    @Test
    void registerDoctorRejectsMissingPracticeDistrictBeforeCallingService() throws Exception {
        mockMvc.perform(post("/api/doctor-applications/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "email": "registrant@example.invalid",
                                    "password": "Fixture-Password-123",
                                    "firstName": "Alice",
                                    "lastName": "Smith",
                                    "specializationId": 1,
                                    "qualification": "MBBS",
                                    "experience": 5,
                                    "practiceStateCode": 9
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.practiceDistrictCode").value("Practice district is required"));
        verifyNoInteractions(doctorApplicationService);
    }

    @Test
    void registerDoctor_shouldReturn400_whenEmailAlreadyExists() throws Exception {

        when(doctorApplicationService.registerDoctor(any(DoctorRegisterRequest.class)))
                .thenThrow(new BadRequestException("Email already exists"));

        String json = """
                {
                    "email": "existing@example.com",
                    "password": "password123",
                    "firstName": "Alice",
                    "lastName": "Smith",
                    "specializationId": 1,
                    "qualification": "MBBS",
                    "experience": 5,
                    "practiceStateCode": 9,
                    "practiceDistrictCode": 157
                }
                """;

        mockMvc.perform(post("/api/doctor-applications/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Email already exists"));
    }

    // -----------------------------------------------------------------------
    // POST /api/doctor-applications/apply — authenticated
    // -----------------------------------------------------------------------

    @Test
    @WithLocalUser(username = "patient@example.com", roles = "PATIENT")
    void applyForDoctor_shouldReturn200_whenAuthenticatedPatient() throws Exception {

        when(doctorApplicationService.applyForDoctor(any(DoctorApplyRequest.class), anyLong()))
                .thenReturn(buildApplication());

        String json = """
                {
                    "firstName": "Alice",
                    "lastName": "Smith",
                    "specializationId": 1,
                    "qualification": "MBBS",
                    "experience": 5,
                    "practiceStateCode": 9,
                    "practiceDistrictCode": 157
                }
                """;

        mockMvc.perform(post("/api/doctor-applications/apply").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void applyForDoctor_shouldReturn401_whenUnauthenticated() throws Exception {

        String json = """
                {
                    "firstName": "Alice",
                    "lastName": "Smith",
                    "specializationId": 1,
                    "qualification": "MBBS",
                    "experience": 5,
                    "practiceStateCode": 9,
                    "practiceDistrictCode": 157
                }
                """;

        mockMvc.perform(post("/api/doctor-applications/apply").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isUnauthorized());
    }

    // -----------------------------------------------------------------------
    // GET /api/doctor-applications/pending — ADMIN only
    // -----------------------------------------------------------------------

    @Test
    @WithLocalUser(username = "admin@example.com", roles = "ADMIN")
    void getPendingApplications_shouldReturn200_whenCallerIsAdmin() throws Exception {

        when(doctorApplicationService.getPendingApplications())
                .thenReturn(List.of(buildApplication()));

        mockMvc.perform(get("/api/doctor-applications/pending"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("PENDING"));
    }

    @Test
    @WithLocalUser(username = "patient@example.com", roles = "PATIENT")
    void getPendingApplications_shouldReturn403_whenCallerIsPatient() throws Exception {

        mockMvc.perform(get("/api/doctor-applications/pending"))
                .andExpect(status().isForbidden());
    }

    @Test
    void getPendingApplications_shouldReturn401_whenUnauthenticated() throws Exception {

        mockMvc.perform(get("/api/doctor-applications/pending"))
                .andExpect(status().isUnauthorized());
    }

    // -----------------------------------------------------------------------
    // GET /api/doctor-applications/{id} — ADMIN only
    // -----------------------------------------------------------------------

    @Test
    @WithLocalUser(username = "admin@example.com", roles = "ADMIN")
    void getApplicationById_shouldReturn200_whenCallerIsAdmin() throws Exception {

        when(doctorApplicationService.getApplicationById(1L))
                .thenReturn(buildApplication());

        mockMvc.perform(get("/api/doctor-applications/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(1));
    }

    @Test
    @WithLocalUser(username = "patient@example.com", roles = "PATIENT")
    void getApplicationById_shouldReturn403_whenCallerIsPatient() throws Exception {

        mockMvc.perform(get("/api/doctor-applications/1"))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithLocalUser(username = "admin@example.com", roles = "ADMIN")
    void getApplicationById_shouldReturn404_whenNotFound() throws Exception {

        when(doctorApplicationService.getApplicationById(999L))
                .thenThrow(new ResourceNotFoundException("Doctor application not found"));

        mockMvc.perform(get("/api/doctor-applications/999"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Doctor application not found"));
    }

    // -----------------------------------------------------------------------
    // PATCH /api/doctor-applications/{id}/approve — ADMIN only
    // -----------------------------------------------------------------------

    @Test
    @WithLocalUser(username = "admin@example.com", roles = "ADMIN")
    void approveApplication_shouldReturn200_whenCallerIsAdmin() throws Exception {

        DoctorApplication approved = buildApplication();
        approved.setStatus(ApplicationStatus.APPROVED);

        when(doctorApplicationService.approveApplication(eq(1L), anyLong()))
                .thenReturn(approved);

        mockMvc.perform(patch("/api/doctor-applications/1/approve").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
    }

    @Test
    @WithLocalUser(username = "patient@example.com", roles = "PATIENT")
    void approveApplication_shouldReturn403_whenCallerIsPatient() throws Exception {

        mockMvc.perform(patch("/api/doctor-applications/1/approve").with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    void approveApplication_shouldReturn401_whenUnauthenticated() throws Exception {

        mockMvc.perform(patch("/api/doctor-applications/1/approve").with(csrf()))
                .andExpect(status().isUnauthorized());
    }

    // -----------------------------------------------------------------------
    // PATCH /api/doctor-applications/{id}/reject — ADMIN only
    // -----------------------------------------------------------------------

    @Test
    @WithLocalUser(username = "admin@example.com", roles = "ADMIN")
    void rejectApplication_shouldReturn200_whenCallerIsAdmin() throws Exception {

        DoctorApplication rejected = buildApplication();
        rejected.setStatus(ApplicationStatus.REJECTED);
        rejected.setRejectionReason("Insufficient credentials");

        when(doctorApplicationService.rejectApplication(eq(1L), anyString(), anyLong()))
                .thenReturn(rejected);

        String json = """
                { "reason": "Insufficient credentials" }
                """;

        mockMvc.perform(patch("/api/doctor-applications/1/reject").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("Insufficient credentials"));
    }

    @Test
    @WithLocalUser(username = "admin@example.com", roles = "ADMIN")
    void rejectApplication_shouldReturn400_whenReasonExceeds255Characters() throws Exception {

        String json = """
                { "reason": "%s" }
                """.formatted("x".repeat(256));

        mockMvc.perform(patch("/api/doctor-applications/1/reject").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.reason").exists());
    }

    @Test
    @WithLocalUser(username = "patient@example.com", roles = "PATIENT")
    void rejectApplication_shouldReturn403_whenCallerIsPatient() throws Exception {

        String json = """
                { "reason": "some reason" }
                """;

        mockMvc.perform(patch("/api/doctor-applications/1/reject").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isForbidden());
    }

    @Test
    void rejectApplication_shouldReturn401_whenUnauthenticated() throws Exception {

        String json = """
                { "reason": "some reason" }
                """;

        mockMvc.perform(patch("/api/doctor-applications/1/reject").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isUnauthorized());
    }

    // -----------------------------------------------------------------------
    // GET /api/doctor-applications/me — authenticated
    // -----------------------------------------------------------------------

    @Test
    @WithLocalUser(username = "patient@example.com", roles = "PATIENT")
    void getMyApplication_shouldReturn200_whenAuthenticated() throws Exception {

        when(doctorApplicationService.getMyApplication(account("patient@example.com").id()))
                .thenReturn(buildApplication());

        mockMvc.perform(get("/api/doctor-applications/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void getMyApplication_shouldReturn401_whenUnauthenticated() throws Exception {

        mockMvc.perform(get("/api/doctor-applications/me"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithLocalUser(username = "patient@example.com", roles = "PATIENT")
    void headRequestsFollowAdminAuthorizationRules() throws Exception {
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head("/api/doctor-applications/pending"))
                .andExpect(status().isForbidden());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head("/api/doctor-applications/1"))
                .andExpect(status().isForbidden());
    }

    @Test
    void registerDoctorRejectsFractionalDistrictCodeAndOversizedBcryptPassword() throws Exception {
        mockMvc.perform(post("/api/doctor-applications/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "email": "registrant@example.invalid",
                                    "password": "Fixture-Password-123",
                                    "firstName": "Alice",
                                    "lastName": "Smith",
                                    "specializationId": 1,
                                    "qualification": "MBBS",
                                    "experience": 5,
                                    "practiceStateCode": 9,
                                    "practiceDistrictCode": 157.5
                                }
                                """))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/doctor-applications/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "email": "registrant@example.invalid",
                                    "password": "%s",
                                    "firstName": "Alice",
                                    "lastName": "Smith",
                                    "specializationId": 1,
                                    "qualification": "MBBS",
                                    "experience": 5,
                                    "practiceStateCode": 9,
                                    "practiceDistrictCode": 157
                                }
                                """.formatted("€".repeat(25))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.password").exists());

        verifyNoInteractions(doctorApplicationService);
    }
}
