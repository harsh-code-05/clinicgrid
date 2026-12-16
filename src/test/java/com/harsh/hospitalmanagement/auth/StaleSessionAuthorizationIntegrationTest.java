package com.harsh.hospitalmanagement.auth;

import com.harsh.hospitalmanagement.dto.DoctorRegisterRequest;
import com.harsh.hospitalmanagement.dto.PatientRegisterRequest;
import com.harsh.hospitalmanagement.entity.Appointment;
import com.harsh.hospitalmanagement.entity.AppointmentSlot;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.DoctorAvailability;
import com.harsh.hospitalmanagement.entity.DoctorLocation;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.Specialization;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.AppointmentStatus;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.enums.SlotStatus;
import com.harsh.hospitalmanagement.enums.VerificationStatus;
import com.harsh.hospitalmanagement.repository.AppointmentRepository;
import com.harsh.hospitalmanagement.repository.AppointmentSlotRepository;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorAvailabilityRepository;
import com.harsh.hospitalmanagement.repository.DoctorLocationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.PatientRepository;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.datasource.url=jdbc:h2:mem:stale_session_auth_test;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
        "app.frontend.url=http://localhost:5173/",
        "app.cors.allowed-origins=http://localhost:5173"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StaleSessionAuthorizationIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired private UserRepository userRepository;
    @Autowired private PatientRepository patientRepository;
    @Autowired private DoctorRepository doctorRepository;
    @Autowired private DoctorApplicationRepository doctorApplications;
    @Autowired private SpecializationRepository specializationRepository;
    @Autowired private AppointmentRepository appointmentRepository;
    @Autowired private AppointmentSlotRepository appointmentSlotRepository;
    @Autowired private DoctorAvailabilityRepository doctorAvailabilityRepository;
    @Autowired private DoctorLocationRepository doctorLocationRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ObjectMapper mapper;

    private Long specializationId;

    @BeforeEach
    void setUp() {
        if (specializationRepository.count() == 0) {
            Specialization spec = new Specialization();
            spec.setName("Cardiology");
            spec.setDescription("Heart and vascular health");
            specializationId = specializationRepository.save(spec).getId();
        } else {
            specializationId = specializationRepository.findAll().get(0).getId();
        }
    }

    @Test
    @DisplayName("Stale ROLE_DOCTOR session is blocked across /api/auth/me, appointments, and slot generation")
    void staleDoctorSessionBlockedAcrossAppointmentAndSchedulingRoutes() throws Exception {
        String adminEmail = "stale.doc.admin@hms-test.org";
        String adminPass = "StaleDocAdmin123!";
        ensureUser(adminEmail, adminPass, Role.ADMIN);

        String docEmail = "stale.doc.user@hms-test.org";
        String docPass = "StaleDocUser123!";
        HttpClient docClient = registerDoctorAndLogin(docEmail, docPass);
        User docUser = userRepository.findByEmailIgnoreCase(docEmail).orElseThrow();
        Doctor rejectedDoc = doctorRepository.findByUser_Id(docUser.getId()).orElseThrow();
        DoctorApplication app = doctorApplications.findByUser_Id(docUser.getId()).orElseThrow();

        User patientUser = ensureUser("stale.doc.patient@hms-test.org", "Pass123456!", Role.PATIENT);
        Patient otherPatient = createPatientRecord(patientUser, "Other", "Patient");
        DoctorAvailability availability = saveAvailability(rejectedDoc, LocalDate.now().plusDays(12),
                LocalTime.of(10, 0), LocalTime.of(11, 0), ConsultationMode.VIDEO);
        DoctorLocation clinic = new DoctorLocation();
        clinic.setDoctor(rejectedDoc);
        clinic.setClinicName("Demoted Doctor Clinic");
        clinic.setAddressLine1("10 Main Street");
        clinic.setLocality("Central");
        clinic.setCity("Kanpur");
        clinic.setState("Uttar Pradesh");
        clinic.setPostalCode("208001");
        clinic.setContactPhone("9876543210");
        clinic.setInClinicFee(new BigDecimal("400.00"));
        clinic.setActive(true);
        clinic.setArchived(false);
        clinic = doctorLocationRepository.save(clinic);
        AppointmentSlot slot = saveSlot(rejectedDoc, availability, availability.getDate(),
                LocalTime.of(10, 0), LocalTime.of(10, 30), SlotStatus.BOOKED);
        Appointment appointment = saveConfirmedAppointment(rejectedDoc, otherPatient, slot, "Initial checkup");

        HttpClient adminClient = loginClient(adminEmail, adminPass);
        String rejectCsrf = getCsrfToken(adminClient);
        HttpResponse<String> rejectResp = adminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/doctor-applications/" + app.getId() + "/reject")))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", rejectCsrf)
                .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"reason\":\"License expired\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(rejectResp.statusCode()).isEqualTo(200);

        HttpResponse<String> meResp = docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/me")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(meResp.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(meResp.body()).get("role").asString()).isEqualTo("ROLE_PATIENT");

        String staleCsrf = getCsrfToken(docClient);
        assertThat(docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/appointments/" + appointment.getId() + "/cancel")))
                .header("X-CSRF-TOKEN", staleCsrf)
                .method("PATCH", HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/appointments/" + appointment.getId() + "/complete")))
                .header("X-CSRF-TOKEN", staleCsrf)
                .method("PATCH", HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/appointments/" + appointment.getId())))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        HttpResponse<String> listResp = docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/appointments")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(listResp.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(listResp.body())).isEmpty();

        assertThat(docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/appointment-slots/" + availability.getId() + "/generate")))
                .header("X-CSRF-TOKEN", staleCsrf)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/doctors/me")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/doctors/" + rejectedDoc.getId() + "/locations?includeInactive=true")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/doctors/" + rejectedDoc.getId() + "/locations/" + clinic.getId())))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/doctors/" + rejectedDoc.getId() + "/locations/" + clinic.getId())))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", staleCsrf)
                .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"clinicName\":\"Stale Bypass\"}"))
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(docClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/doctors/" + rejectedDoc.getId() + "/practice-district")))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", staleCsrf)
                .PUT(HttpRequest.BodyPublishers.ofString("{\"practiceStateCode\":9,\"practiceDistrictCode\":156}"))
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
    }

    @Test
    @DisplayName("Stale ROLE_PATIENT session cannot bypass V1/V2 booking or patient bills after doctor promotion")
    void stalePatientSessionBlockedAfterDoctorPromotionOnBookingAndPatientRoutes() throws Exception {
        String adminEmail = "promo.admin@hms-test.org";
        String adminPass = "PromoAdmin123!";
        ensureUser(adminEmail, adminPass, Role.ADMIN);

        User activeDocUser = ensureUser("promo.activedoc@hms-test.org", "DocPass123!", Role.DOCTOR);
        Specialization spec = specializationRepository.findById(specializationId).orElseThrow();
        Doctor activeDoc = new Doctor();
        activeDoc.setUser(activeDocUser);
        activeDoc.setFirstName("Maya");
        activeDoc.setLastName("Rao");
        activeDoc.setSpecialization(spec);
        activeDoc.setQualification("MD");
        activeDoc.setExperience(8);
        activeDoc.setVerificationStatus(VerificationStatus.VERIFIED);
        activeDoc.setVideoConsultationFee(new BigDecimal("600.00"));
        activeDoc = doctorRepository.save(activeDoc);

        DoctorAvailability availability = saveAvailability(activeDoc, LocalDate.now().plusDays(14),
                LocalTime.of(14, 0), LocalTime.of(15, 0), ConsultationMode.VIDEO);
        AppointmentSlot openSlot = saveSlot(activeDoc, availability, availability.getDate(),
                LocalTime.of(14, 0), LocalTime.of(14, 30), SlotStatus.AVAILABLE);

        String applicantEmail = "promo.applicant@hms-test.org";
        String applicantPass = "PromoApplicant123!";
        HttpClient applicantClient = registerPatientAndLogin(applicantEmail, applicantPass);
        User applicantUser = userRepository.findByEmailIgnoreCase(applicantEmail).orElseThrow();
        Patient applicantPatient = patientRepository.findByUser_Id(applicantUser.getId()).orElseThrow();

        DoctorApplication pendingApp = new DoctorApplication();
        pendingApp.setUser(applicantUser);
        pendingApp.setSpecialization(spec);
        pendingApp.setFirstName("Arjun");
        pendingApp.setLastName("Verma");
        pendingApp.setQualification("MBBS");
        pendingApp.setExperience(4);
        pendingApp.setStatus(ApplicationStatus.PENDING);
        pendingApp.setCreatedAt(LocalDateTime.now());
        pendingApp = doctorApplications.save(pendingApp);

        HttpClient adminClient = loginClient(adminEmail, adminPass);
        String approveCsrf = getCsrfToken(adminClient);
        HttpResponse<String> approveResp = adminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/doctor-applications/" + pendingApp.getId() + "/approve")))
                .header("X-CSRF-TOKEN", approveCsrf)
                .method("PATCH", HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(approveResp.statusCode()).isEqualTo(200);

        HttpResponse<String> meResp = applicantClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/me")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(meResp.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(meResp.body()).get("role").asString()).isEqualTo("ROLE_DOCTOR");

        String staleCsrf = getCsrfToken(applicantClient);
        HttpResponse<String> v1Book = applicantClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/appointments")))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", staleCsrf)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of(
                        "patientId", applicantPatient.getId(),
                        "doctorId", activeDoc.getId(),
                        "slotId", openSlot.getId(),
                        "appointmentDate", openSlot.getDate().toString(),
                        "reason", "Stale patient V1 bypass test"))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(v1Book.statusCode()).isEqualTo(403);

        HttpResponse<String> v2Book = applicantClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/v2/appointments")))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", staleCsrf)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of(
                        "slotId", openSlot.getId(),
                        "expectedDate", openSlot.getDate().toString(),
                        "offerVersion", openSlot.getOfferVersion().toString(),
                        "reason", "Stale patient V2 bypass test"))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(v2Book.statusCode()).isEqualTo(403);

        HttpResponse<String> patientBills = applicantClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/patient/bills")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(patientBills.statusCode()).isEqualTo(403);
    }

    @Test
    @DisplayName("Stale ROLE_ADMIN session is revoked immediately upon demotion while valid admin sessions keep working")
    void staleAdminSessionRevokedWhenDemotedAndDeletedUserSessionInvalidated() throws Exception {
        String demotedEmail = "demote.target.admin@hms-test.org";
        String demotedPass = "DemoteAdmin123!";
        User demotedAdmin = ensureUser(demotedEmail, demotedPass, Role.ADMIN);

        String activeAdminEmail = "still.active.admin@hms-test.org";
        String activeAdminPass = "StillActiveAdmin123!";
        ensureUser(activeAdminEmail, activeAdminPass, Role.ADMIN);

        HttpClient staleAdminClient = loginClient(demotedEmail, demotedPass);
        HttpClient activeAdminClient = loginClient(activeAdminEmail, activeAdminPass);

        Specialization spec = specializationRepository.findById(specializationId).orElseThrow();
        User targetPatUser = ensureUser("admin.demote.pat@hms-test.org", "PatPass123!", Role.PATIENT);
        Patient targetPatient = createPatientRecord(targetPatUser, "Nina", "Roy");

        User targetDocUser = ensureUser("admin.demote.doc@hms-test.org", "DocPass123!", Role.DOCTOR);
        Doctor targetDoc = new Doctor();
        targetDoc.setUser(targetDocUser);
        targetDoc.setSpecialization(spec);
        targetDoc.setFirstName("Kiran");
        targetDoc.setLastName("Sen");
        targetDoc.setVerificationStatus(VerificationStatus.VERIFIED);
        targetDoc.setVideoConsultationFee(new BigDecimal("450.00"));
        targetDoc = doctorRepository.save(targetDoc);

        DoctorAvailability avail = saveAvailability(targetDoc, LocalDate.now().plusDays(16),
                LocalTime.of(11, 0), LocalTime.of(12, 0), ConsultationMode.VIDEO);
        AppointmentSlot blockedSlot = saveSlot(targetDoc, avail, avail.getDate(),
                LocalTime.of(11, 0), LocalTime.of(11, 30), SlotStatus.BLOCKED);
        AppointmentSlot bookedSlot = saveSlot(targetDoc, avail, avail.getDate(),
                LocalTime.of(11, 30), LocalTime.of(12, 0), SlotStatus.BOOKED);
        Appointment targetAppt = saveConfirmedAppointment(targetDoc, targetPatient, bookedSlot, "Admin demotion check");

        User applicantUser = ensureUser("admin.demote.app@hms-test.org", "AppPass123!", Role.PATIENT);
        DoctorApplication pendingApp = new DoctorApplication();
        pendingApp.setUser(applicantUser);
        pendingApp.setSpecialization(spec);
        pendingApp.setFirstName("Asha");
        pendingApp.setLastName("Kapoor");
        pendingApp.setQualification("MBBS");
        pendingApp.setExperience(3);
        pendingApp.setStatus(ApplicationStatus.PENDING);
        pendingApp.setCreatedAt(LocalDateTime.now());
        pendingApp = doctorApplications.save(pendingApp);

        demotedAdmin.setRole(Role.PATIENT);
        userRepository.save(demotedAdmin);

        HttpResponse<String> meResp = staleAdminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/me")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(meResp.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(meResp.body()).get("role").asString()).isEqualTo("ROLE_PATIENT");

        String staleCsrf = getCsrfToken(staleAdminClient);
        assertThat(staleAdminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/admin/bills")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(staleAdminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/admin/bills/generate")))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", staleCsrf)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of("appointmentId", targetAppt.getId()))))
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(staleAdminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/doctor-applications/" + pendingApp.getId() + "/approve")))
                .header("X-CSRF-TOKEN", staleCsrf)
                .method("PATCH", HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(staleAdminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/appointment-slots/" + blockedSlot.getId() + "/unblock")))
                .header("X-CSRF-TOKEN", staleCsrf)
                .method("PATCH", HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(staleAdminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/patients/" + targetPatient.getId())))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(staleAdminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/appointments/" + targetAppt.getId() + "/cancel")))
                .header("X-CSRF-TOKEN", staleCsrf)
                .method("PATCH", HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(staleAdminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/appointments/" + targetAppt.getId() + "/complete")))
                .header("X-CSRF-TOKEN", staleCsrf)
                .method("PATCH", HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        HttpResponse<String> validAdminMe = activeAdminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/me")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(validAdminMe.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(validAdminMe.body()).get("role").asString()).isEqualTo("ROLE_ADMIN");
        assertThat(activeAdminClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/admin/bills")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);

        User ephemeralUser = ensureUser("ephemeral.deleted@hms-test.org", "Ephemeral123!", Role.PATIENT);
        HttpClient ephemeralClient = loginClient("ephemeral.deleted@hms-test.org", "Ephemeral123!");
        userRepository.deleteById(ephemeralUser.getId());
        assertThat(ephemeralClient.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/me")))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private String getCsrfToken(HttpClient client) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/csrf")))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        JsonNode json = mapper.readTree(response.body());
        return json.get("token").asString();
    }

    private User ensureUser(String email, String password, Role role) {
        return userRepository.findByEmailIgnoreCase(email).orElseGet(() -> {
            User u = new User();
            u.setEmail(email);
            u.setPassword(passwordEncoder.encode(password));
            u.setRole(role);
            return userRepository.save(u);
        });
    }

    private HttpClient loginClient(String email, String password) throws Exception {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        String csrf = getCsrfToken(client);
        HttpResponse<String> login = client.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/login")))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of(
                        "email", email,
                        "password", password))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(login.statusCode()).isEqualTo(200);
        return client;
    }

    private HttpClient registerDoctorAndLogin(String email, String password) throws Exception {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        String regCsrf = getCsrfToken(client);
        DoctorRegisterRequest docReq = new DoctorRegisterRequest();
        docReq.setEmail(email);
        docReq.setPassword(password);
        docReq.setFirstName("DrTest");
        docReq.setLastName("User");
        docReq.setSpecializationId(specializationId);
        docReq.setQualification("MBBS");
        docReq.setExperience(5);
        docReq.setPracticeStateCode(9);
        docReq.setPracticeDistrictCode(157);
        HttpResponse<String> regResp = client.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/register/doctor")))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", regCsrf)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(docReq)))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(regResp.statusCode()).isEqualTo(201);

        String loginCsrf = getCsrfToken(client);
        HttpResponse<String> loginResp = client.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/login")))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", loginCsrf)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of(
                        "email", email,
                        "password", password))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(loginResp.statusCode()).isEqualTo(200);
        return client;
    }

    private HttpClient registerPatientAndLogin(String email, String password) throws Exception {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        String regCsrf = getCsrfToken(client);
        PatientRegisterRequest patReq = new PatientRegisterRequest();
        patReq.setEmail(email);
        patReq.setPassword(password);
        patReq.setFirstName("PatTest");
        patReq.setLastName("User");
        patReq.setDateOfBirth(LocalDate.of(1992, 3, 12));
        patReq.setGender("Male");
        patReq.setPhone("+91-9988776655");
        HttpResponse<String> regResp = client.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/register/patient")))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", regCsrf)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(patReq)))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(regResp.statusCode()).isEqualTo(201);

        String loginCsrf = getCsrfToken(client);
        HttpResponse<String> loginResp = client.send(HttpRequest.newBuilder()
                .uri(URI.create(url("/api/auth/login")))
                .header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", loginCsrf)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of(
                        "email", email,
                        "password", password))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(loginResp.statusCode()).isEqualTo(200);
        return client;
    }

    private Patient createPatientRecord(User user, String firstName, String lastName) {
        Patient patient = new Patient();
        patient.setUser(user);
        patient.setFirstName(firstName);
        patient.setLastName(lastName);
        patient.setDateOfBirth(LocalDate.of(1990, 1, 1));
        patient.setGender("Female");
        patient.setPhone("+91-9000000000");
        return patientRepository.save(patient);
    }

    private DoctorAvailability saveAvailability(
            Doctor doctor,
            LocalDate date,
            LocalTime startTime,
            LocalTime endTime,
            ConsultationMode mode) {
        DoctorAvailability availability = new DoctorAvailability();
        availability.setDoctor(doctor);
        availability.setDate(date);
        availability.setStartTime(startTime);
        availability.setEndTime(endTime);
        availability.setRevision(1L);
        availability.setConsultationMode(mode);
        return doctorAvailabilityRepository.save(availability);
    }

    private AppointmentSlot saveSlot(
            Doctor doctor,
            DoctorAvailability availability,
            LocalDate date,
            LocalTime startTime,
            LocalTime endTime,
            SlotStatus status) {
        AppointmentSlot slot = new AppointmentSlot();
        slot.setDoctor(doctor);
        slot.setAvailability(availability);
        slot.setAvailabilityRevision(availability.getRevision());
        slot.setDate(date);
        slot.setStartTime(startTime);
        slot.setEndTime(endTime);
        slot.setStatus(status);
        slot.setRetired(false);
        slot.setConsultationMode(availability.getConsultationMode());
        slot.setFee(doctor.getVideoConsultationFee());
        slot.setOfferVersion(UUID.randomUUID());
        return appointmentSlotRepository.save(slot);
    }

    private Appointment saveConfirmedAppointment(
            Doctor doctor,
            Patient patient,
            AppointmentSlot slot,
            String reason) {
        Appointment appointment = new Appointment();
        appointment.setDoctor(doctor);
        appointment.setPatient(patient);
        appointment.setSlot(slot);
        appointment.setReason(reason);
        appointment.setStatus(AppointmentStatus.CONFIRMED);
        appointment.setCreatedAt(LocalDateTime.now());
        return appointmentRepository.save(appointment);
    }
}
