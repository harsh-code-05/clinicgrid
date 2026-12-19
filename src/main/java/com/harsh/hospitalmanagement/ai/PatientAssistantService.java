package com.harsh.hospitalmanagement.ai;

import com.harsh.hospitalmanagement.entity.Appointment;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;
import com.harsh.hospitalmanagement.repository.AppointmentRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.service.PatientService;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

@Service
public class PatientAssistantService {

    private final AssistantReads reads;
    private final GroqPlanner groq;
    private final PatientService patients;
    private final AiChatSessionRepository sessions;
    private final AiChatMessageRepository messages;
    private final FaqChatbot chatbot;
    private final AssistantRequestLimiter limiter;
    private final PatientAiEngine aiEngine;
    private final AppointmentRepository appointmentRepository;
    private final TransactionTemplate transactionTemplate;

    public PatientAssistantService(PatientService patients, AssistantReads reads, GroqPlanner groq,
                                   AiChatSessionRepository sessions,
                                   AiChatMessageRepository messages,
                                   FaqChatbot chatbot,
                                   AssistantRequestLimiter limiter,
                                   PatientAiEngine aiEngine,
                                   AppointmentRepository appointmentRepository,
                                   PlatformTransactionManager transactionManager) {
        this.patients = patients;
        this.reads = reads;
        this.groq = groq;
        this.sessions = sessions;
        this.messages = messages;
        this.chatbot = chatbot;
        this.limiter = limiter;
        this.aiEngine = aiEngine;
        this.appointmentRepository = appointmentRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AssistantDtos.Session create(LocalAccount actor, AssistantDtos.CreateSession request) {
        Patient patient = patient(actor);
        String title = request.title() == null || request.title().isBlank() ? "New conversation" : request.title().strip();
        if (title.length() > 80) {
            throw new BadRequestException("Conversation titles must not exceed 80 characters");
        }
        return AssistantDtos.Session.of(sessions.save(new AiChatSession(patient, title)));
    }

    @Transactional(readOnly = true)
    public List<AssistantDtos.Session> list(LocalAccount actor, int page) {
        Patient patient = patient(actor);
        return sessions.findByPatient_IdOrderByUpdatedAtDescIdDesc(patient.getId(), PageRequest.of(page, 30))
                .stream().map(AssistantDtos.Session::of).toList();
    }

    @Transactional(readOnly = true)
    public List<AssistantDtos.Message> history(LocalAccount actor, Long sessionId, Long before) {
        owned(actor, sessionId, false);
        var recent = new ArrayList<>(messages.findRecent(sessionId, before, PageRequest.of(0, 50)));
        Collections.reverse(recent);
        return recent.stream().map(AssistantDtos.Message::of).toList();
    }

    /**
     * Sends a message in a conversation.
     * Remote AI inference is executed outside database transactions/locks to avoid holding connections.
     * Persistence is performed inside a short atomic transaction with row locking.
     */
    public AssistantDtos.Turn send(LocalAccount actor, Long sessionId, AssistantDtos.SendMessage request) {
        if (request.content() == null || request.content().isBlank() || request.content().length() > 2000
                || request.requestId() == null) {
            throw new BadRequestException("A message of 1 to 2000 characters and a request ID are required");
        }

        Patient patient = patient(actor);
        String content = request.content().strip();
        boolean optInAppointments = request.optInAppointments();

        // 1. Validate conversation exists and belongs to authenticated patient before checking idempotency or rate-limiting
        owned(actor, sessionId, false);

        // 2. Idempotency fast-path check (non-locking read)
        var existingTurn = checkExistingTurn(sessionId, request.requestId(), content, optInAppointments);
        if (existingTurn != null) {
            return existingTurn;
        }

        // 3. Rate limit acquisition
        limiter.acquire(actor.id());

        // 3. Deterministic Emergency check (deterministic safety gate, zero external calls)
        if (FaqChatbot.isEmergency(content)) {
            return commitTurn(sessionId, patient.getId(), request.requestId(), content,
                    FaqChatbot.EMERGENCY_RESPONSE, optInAppointments, AiResponseSource.EMERGENCY_ESCALATION);
        }

        AiResponse aiResponse = answer(actor.id(), sessionId, content, request);

        // 6. Persist turn under PESSIMISTIC_WRITE lock
        return commitTurn(sessionId, patient.getId(), request.requestId(), content,
                aiResponse.content(), optInAppointments, aiResponse.source());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(LocalAccount actor, Long sessionId) {
        AiChatSession session = owned(actor, sessionId, true);
        messages.deleteForSession(sessionId);
        sessions.delete(session);
    }

    private AssistantDtos.Turn commitTurn(Long sessionId, Long patientId, UUID requestId, String userContent,
                                          String assistantContent, boolean includeAppointments, AiResponseSource source) {
        return transactionTemplate.execute(status -> {
            // Acquire row lock on session (NOWAIT)
            AiChatSession session = sessions.findOwnedForUpdate(sessionId, patientId)
                    .orElseThrow(() -> new ResourceNotFoundException("Conversation not found"));

            // Concurrency recheck inside lock: did another request complete this requestId?
            var saved = messages.findBySession_IdAndRequestIdOrderByIdAsc(sessionId, requestId);
            if (!saved.isEmpty()) {
                AiChatMessage original = saved.getFirst();
                if (saved.size() != 2 || original.getRole() != AiChatMessage.Role.USER
                        || saved.getLast().getRole() != AiChatMessage.Role.ASSISTANT) {
                    throw new ConflictException("The saved message is incomplete. Please contact hospital support");
                }
                if (!original.getContent().equals(userContent)) {
                    throw new ConflictException("A request ID cannot be reused for a different message");
                }
                if (original.isIncludeAppointments() != includeAppointments) {
                    throw new ConflictException("A request ID cannot be reused with different consent parameters");
                }
                return new AssistantDtos.Turn(saved.stream().map(AssistantDtos.Message::of).toList());
            }

            var userMsg = messages.save(new AiChatMessage(session, AiChatMessage.Role.USER, userContent,
                    requestId, includeAppointments, AiResponseSource.USER));
            var assistantMsg = messages.save(new AiChatMessage(session, AiChatMessage.Role.ASSISTANT, assistantContent,
                    requestId, includeAppointments, source));
            session.touch();

            return new AssistantDtos.Turn(List.of(AssistantDtos.Message.of(userMsg), AssistantDtos.Message.of(assistantMsg)));
        });
    }

    private AssistantDtos.Turn checkExistingTurn(Long sessionId, UUID requestId, String userContent, boolean optInAppointments) {
        var saved = messages.findBySession_IdAndRequestIdOrderByIdAsc(sessionId, requestId);
        if (!saved.isEmpty()) {
            AiChatMessage original = saved.getFirst();
            if (saved.size() != 2 || original.getRole() != AiChatMessage.Role.USER
                    || saved.getLast().getRole() != AiChatMessage.Role.ASSISTANT) {
                throw new ConflictException("The saved message is incomplete. Please contact hospital support");
            }
            if (!original.getContent().equals(userContent)) {
                throw new ConflictException("A request ID cannot be reused for a different message");
            }
            if (original.isIncludeAppointments() != optInAppointments) {
                throw new ConflictException("A request ID cannot be reused with different consent parameters");
            }
            return new AssistantDtos.Turn(saved.stream().map(AssistantDtos.Message::of).toList());
        }
        return null;
    }

    private AiResponse answer(Long userId, Long sessionId, String content, AssistantDtos.SendMessage request) {
        String q = content.toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ");
        int language = PortalPlan.language(content);
        if (q.matches("(?U).*\\b(email|e-mail|ईमेल)\\b.*")
                && q.matches(".*(registered|my email|meri email|mera email|मेरी ईमेल).*")) {
            return localReply(List.of("Your registered email appears at the top of your Patient Dashboard.",
                    "Aapki registered email Patient Dashboard ke top par dikhti hai.",
                    "आपका ईमेल Patient Dashboard में सबसे ऊपर दिखता है।").get(language));
        }
        if (q.matches(".*(appointments?|bookings?|अपॉइंटमेंट).*")
                && q.matches(".*(abhi tak|kar chuk[ai]|kr chuk[ai]|kis doctor se|so far|have i booked|did i book|"
                    + "how many .*booked|total appointments|अब तक|किस डॉक्टर से).*")) {
            if (!request.optInAppointments()) {
                return localReply(List.of("Select 'Include appointment summary when requested' and ask again to see your booking count and doctors.",
                        "Apni bookings ka count aur doctors dekhne ke liye 'Include appointment summary when requested' select karke phir se poochhein.",
                        "बुकिंग की संख्या और डॉक्टर देखने के लिए 'Include appointment summary when requested' चुनकर फिर पूछें।").get(language));
            }
            return localReply(bookingHistory(userId, language));
        }
        boolean portal = aiEngine.isGroqEnabled();
        if (Boolean.TRUE.equals(request.includeBills()) && AssistantReads.billQuestion(content)) {
            return new AiResponse(reads.bills(userId, PortalPlan.language(content)), AiResponseSource.FAQ_FALLBACK);
        }
        if (portal && !Boolean.TRUE.equals(request.allowEducation())
                && !HealthQuestion.resolve(content, List.of()).isEmpty()) {
            String local = HealthQuestion.definition(HealthQuestion.resolve(content, List.of()), language);
            if (!local.isEmpty()) return localReply(local);
            return new AiResponse(List.of(
                    "To ask a general health question, enable Allow Groq and send it again without personal details.",
                    "General health question ke liye Allow Groq select karein aur bina personal details ke phir se poochhein.",
                    "सामान्य स्वास्थ्य जानकारी के लिए Allow Groq चुनें और बिना निजी जानकारी के फिर से पूछें।")
                    .get(PortalPlan.language(content)), AiResponseSource.FAQ_FALLBACK);
        }
        boolean education = portal && Boolean.TRUE.equals(request.allowEducation());
        String prompt = content;
        if (education || (portal && PortalAssistant.followUp(content))) {
            var questions = messages.findRecent(sessionId, Long.MAX_VALUE, PageRequest.of(0, 5)).stream()
                    .filter(m -> m.getRole() == AiChatMessage.Role.USER).map(AiChatMessage::getContent).toList();
            if (education) {
                String safe = HealthQuestion.resolve(content, questions);
                if (!safe.isEmpty()) {
                    int lang = PortalPlan.language(content);
                    String reply = groq.educate(safe, lang);
                    if (reply.isBlank()) {
                        String local = HealthQuestion.definition(safe, lang);
                        if (!local.isEmpty()) return localReply(local);
                    }
                    String fallback = List.of("I couldn't verify a general answer. Please ask a clinician.",
                            "Abhi jawab nahi mil saka. Doctor se poochhein.",
                            "अभी जवाब उपलब्ध नहीं है। डॉक्टर से पूछें।").get(lang);
                    return new AiResponse(reply.isBlank() ? fallback : PortalRequest.PREFIX + reply,
                            AiResponseSource.FAQ_FALLBACK);
                }
            }
            if (PortalAssistant.followUp(content)) prompt = PortalAssistant.resolve(content, questions);
        }
        String context = request.optInAppointments() ? buildSanitizedAppointmentSummary(userId) : null;
        if (portal && context != null && content.toLowerCase(java.util.Locale.ROOT)
                .matches("(?s).*(appointment history|past appointments|recent appointments|pichli appointment|पिछली अपॉइंटमेंट).*")) {
            return new AiResponse(context, AiResponseSource.FAQ_FALLBACK);
        }
        return aiEngine.generateResponse(prompt, context);
    }

    private static AiResponse localReply(String text) {
        return new AiResponse(text, AiResponseSource.FAQ_FALLBACK);
    }

    private String bookingHistory(Long userId, int language) {
        var rows = appointmentRepository.findByPatient_User_IdOrderByCreatedAtDesc(userId);
        String title = List.of("Total bookings (all statuses)", "Total bookings (sabhi status mila kar)",
                "कुल बुकिंग (सभी स्थितियाँ)").get(language);
        StringBuilder result = new StringBuilder(title).append(": ").append(rows.size());
        record DoctorKey(Long id, String name) {}
        var counts = new java.util.LinkedHashMap<DoctorKey, Integer>();
        for (var row : rows) {
            var doctor = row.getDoctor();
            String name = doctor == null ? "" : ((doctor.getFirstName() == null ? "" : doctor.getFirstName())
                    + " " + (doctor.getLastName() == null ? "" : doctor.getLastName())).strip();
            var key = new DoctorKey(doctor == null ? null : doctor.getId(), name.isBlank() ? "Doctor unavailable" : name);
            counts.merge(key, 1, Integer::sum);
        }
        for (var entry : counts.entrySet()) {
            if (result.length() + entry.getKey().name().length() > 7400) {
                result.append("\n… My Appointments");
                break;
            }
            result.append("\n").append(entry.getKey().name()).append(" · ").append(entry.getValue());
        }
        return result.toString();
    }

    private String buildSanitizedAppointmentSummary(Long userId) {
        try {
            List<Appointment> appts = appointmentRepository.findByPatient_User_IdOrderByCreatedAtDesc(userId);
            if (appts == null || appts.isEmpty()) {
                return "Patient has no recorded appointments in the system.";
            }
            List<String> list = new ArrayList<>();
            for (Appointment a : appts) {
                if (list.size() >= 3) break;
                String spec = a.getDoctor() != null && a.getDoctor().getSpecialization() != null
                        ? a.getDoctor().getSpecialization().getName() : "General Consultation";
                String date = a.getSlot() != null && a.getSlot().getDate() != null
                        ? a.getSlot().getDate().toString() : "TBD";
                String time = a.getSlot() != null && a.getSlot().getStartTime() != null
                        ? a.getSlot().getStartTime().toString() : "TBD";
                list.add(String.format("Department: %s, Date: %s, Time: %s, Status: %s",
                        spec, date, time, a.getStatus()));
            }
            return String.join("; ", list);
        } catch (Exception ex) {
            return "Appointment information temporarily unavailable.";
        }
    }

    private Patient patient(LocalAccount actor) {
        Patient patient = patients.getPatientByUserId(actor.id());
        if (patient.getUser().getRole() != Role.PATIENT) {
            throw new ForbiddenException("The assistant is available to patients only");
        }
        return patient;
    }

    private AiChatSession owned(LocalAccount actor, Long id, boolean lock) {
        Long patientId = patient(actor).getId();
        return (lock ? sessions.findOwnedForUpdate(id, patientId) : sessions.findByIdAndPatient_Id(id, patientId))
                .orElseThrow(() -> new ResourceNotFoundException("Conversation not found"));
    }
}
