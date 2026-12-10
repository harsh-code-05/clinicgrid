package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.service.DoctorDiscoveryService;
import com.harsh.hospitalmanagement.service.DoctorService;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.harsh.hospitalmanagement.enums.VerificationStatus.REJECTED;
import static com.harsh.hospitalmanagement.enums.VerificationStatus.UNVERIFIED;
import static com.harsh.hospitalmanagement.enums.VerificationStatus.VERIFIED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:doctor_directory;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.open-in-view=false",
        "spring.sql.init.mode=never",
        "hms.document-storage.enabled=false"
})
@AutoConfigureMockMvc
@Transactional
class DoctorDirectoryIntegrationTest {
    private static final String DIRECTORY = "/api/doctors";

    @Autowired private MockMvc mvc;
    @Autowired private UserRepository users;
    @Autowired private DoctorRepository doctors;
    @Autowired private DoctorApplicationRepository applications;
    @Autowired private SpecializationRepository specializations;
    @Autowired private DoctorService service;

    private Specialization specialization;
    private User patient;
    private User admin;
    private Doctor approved;
    private Doctor legacy;
    private Doctor pending;
    private Doctor rejected;
    private Doctor unverified;
    private Doctor rejectedVerification;
    private Doctor nonDoctorAccount;

    @BeforeEach
    void setUp() {
        var spec = new Specialization();
        spec.setName("Directory Cardiology");
        specialization = specializations.save(spec);
        patient = user("patient", Role.PATIENT);
        admin = user("admin", Role.ADMIN);
        approved = doctor("Approved", VERIFIED, ApplicationStatus.APPROVED, Role.DOCTOR);
        legacy = doctor("Legacy", VERIFIED, null, Role.DOCTOR);
        pending = doctor("Pending", VERIFIED, ApplicationStatus.PENDING, Role.DOCTOR);
        rejected = doctor("Rejected", VERIFIED, ApplicationStatus.REJECTED, Role.DOCTOR);
        unverified = doctor("Unverified", UNVERIFIED, ApplicationStatus.APPROVED, Role.DOCTOR);
        rejectedVerification = doctor("RejectedVerification", REJECTED, ApplicationStatus.APPROVED, Role.DOCTOR);
        nonDoctorAccount = doctor("RoleChanged", VERIFIED, ApplicationStatus.APPROVED, Role.PATIENT);
    }

    @Test
    void directoryAndIdLookupRequireAuthentication() throws Exception {
        mvc.perform(get(DIRECTORY)).andExpect(status().isUnauthorized());
        mvc.perform(get(DIRECTORY + "/{id}", approved.getId())).andExpect(status().isUnauthorized());
    }

