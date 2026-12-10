package com.harsh.hospitalmanagement.security;

import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.repository.SpecializationRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.service.SpecializationCatalogService;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.datasource.url=jdbc:h2:mem:prov_security_reg;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=PostgreSQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never",
        "hms.provisioning.task=none",
        "hms.startup.specializations-check=validate",
        "hms.dev.auto-seed-specializations=true",
        "hms.document-storage.enabled=false",
        "hms.document-storage.multipart-staging-dir=",
        "app.frontend.url=http://localhost:5173/"
})
@Import(ProvisioningSecurityRegressionTest.SqlRecordingConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ProvisioningSecurityRegressionTest {

    private static final String PASSWORD = "SecurityRegressionPass123!";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @LocalServerPort
    private int port;

    @Autowired
    private UserRepository users;

    @Autowired
    private SpecializationRepository specializations;

    @Autowired
    private SpecializationCatalogService catalogService;

    @Autowired
    private PasswordEncoder passwords;

    @Autowired
    private SqlRecorder sqlRecorder;

    private final List<HttpClient> clients = new ArrayList<>();

    @BeforeEach
    void clearSqlLog() {
        sqlRecorder.statements.clear();
    }

    @AfterEach
    void closeClients() {
        clients.forEach(HttpClient::close);
        clients.clear();
    }

    @Test
    void healthEndpointRemainsAnonymousWithZeroDatabaseQueries() throws Exception {
        sqlRecorder.statements.clear();
        HttpClient client = newClient();

        HttpResponse<String> getResp = send(client, "GET", "/api/health", null, null);
        assertThat(getResp.statusCode()).isEqualTo(200);
        JsonNode json = JSON.readTree(getResp.body());
        assertThat(json.path("status").asString()).isEqualTo("UP");

        HttpResponse<String> headResp = send(client, "HEAD", "/api/health", null, null);
        assertThat(headResp.statusCode()).isEqualTo(200);

        assertThat(sqlRecorder.statements)
                .as("/api/health must execute zero SQL queries")
                .isEmpty();

        HttpResponse<String> postResp = send(client, "POST", "/api/health", "{}", null);
        assertThat(postResp.statusCode()).isBetween(400, 499);
    }

    @Test
    void noPublicHttpProvisioningEndpointsExistAndMutationsEnforceAdminAndCsrf() throws Exception {
        HttpClient anon = newClient();
        for (String route : List.of(
                "/api/admin/doctor-verifications",
                "/api/admin/bills",
                "/api/admin/provision",
                "/api/provisioning/specializations",
                "/api/provisioning/admin",
                "/api/bootstrap/admin"
        )) {
            assertThat(send(anon, "GET", route, null, null).statusCode()).isEqualTo(401);
            String anonCsrf = fetchCsrf(anon);
            assertThat(send(anon, "POST", route, "{}", anonCsrf).statusCode()).isEqualTo(401);
            assertThat(send(anon, "POST", route, "{}", null).statusCode()).isEqualTo(403);
        }

        HttpResponse<String> getSpecs = send(anon, "GET", "/api/specializations", null, null);
        assertThat(getSpecs.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(getSpecs.body())).hasSize(16);

        assertThat(send(anon, "POST", "/api/specializations",
                "{\"name\":\"UnauthSpec\",\"description\":\"desc\"}", null).statusCode()).isEqualTo(403);
        assertThat(send(anon, "POST", "/api/specializations",
                "{\"name\":\"UnauthSpec\",\"description\":\"desc\"}", fetchCsrf(anon)).statusCode()).isEqualTo(401);

        for (Role nonAdmin : List.of(Role.PATIENT, Role.DOCTOR)) {
            HttpClient actor = signedIn(nonAdmin);
            String csrf = fetchCsrf(actor);
            assertThat(send(actor, "POST", "/api/specializations",
                    "{\"name\":\"ForbiddenSpec\",\"description\":\"desc\"}", csrf).statusCode()).isEqualTo(403);
            assertThat(send(actor, "GET", "/api/admin/doctor-verifications", null, null).statusCode())
                    .isEqualTo(403);
        }
        assertThat(specializations.findByNameIgnoreCase("UnauthSpec")).isEmpty();
        assertThat(specializations.findByNameIgnoreCase("ForbiddenSpec")).isEmpty();

        HttpClient admin = signedIn(Role.ADMIN);
        String adminCsrf = fetchCsrf(admin);
        String createdName = "AdminCreatedSpec-" + UUID.randomUUID();
        HttpResponse<String> adminPost = send(admin, "POST", "/api/specializations",
                "{\"name\":\"" + createdName + "\",\"description\":\"Authorized admin addition\"}", adminCsrf);
        assertThat(adminPost.statusCode()).isEqualTo(200);
        assertThat(specializations.findByNameIgnoreCase(createdName)).isPresent();
        catalogService.verifyCanonicalSpecialtiesPresent();
    }

    private HttpClient newClient() {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(cookies)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        clients.add(client);
        return client;
    }

    private HttpClient signedIn(Role role) throws Exception {
        User user = new User();
        user.setEmail(UUID.randomUUID() + "@clinicgrid.test");
        user.setRole(role);
        user.setPassword(passwords.encode(PASSWORD));
        users.saveAndFlush(user);

        HttpClient client = newClient();
        String csrf = fetchCsrf(client);
        HttpResponse<String> loginResp = send(client, "POST", "/api/auth/login",
                "{\"email\":\"" + user.getEmail() + "\",\"password\":\"" + PASSWORD + "\"}", csrf);
        assertThat(loginResp.statusCode()).isEqualTo(200);
        return client;
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> resp = send(client, "GET", "/api/auth/csrf", null, null);
        assertThat(resp.statusCode()).isEqualTo(200);
        return JSON.readTree(resp.body()).path("token").asString();
    }

    private HttpResponse<String> send(
            HttpClient client,
            String method,
            String path,
            String body,
            String csrfToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (csrfToken != null) {
            builder.header("X-CSRF-TOKEN", csrfToken);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    static final class SqlRecorder {
        final List<String> statements = new CopyOnWriteArrayList<>();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SqlRecordingConfig {
        @Bean
        SqlRecorder sqlRecorder() {
            return new SqlRecorder();
        }

        @Bean
        HibernatePropertiesCustomizer sqlRecorderCustomizer(SqlRecorder recorder) {
            return properties -> properties.put("hibernate.session_factory.statement_inspector",
                    (StatementInspector) sql -> {
                        if (sql != null) {
                            recorder.statements.add(sql);
                        }
                        return sql;
                    });
        }
    }
}
