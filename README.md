# ClinicGrid — Clinic Management and Consultation Platform

[ClinicGrid](https://clinicgrid.tech) helps patients find verified doctors, book appointments, and join two-way WebRTC video consultations. A Groq-powered AI assistant helps patients search for doctors and navigate the portal. Doctors manage their schedules and submit credentials for administrators to review.

The backend uses Java and Spring Boot, with PostgreSQL for storage and React for the patient, doctor, and admin portals.

The setup instructions describe `main`. The live features below link to the branches running in production.

## Contents

- [Key features](#key-features)
- [Technology stack](#technology-stack)
- [Architecture](#architecture)
- [Project structure](#project-structure)
- [Database design](#database-design)
- [Authentication and security](#authentication-and-security)
- [Appointment booking workflow](#appointment-booking-workflow)
- [Real-time video consultation](#real-time-video-consultation)
- [Patient AI assistant](#patient-ai-assistant)
- [Verification documents](#verification-documents)
- [API reference](#api-reference)
- [Local setup](#local-setup)
- [Environment variables](#environment-variables)
- [Database migrations](#database-migrations)
- [Testing](#testing)
- [Current limitations and future enhancements](#current-limitations-and-future-enhancements)

## Key features

**Live on [clinicgrid.tech](https://clinicgrid.tech)**

- **Video consultations** let patients and doctors talk face to face from a confirmed video appointment.
- **Patient AI assistant** supports doctor search and portal guidance in English, Hindi, and Hinglish.

**Features on `main`**

| Workflow | Source-supported capabilities |
| --- | --- |
| Patient | Complete a patient profile, search for verified doctors, select an available slot, book an appointment, and cancel an eligible booking. The patient portal also includes a local FAQ assistant with saved conversations. |
| Doctor | Manage dated availability and generate slots, view and update assigned appointments, and submit credentials for review. The API supports managing clinic locations and a video consultation fee. |
| Administrator | Review doctor applications, process verification submissions, manage accounts and specializations through role-restricted APIs, oversee appointments, and read audit logs. |
| Discovery | Find verified doctors by specialization, consultation mode, and location. The bundled Government of India Local Government Directory (LGD) supplies district suggestions. Optional Google Places and Geocoding integration supports additional suggestions and nearby-city lookup. |

Doctor application approval grants the doctor role. Credential verification is a separate review process and public discovery checks the doctor's verification status.

## Technology stack

| Layer | Technologies |
| --- | --- |
| Backend | Java 21, Spring Boot 4.1.1, Spring MVC, Bean Validation, and Lombok |
| Security | Spring Security, BCrypt, HTTP sessions, CSRF protection, and Google OAuth 2.0 / OpenID Connect |
| Persistence | PostgreSQL, Spring Data JPA, and Hibernate |
| Frontend | React 19, React Router 7, Vite 8, Axios, JavaScript, and CSS |
| Build and testing | Maven Wrapper with Maven 3.9.16, npm with a lockfile, ESLint, JUnit Jupiter, Spring Boot Test, Mockito, H2, and Node's test runner |

The backend versions and dependencies are declared in [pom.xml](pom.xml). The frontend scripts and dependencies are declared in [package.json](frontend/package.json).

## Architecture

```mermaid
flowchart LR
    Browser["React browser client"] -->|"HTTP requests through the Vite proxy in development"| Security["Spring Security"]
    Security <-->|"OAuth 2.0 / OpenID Connect"| Google["Google identity"]
    Security --> Controllers["Spring MVC controllers and DTOs"]
    Controllers --> Services["Domain services and transaction boundaries"]
    Services --> Repositories["Spring Data JPA repositories"]
    Repositories --> Postgres[("PostgreSQL")]
    Services -->|"Optional location lookups"| Places["Google Places and Geocoding"]
    Services -->|"Optional document storage"| Storage["Encrypted Windows filesystem"]
```

The frontend owns navigation, forms, and presentation. Its Axios client sends relative `/api` requests and bootstraps CSRF tokens. The backend verifies the session and permissions, validates inputs, enforces workflow rules in services, and persists state through repositories. Document storage keeps encrypted file contents outside PostgreSQL and uses a database catalog for ownership, integrity metadata, and history.

## Project structure

```text
clinicgrid/
├── .env.example
├── .mvn/wrapper/
├── database/                         Manual schema, upgrades, and verification SQL
├── docs/                             Location, document storage, and FAQ notes
├── frontend/
│   ├── public/
│   ├── src/
│   │   ├── api/                      Axios client and response validation
│   │   ├── components/               Shared forms and workflow components
│   │   ├── context/                  Session state and form drafts
│   │   ├── hooks/
│   │   └── pages/                    Discovery, sign-in, and role dashboards
│   └── tests/                        Node.js tests
├── scripts/                          LGD directory import tooling
├── src/
│   ├── main/
│   │   ├── java/com/harsh/hospitalmanagement/
│   │   │   ├── ai/                   Local FAQ and conversation persistence
│   │   │   ├── config/               Security and upload configuration
│   │   │   ├── controller/
│   │   │   ├── dto/
│   │   │   ├── entity/
│   │   │   ├── repository/
│   │   │   ├── security/             Local principals, sign-in audit, rate limits
│   │   │   ├── service/
│   │   │   └── storage/              Private document storage and validation
│   │   └── resources/                Application properties and LGD data
│   └── test/                         Backend tests and test properties
├── mvnw
├── mvnw.cmd
└── pom.xml
```

## Database design

| Tables | Relationships and safeguards |
| --- | --- |
| `users`, `patients`, `doctors` | A patient or doctor profile references a unique user account. User email and Google subject identifiers have unique constraints. User roles are `PATIENT`, `DOCTOR`, or `ADMIN`. |
| `doctor_applications`, `specializations` | Each applicant has at most one application per account. The application and doctor profile reference a specialization. An application may reference its reviewing user. |
| `doctor_locations`, `doctor_availability` | A doctor can have multiple clinic locations and dated availability windows. A clinic can carry an optional LGD district code. DISCO-01 adds same-doctor location references and consultation-mode checks to the schedule. |
| `appointment_slots`, `appointments` | Slots reference doctors and can reference a source availability revision. The schema enforces uniqueness for an exact doctor/time interval. Appointments reference the patient, doctor, and slot. APPT-CANCEL-01 adds a partial unique index on `slot_id` for `CONFIRMED` appointments. |
| `doctor_verification_documents`, `doctor_verification_document_events`, `doctor_verification_history` | The catalog tracks verification evidence by doctor and document kind. It permits one active entry per kind and records evidence changes and review events. |
| `audit_logs`, `ai_chat_sessions`, `ai_chat_messages` | Audit records capture workflow events. A chat belongs to a patient, messages belong to a chat, and the request ID and message role provide a uniqueness key for message retries. |

The appointment model preserves the published mode, fee, and clinic details on versioned bookings. Cancellation records the actor, time, reason, and resulting slot disposition.

## Authentication and security

The API uses server-side Spring Security sessions. The browser carries the `JSESSIONID` cookie and restores its local account view through `GET /api/auth/me`. Password sign-in uses BCrypt, applies a per-process rate limit, changes the session ID, and resets the CSRF token. Logout invalidates the session and clears the session cookie. Application API calls use this cookie-based flow with a session CSRF token.

Google sign-in starts at `/oauth2/authorization/google`. Spring Security handles the authorization-code flow and the callback at `/login/oauth2/code/google`. ClinicGrid checks that Google reports a verified email and looks up the account by the Google subject. An unfamiliar subject can create a new patient account if the email is unused. An email collision with an existing account is rejected. After authentication the backend establishes the same local-account session and redirects to the configured frontend URL. [Spring Security OAuth 2.0 login configuration](https://docs.spring.io/spring-security/reference/servlet/oauth2/login/core.html)

React guards the role dashboards. Spring Security and the services enforce permissions and record ownership on the server. POST, PUT, PATCH, and DELETE requests use the `X-CSRF-TOKEN` header obtained through `GET /api/auth/csrf`. This also applies to public POST endpoints and multipart uploads.

## Appointment booking workflow

1. A doctor managing their schedule, or an administrator, creates a dated availability window with `POST /api/doctor-availability` and requests slots with `POST /api/appointment-slots/{availabilityId}/generate`. Slots are tied to the current revision. Editing a window retires offers from the previous revision.
2. A client can read public offers for a doctor and date through `GET /api/v2/discovery/doctors/{doctorId}/slots`. Offers include the slot ID, date, consultation mode, fee, and offer version. Results require an eligible, future slot.
3. To book a versioned offer, a signed-in patient with a profile submits `slotId`, `expectedDate`, `offerVersion`, and `reason` to `POST /api/v2/appointments`. A stale or unavailable offer returns `409` with an instruction to refresh. The patient dashboard on `main` uses the legacy slot lookup and `POST /api/appointments` for slots without an offer version.
4. The booking transaction acquires a pessimistic write lock on the doctor and then the slot. It rechecks the slot under lock and rejects overlapping confirmed appointments for the same doctor. The slot update and confirmed appointment are committed together. The PostgreSQL partial unique index provides a final safeguard against two confirmed bookings for one slot.
5. The patient, assigned doctor, or an administrator can cancel an eligible confirmed appointment before it starts. Cancellation preserves the booking record and reopens the slot only when the current schedule still permits it. An overlap can block the slot. The assigned doctor or an administrator can complete an eligible appointment.

The scheduling zone determines how local appointment times are compared with timestamps. The checked-in zone is `Asia/Kolkata`.

## Real-time video consultation

Patients and doctors can join a confirmed video appointment from their dashboards when the room opens. WebRTC carries two-way audio and video, while WebSocket signaling coordinates the connection. Participants can mute their microphones, switch off their cameras, and leave the call.

The live implementation includes the [video room API](https://github.com/harsh-code-05/clinicgrid/blob/release/phase-2c-deployment/src/main/java/com/harsh/hospitalmanagement/service/VideoConsultationService.java) and [React WebRTC hook](https://github.com/harsh-code-05/clinicgrid/blob/codex/groq-portal-ui/frontend/src/hooks/useWebRTC.js). On `main`, video support covers scheduling and fees.

## Patient AI assistant

In the [patient portal](https://clinicgrid.tech/patient), patients can ask “Find a cardiologist in Kanpur” and follow up with “And video?” ClinicGrid searches its own doctor directory and can reuse the specialty and city for supported follow-ups in the same conversation.

For portal guidance, the [Spring Boot assistant](https://github.com/harsh-code-05/clinicgrid/tree/release/phase-2c-deployment/src/main/java/com/harsh/hospitalmanagement/ai) sends Groq a selected task, language, and predefined instructions. Raw patient messages and chat history stay out of Groq requests. Local guides provide fallback answers. Patients confirm bookings themselves. The assistant does not diagnose or prescribe.

The [live chat interface](https://github.com/harsh-code-05/clinicgrid/blob/codex/groq-portal-ui/frontend/src/components/PatientAIAssistant.jsx) uses the deployed backend. The version on `main` provides local FAQ responses and saved conversations.

## Verification documents

The doctor verification APIs support JPEG and PNG evidence uploads, administrator review downloads, and catalog history. The upload path checks role and ownership, requires a CSRF header, bounds multipart intake, and validates and re-encodes image content. Files use AES-GCM authenticated encryption with per-document data keys and Windows DPAPI-backed master-key handling. Documents are provisioned on protected NTFS directories with the key directory on a separate volume.

Storage and scheduled purge are disabled by default. Enabled storage requires the Windows adapter and valid key provisioning. The repository's [private storage notes](docs/private-document-storage.md) describe directory permissions and key setup.

## API reference

| Method | Path | Access and purpose |
| --- | --- | --- |
| POST | `/api/auth/login` | Public with CSRF. Authenticate with email and password. |
| GET | `/api/auth/me` | Read the authenticated local account. An anonymous request returns `401`. |
| GET | `/api/auth/csrf` | Obtain the CSRF header name and token. Available before sign-in. |
| POST | `/api/auth/logout` | CSRF-protected session logout, returning `204`. |
| GET | `/oauth2/authorization/google`, `/login/oauth2/code/google` | Google sign-in entry and Spring Security callback. |
| POST | `/api/users` | Public patient account creation with CSRF. |
| GET | `/api/specializations` | Public specialization list. |
| GET | `/api/specializations/{id}` | Authenticated specialization lookup. |
| POST | `/api/specializations` | Administrator creates a specialization. |
| GET | `/api/v2/discovery/doctors`, `/api/v2/discovery/cities` | Public doctor results and location suggestions. |
| POST | `/api/v2/discovery/locations/resolve`, `/api/v2/discovery/locations/nearby` | Public with CSRF. Confirm a provider suggestion or resolve coordinates when configured. |
| GET | `/api/v2/discovery/doctors/{doctorId}/slots` | Public versioned offers. Requires `date=YYYY-MM-DD`. |
| POST | `/api/doctor-applications/register`, `/api/doctor-applications/apply` | Public applicant registration or authenticated application submission, respectively. |
| GET | `/api/doctor-applications/me`, `/api/doctor-applications/pending`, `/api/doctor-applications/{id}` | The applicant can read their own application. The queue and individual review route require an administrator. |
| PATCH | `/api/doctor-applications/{id}/approve`, `/api/doctor-applications/{id}/reject` | Administrator application decisions. |
| GET, POST | `/api/patients/me` | Read the signed-in user's patient profile or create it as a patient. |
| GET | `/api/patients/{id}` | Patient profile lookup for the owning account or an administrator. |
| POST | `/api/patients` | Administrator creates a patient profile. |
| GET | `/api/doctors`, `/api/doctors/{id}` | Authenticated doctor and profile reads. |
| POST | `/api/doctors` | Administrator creates a doctor profile. |
| PUT | `/api/doctors/{id}` | Administrator updates a doctor profile. |
| GET, POST | `/api/doctors/{doctorId}/locations` | The owning doctor or an administrator lists or creates clinics. |
| PUT, DELETE | `/api/doctors/{doctorId}/locations/{locationId}` | The owning doctor or an administrator updates or archives the clinic. |
| PUT | `/api/doctors/{doctorId}/video-fee` | The owning doctor or an administrator updates the recorded video fee. |
| POST | `/api/doctor-availability` | The owning doctor or an administrator creates an availability window. |
| GET | `/api/doctor-availability/{id}` | Authenticated lookup of an availability record. |
| PUT | `/api/doctor-availability/{id}` | The owning doctor or an administrator updates availability. |
| POST | `/api/appointment-slots/{availabilityId}/generate` | The owning doctor or an administrator generates slots. |
| GET | `/api/appointment-slots/available`, `/api/appointment-slots/{id}` | Authenticated lookup for legacy availability or a specific slot. |
| PATCH | `/api/appointment-slots/{id}/unblock` | Administrator unblocks an eligible slot. |
| POST | `/api/v2/appointments`, `/api/appointments` | Patient booking for versioned or legacy offers, respectively. |
| GET | `/api/appointments`, `/api/appointments/{id}` | Read appointments within the caller's role and ownership scope. |
| PATCH | `/api/appointments/{id}/cancel`, `/api/appointments/{id}/complete` | Cancel as an authorized participant or admin. Completion requires the assigned doctor or admin. |
| GET | `/api/doctors/{doctorId}/verification` | Verification state for the owning doctor or an administrator. |
| POST | `/api/doctors/{doctorId}/verification/credentials`, `/api/doctors/{doctorId}/verification/submit` | The owning doctor saves credentials or submits them for review. |
| POST | `/api/doctors/{doctorId}/verification/review`, `/api/doctors/{doctorId}/verification/approve`, `/api/doctors/{doctorId}/verification/reject` | Administrator actions on a verification submission. |
| GET | `/api/admin/doctor-verifications`, `/api/admin/audit-logs`, `/api/admin/audit-logs/{id}` | Administrator review queue and audit records. |
| POST | `/api/admin/users` | Administrator creates a user account. |

Document evidence has its own routes under `/api/doctors/{doctorId}/verification/documents`.

| Method | Path | Access and purpose |
| --- | --- | --- |
| GET | `/api/doctors/{doctorId}/verification/documents`, `/api/doctors/{doctorId}/verification/documents/{kind}/history` | The owning doctor or an administrator reads active metadata or kind history. |
| POST, DELETE | `/api/doctors/{doctorId}/verification/documents/{kind}` | The owning doctor uploads multipart evidence or detaches it. |
| GET | `/api/doctors/{doctorId}/verification/documents/{kind}` | Administrator reads the evidence. The service checks the review version and file integrity. |

The patient FAQ routes require a patient session and scope each conversation to its owner. See the [FAQ API contract](docs/patient-ai-assistant.md#api-contract).

| Method | Path | Purpose |
| --- | --- | --- |
| GET, POST | `/api/patient/assistant/sessions` | List owned conversations or create a conversation. |
| GET, POST | `/api/patient/assistant/sessions/{sessionId}/messages` | Read message history or submit a question. |
| DELETE | `/api/patient/assistant/sessions/{sessionId}` | Delete an owned conversation. |

With Vite and the backend running locally, these read-only requests use the frontend proxy.

```bash
curl 'http://localhost:5173/api/v2/discovery/doctors?mode=IN_CLINIC'
curl 'http://localhost:5173/api/v2/discovery/cities?q=del'
```

## Local setup

### Prerequisites and PostgreSQL

- Java 21 JDK and Git. The Maven Wrapper provides the pinned Maven version.
- Node.js 24 and npm for the frontend.
- PostgreSQL 18.1 or newer and `psql` for the full schema, including APPT-CANCEL-01. The examples use loopback port `5433`, matching the checked-in datasource port.

Clone the repository and run the backend commands from its root.

```bash
git clone https://github.com/harsh-code-05/clinicgrid.git
cd clinicgrid
```

Provision a dedicated empty local database and a local role that owns it. Apply the SQL in the [migration order](#database-migrations) before starting the backend. An existing database requires comparison with its applied schema and selection of only the missing reviewed steps.

### Configure and start the backend

Provide `DB_PASSWORD`, `GOOGLE_CLIENT_ID`, and `GOOGLE_CLIENT_SECRET` in the backend process environment. The checked-in configuration resolves both Google credentials on startup. Supply your local OAuth client's authorized callback, typically `http://localhost:8080/login/oauth2/code/google` with the standard backend port. Use the same hostname throughout the local browser flow.

The following PowerShell example explicitly selects the migrated development database. Replace the sample database and role, then run with the credentials already supplied through your launch environment.

```powershell
$env:SPRING_DATASOURCE_URL = 'jdbc:postgresql://localhost:5433/hms_dev_example'
$env:SPRING_DATASOURCE_USERNAME = '<local-database-role>'
$env:SPRING_JPA_HIBERNATE_DDL_AUTO = 'validate'
.\mvnw.cmd spring-boot:run
```

In a POSIX shell, export the same variables and use `sh ./mvnw spring-boot:run`. Use `.\mvnw.cmd clean verify` or `sh ./mvnw clean verify` for a build that runs the Maven verification lifecycle. To start the packaged backend after the build, run `java -jar target/hospital-management-system-0.0.1-SNAPSHOT.jar` from the root with the same environment.

### Start the frontend

Start the frontend from the repository root in a second terminal.

```bash
cd frontend
npm ci
npm run dev
```

Open `http://localhost:5173`. The Vite development server proxies `/api`, `/oauth2`, and `/login/oauth2` to `http://localhost:8080`. For a frontend bundle, run `npm run build` from `frontend/`.

## Environment variables

Set these values in the backend's launch environment or inject them through your secret manager. The root [.env.example](.env.example) is a reference for the optional Maps key. Supply the runtime environment explicitly.

| Variable | Purpose |
| --- | --- |
| `SPRING_DATASOURCE_URL` | JDBC URL for the intended PostgreSQL database. |
| `SPRING_DATASOURCE_USERNAME` | PostgreSQL application role. |
| `DB_PASSWORD` | Datasource password referenced by the checked-in properties. Spring's `SPRING_DATASOURCE_PASSWORD` can directly override that property. |
| `SPRING_JPA_HIBERNATE_DDL_AUTO` | Set to `validate` for the manually migrated schema. The checked-in defaults use Hibernate `update`. |
| `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET` | Google OAuth web-client credentials for the Spring backend. |
| `GOOGLE_MAPS_API_KEY` | Optional backend key for Places and Geocoding. With an empty key the bundled LGD directory supplies district suggestions. |
| `ADMIN_EMAIL`, `ADMIN_PASSWORD` | Optional bootstrap inputs. When both are supplied, startup creates an administrator only if that email does not already exist. |

The application properties `app.frontend.url` and `hms.scheduling.zone-id` control the frontend redirect base and scheduling time zone. Optional Windows document storage uses `hms.document-storage.enabled`, `hms.document-storage.root`, `hms.document-storage.key-directory`, and `hms.document-storage.master-key-version`. Keep provider credentials in the backend environment.

## Database migrations

This branch uses manual PostgreSQL SQL files. The filenames identify the schema changes, and the [database notes](database/README.md) describe rehearsal and upgrade checks. On `main`, maintainers track applied scripts and verify checksums manually. Hibernate schema validation checks the mappings at startup once the schema is installed. Apply the SQL-defined indexes and check constraints as part of schema preparation.

For an empty, dedicated development database, use this order.

| Step | File | Purpose |
| --- | --- | --- |
| 1 | [pre-sch-02-baseline.sql](database/pre-sch-02-baseline.sql) | Create the starting users, profiles, audit, and appointment tables. |
| 2 | [sch-02-availability-revisions.sql](database/sch-02-availability-revisions.sql) | Add availability revisions, slot provenance, and retirement. |
| 3 | [disco-01-doctor-discovery.sql](database/disco-01-doctor-discovery.sql) | Add clinics, verification, consultation modes, and offer terms. |
| 4 | [disco-02-clinic-lgd-district.sql](database/disco-02-clinic-lgd-district.sql) | Add optional LGD district codes to clinic locations. |
| 5 | [doc-01-verification-catalog.sql](database/doc-01-verification-catalog.sql) | Create the verification document catalog and document event tables. |
| 6 | [ai-01-patient-assistant.sql](database/ai-01-patient-assistant.sql) | Create the patient-owned chat tables. |
| 7 | [appt-cancel-01-workflow.sql](database/appt-cancel-01-workflow.sql) | Add cancellation metadata, checks, and the confirmed-slot unique index. |
| 8 | [appt-cancel-01-verify.sql](database/appt-cancel-01-verify.sql) | Check the cancellation migration with read-only SQL. |

For each step, substitute its path in this command and stop if `psql` reports an error.

```bash
psql -X -W -v ON_ERROR_STOP=1 -h localhost -p 5433 -U '<local-owner>' -d '<local-database>' -f database/pre-sch-02-baseline.sql
```

The reconciliation scripts target specific older schema shapes. Use their guards and the [maintenance checklist](database/reconciliation-deployment/maintenance-checklist.md) when reviewing an existing database.

## Testing

Run the backend suite from the root with `sh ./mvnw test` or `.\mvnw.cmd test`. The default test configuration uses embedded H2 with a fresh schema. JUnit and Spring tests cover service rules, HTTP security, session/CSRF behavior, Google identity handling, booking concurrency, and document handling. Use a test shell without runtime datasource overrides.

Opt-in PostgreSQL integration tests cover appointment offers and cancellation, doctor profile concurrency, and verification document catalog and storage behavior. They require a migrated disposable database on `localhost:5433` with a name matching the tests' `hms_reconcile_validation_<date>_<time>_<hexdigits>` guard. Enable the intended suite with its database and password settings.

| Test group | Opt-in settings |
| --- | --- |
| Appointment | `HMS_APPOINTMENT_TEST_DATABASE` and `HMS_APPOINTMENT_TEST_PASSWORD` |
| Doctor profile and audit | `HMS_DOCTOR_TEST_DATABASE` and `HMS_DOCTOR_TEST_PASSWORD` |
| Verification documents | `HMS_DOCUMENT_TEST_DATABASE` and `HMS_DOCUMENT_TEST_PASSWORD` |

From `frontend/`, run `npm test` for the Node.js tests, `npm run lint` for linting, and `npm run build` to validate the Vite build. Frontend tests cover discovery, slot selection, cancellation, CSRF, session expiry, verification UI behavior, and chat interactions.

## Current limitations and future enhancements

- Password-based patient registration and doctor applications are API workflows on `main`. Self-service registration and password recovery screens are future frontend work.
- On `main`, the patient assistant uses predefined FAQ matches and stored conversation history. Cloudflare Workers AI and location-based inference are outside this branch's implementation. See the [FAQ knowledge base notes](docs/patient-ai-assistant.md).
- Enabled document storage depends on Windows NTFS and DPAPI. A portable storage adapter and recovery strategy are future work for this branch.
- The LGD directory reflects the bundled snapshot. Refresh the source dataset with the checked-in importer as described in the [LGD directory notes](docs/lgd-district-directory.md). Nearby lookup requires browser location permission and a configured Google provider.