    @Test
    void patientGetsOnlyEligibleProfilesAndTheExactPublicJsonFields() throws Exception {
        var session = session(patient);
        List<Integer> ids = JsonPath.read(mvc.perform(get(DIRECTORY).session(session))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn().getResponse().getContentAsString(), "$[*].id");
        assertThat(ids).containsExactly(approved.getId().intValue(), legacy.getId().intValue());

        assertPublicProfile(mvc.perform(get(DIRECTORY).session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$[0]");
        assertPublicProfile(mvc.perform(get(DIRECTORY + "/{id}", approved.getId()).session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$");
    }

    @Test
    void directLookupReturnsSameNotFoundForHiddenAndMissingDoctors() throws Exception {
        var session = session(patient);
        for (long id : List.of(pending.getId(), rejected.getId(), unverified.getId(),
                rejectedVerification.getId(), nonDoctorAccount.getId(), Long.MAX_VALUE)) {
            mvc.perform(get(DIRECTORY + "/{id}", id).session(session))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.message").value("Doctor not found"))
                    .andExpect(jsonPath("$.user").doesNotExist())
                    .andExpect(jsonPath("$.verificationStatus").doesNotExist());
        }
    }

    @Test
    void anotherDoctorUsesThePublicDirectoryAndKeepsTheirOwnManagementView() throws Exception {
        var session = session(pending.getUser());
        mvc.perform(get(DIRECTORY + "/{id}", rejected.getId()).session(session))
                .andExpect(status().isNotFound());
        mvc.perform(get(DIRECTORY + "/{id}", pending.getId()).session(session))
                .andExpect(status().isNotFound());
        assertPublicProfile(mvc.perform(get(DIRECTORY + "/{id}", approved.getId()).session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$");

        mvc.perform(get(DIRECTORY + "/me").session(session))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.id").value(pending.getId().intValue()))
                .andExpect(jsonPath("$.applicationStatus").value("PENDING"));
    }

    @Test
    void adminRetainsManagementListAndDirectAccess() throws Exception {
        var session = session(admin);
        List<Integer> ids = JsonPath.read(mvc.perform(get(DIRECTORY).session(session))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn().getResponse().getContentAsString(), "$[*].id");
        assertThat(ids).contains(pending.getId().intValue(), rejected.getId().intValue(), unverified.getId().intValue());

        mvc.perform(get(DIRECTORY + "/{id}", rejectedVerification.getId()).session(session))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.verificationStatus").value("REJECTED"))
                .andExpect(jsonPath("$.user.email").value(rejectedVerification.getUser().getEmail()))
                .andExpect(jsonPath("$.user.role").value("DOCTOR"));
    }

    @Test
    void staleAdminSessionCannotRetrievePrivateDirectoryData() throws Exception {
        var staleSession = session(admin);
        admin.setRole(Role.PATIENT);
        users.saveAndFlush(admin);

        mvc.perform(get(DIRECTORY + "/{id}", rejected.getId()).session(staleSession))
                .andExpect(status().isNotFound());
        var actor = new LocalAccount(admin.getId(), admin.getEmail());
        assertThat(doctors.findAdminDoctors(actor.id())).isEmpty();
        assertThat(doctors.findAdminDoctorById(rejected.getId(), actor.id())).isEmpty();
        assertThatThrownBy(() -> service.getAdminDoctors(actor)).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> service.getAdminDoctor(rejected.getId(), actor)).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void ordinaryListReturnsBoundedOrderedPages() throws Exception {
        var session = session(patient);
        var expected = new ArrayList<>(List.of(approved.getId().intValue(), legacy.getId().intValue()));
        for (int i = 0; i < DoctorDiscoveryService.MAX_DISCOVERY_RESULTS; i++) {
            expected.add(doctor("Page" + i, VERIFIED, null, Role.DOCTOR).getId().intValue());
        }
        int limit = DoctorDiscoveryService.MAX_DISCOVERY_RESULTS;
        List<Integer> page0 = JsonPath.read(mvc.perform(get(DIRECTORY).session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$[*].id");
        List<Integer> page1 = JsonPath.read(mvc.perform(get(DIRECTORY).param("page", "1").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$[*].id");
        assertThat(page0).containsExactlyElementsOf(expected.subList(0, limit));
        assertThat(page1).containsExactlyElementsOf(expected.subList(limit, expected.size()));

        mvc.perform(get(DIRECTORY).param("page", "-1").session(session)).andExpect(status().isBadRequest());
        mvc.perform(get(DIRECTORY).param("page", "1001").session(session)).andExpect(status().isBadRequest());
    }

    private static void assertPublicProfile(String response, String path) {
        Map<String, Object> profile = JsonPath.read(response, path);
        assertThat(profile).containsOnlyKeys("id", "firstName", "lastName", "qualification", "experience", "specialization");
        Map<String, Object> spec = JsonPath.read(response, path + ".specialization");
        assertThat(spec).containsOnlyKeys("id", "name");
    }

    private User user(String name, Role role) {
        var user = new User();
        user.setEmail(name.toLowerCase(java.util.Locale.ROOT) + "@directory.example.invalid");
        user.setPassword("test-account");
        user.setRole(role);
        return users.save(user);
    }

    private Doctor doctor(String name, VerificationStatus status, ApplicationStatus applicationStatus, Role role) {
        var doctor = new Doctor();
        doctor.setUser(user(name, role));
        doctor.setFirstName(name);
        doctor.setLastName("Doctor");
        doctor.setSpecialization(specialization);
        doctor.setQualification("MD");
        doctor.setExperience(12);
        doctor.setVerificationStatus(status);
        doctor.setRegistrationNumber("internal-record-" + name);
        doctors.save(doctor);

        if (applicationStatus != null) {
            var application = new DoctorApplication();
            application.setUser(doctor.getUser());
            application.setSpecialization(specialization);
            application.setFirstName(doctor.getFirstName());
            application.setLastName(doctor.getLastName());
            application.setQualification(doctor.getQualification());
            application.setExperience(doctor.getExperience());
            application.setStatus(applicationStatus);
            if (applicationStatus == ApplicationStatus.REJECTED) {
                application.setRejectionReason("Private fixture review");
            }
            applications.save(application);
        }
        return doctor;
    }

    private static MockHttpSession session(User user) {
        var account = new LocalAccount(user.getId(), user.getEmail());
        var principal = new LocalAccount.PasswordPrincipal(account, user.getPassword(), user.getRole());
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities()));
        var session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        return session;
    }
}
