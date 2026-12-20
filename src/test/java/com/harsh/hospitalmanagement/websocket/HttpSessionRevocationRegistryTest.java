package com.harsh.hospitalmanagement.websocket;

import com.harsh.hospitalmanagement.entity.Appointment;
import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.AppointmentStatus;
import com.harsh.hospitalmanagement.enums.ConsultationMode;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.repository.AppointmentRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.service.VideoConsultationService;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.SubscribableChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HttpSessionRevocationRegistryTest {

    @Test
    void markSessionRevokedClosesBoundWebSocketSessionsAndRejectsFurtherStompFrames() throws Exception {
        HttpSessionRevocationRegistry registry = new HttpSessionRevocationRegistry();
        WebSocketSession wsSession = mock(WebSocketSession.class);
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("HTTP.SESSION.ID", "http-sess-42");
        when(wsSession.getAttributes()).thenReturn(attrs);
        when(wsSession.isOpen()).thenReturn(true);

        registry.registerWebSocketSession("http-sess-42", wsSession);
        assertThat(registry.isSessionRevoked("http-sess-42")).isFalse();

        registry.markSessionRevoked("http-sess-42");
        assertThat(registry.isSessionRevoked("http-sess-42")).isTrue();
        verify(wsSession).close(any(CloseStatus.class));

        AppointmentRepository appointmentRepository = mock(AppointmentRepository.class);
        UserRepository userRepository = mock(UserRepository.class);

        VideoConsultationService videoService = new VideoConsultationService(appointmentRepository, userRepository);
        videoService.setWebrtcEnabled(true);

        SubscribableChannel clientOutboundChannel = mock(SubscribableChannel.class);
        WebSocketConfig config = new WebSocketConfig(
                videoService,
                clientOutboundChannel,
                registry,
                "http://localhost:5173",
                "",
                true);
        ChannelInterceptor interceptor = ReflectionTestUtils.invokeMethod(config, "createInboundChannelInterceptor");
        assertThat(interceptor).isNotNull();

        LocalAccount account = new LocalAccount(10L, "patient@clinicgrid.tech");
        LocalAccount.PasswordPrincipal principal =
                new LocalAccount.PasswordPrincipal(account, "hash", Role.PATIENT);
        Authentication auth = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());

        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.SEND);
        accessor.setDestination("/app/video/signal/101");
        accessor.setUser(auth);
        accessor.setSessionAttributes(attrs);
        accessor.setLeaveMutable(true);
        Message<byte[]> msg = MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());

        MessageChannel channel = mock(MessageChannel.class);
        assertThatThrownBy(() -> interceptor.preSend(msg, channel))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("HTTP session logged out or invalidated");
    }

    @Test
    void validateSignalingAccessRejectsUserWhoseLiveDatabaseRoleChangedSinceLogin() {
        AppointmentRepository appointmentRepository = mock(AppointmentRepository.class);
        UserRepository userRepository = mock(UserRepository.class);

        User doctorUser = new User();
        doctorUser.setId(20L);
        doctorUser.setRole(Role.DOCTOR);
        Doctor doctor = new Doctor();
        doctor.setId(2L);
        doctor.setUser(doctorUser);

        User patientUser = new User();
        patientUser.setId(10L);
        patientUser.setRole(Role.PATIENT);
        Patient patient = new Patient();
        patient.setId(1L);
        patient.setUser(patientUser);

        Appointment appt = new Appointment();
        appt.setId(101L);
        appt.setDoctor(doctor);
        appt.setPatient(patient);
        appt.setStatus(AppointmentStatus.CONFIRMED);
        ReflectionTestUtils.setField(appt, "consultationMode", ConsultationMode.VIDEO);

        when(appointmentRepository.findById(101L)).thenReturn(Optional.of(appt));
        // Stale session still carries DOCTOR, but DB role was revoked to PATIENT.
        when(userRepository.findRoleById(20L)).thenReturn(Optional.of(Role.PATIENT));

        VideoConsultationService service = new VideoConsultationService(appointmentRepository, userRepository);
        service.setWebrtcEnabled(true);

        LocalAccount doctorAccount = new LocalAccount(20L, "doc@clinicgrid.tech");
        assertThatThrownBy(() -> service.validateSignalingAccess(101L, doctorAccount))
                .isInstanceOf(com.harsh.hospitalmanagement.exception.ForbiddenException.class)
                .hasMessage("Your account role is no longer eligible for this consultation room");
    }

    @Test
    void revokePasswordSessionsClosesOtherPasswordSocketsDropsOutboundAndTracksSessionRotation() throws Exception {
        HttpSessionRevocationRegistry registry = new HttpSessionRevocationRegistry();
        WebSocketSession pwSocket = mock(WebSocketSession.class);
        when(pwSocket.isOpen()).thenReturn(true);
        when(pwSocket.getId()).thenReturn("ws-pw-1");
        WebSocketSession googleSocket = mock(WebSocketSession.class);
        when(googleSocket.isOpen()).thenReturn(true);
        when(googleSocket.getId()).thenReturn("ws-google-2");

        registry.registerPasswordSession(77L, "pw-sess-1");
        registry.registerWebSocketSession("pw-sess-1", pwSocket);
        registry.registerWebSocketSession("google-sess-2", googleSocket);

        registry.revokePasswordSessionsForUser(77L, "google-sess-2");

        assertThat(registry.isSessionRevoked("pw-sess-1")).isTrue();
        assertThat(registry.isSessionRevoked("google-sess-2")).isFalse();
        assertThat(registry.isWebSocketSessionRevoked("ws-pw-1")).isTrue();
        assertThat(registry.isWebSocketSessionRevoked("ws-google-2")).isFalse();
        verify(pwSocket).close(any(CloseStatus.class));

        VideoConsultationService videoService = new VideoConsultationService(
                mock(AppointmentRepository.class), mock(UserRepository.class));
        videoService.setWebrtcEnabled(true);
        WebSocketConfig config = new WebSocketConfig(
                videoService,
                mock(SubscribableChannel.class),
                registry,
                "http://localhost:5173",
                "",
                true);
        ChannelInterceptor outbound = ReflectionTestUtils.invokeMethod(config, "createOutboundChannelInterceptor");
        assertThat(outbound).isNotNull();

        // Simulate real SimpleBrokerMessageHandler outbound MESSAGE frames: SimpMessageHeaderAccessor with only simpSessionId (no sessionAttributes)
        org.springframework.messaging.simp.SimpMessageHeaderAccessor brokerRevokedAccessor =
                org.springframework.messaging.simp.SimpMessageHeaderAccessor.create(
                        org.springframework.messaging.simp.SimpMessageType.MESSAGE);
        brokerRevokedAccessor.setSessionId("ws-pw-1");
        Message<?> brokerDropped = outbound.preSend(
                MessageBuilder.createMessage(new byte[0], brokerRevokedAccessor.getMessageHeaders()),
                mock(MessageChannel.class));
        assertThat(brokerDropped).isNull();

        org.springframework.messaging.simp.SimpMessageHeaderAccessor brokerActiveAccessor =
                org.springframework.messaging.simp.SimpMessageHeaderAccessor.create(
                        org.springframework.messaging.simp.SimpMessageType.MESSAGE);
        brokerActiveAccessor.setSessionId("ws-google-2");
        Message<?> brokerForwarded = outbound.preSend(
                MessageBuilder.createMessage(new byte[0], brokerActiveAccessor.getMessageHeaders()),
                mock(MessageChannel.class));
        assertThat(brokerForwarded).isNotNull();

        // After WebSocket transport disconnects and unregisters, queued outbound frames for ws-pw-1 must still drop
        registry.unregisterWebSocketSession("pw-sess-1", pwSocket);
        org.springframework.messaging.simp.SimpMessageHeaderAccessor afterUnregisterAccessor =
                org.springframework.messaging.simp.SimpMessageHeaderAccessor.create(
                        org.springframework.messaging.simp.SimpMessageType.MESSAGE);
        afterUnregisterAccessor.setSessionId("ws-pw-1");
        Message<?> droppedAfterUnregister = outbound.preSend(
                MessageBuilder.createMessage(new byte[0], afterUnregisterAccessor.getMessageHeaders()),
                mock(MessageChannel.class));
        assertThat(droppedAfterUnregister).isNull();

        StompHeaderAccessor revokedAccessor = StompHeaderAccessor.create(StompCommand.MESSAGE);
        revokedAccessor.setSessionAttributes(Map.of("HTTP.SESSION.ID", "pw-sess-1"));
        Message<?> dropped = outbound.preSend(
                MessageBuilder.createMessage(new byte[0], revokedAccessor.getMessageHeaders()),
                mock(MessageChannel.class));
        assertThat(dropped).isNull();

        StompHeaderAccessor activeAccessor = StompHeaderAccessor.create(StompCommand.MESSAGE);
        activeAccessor.setSessionAttributes(Map.of("HTTP.SESSION.ID", "google-sess-2"));
        Message<?> forwarded = outbound.preSend(
                MessageBuilder.createMessage(new byte[0], activeAccessor.getMessageHeaders()),
                mock(MessageChannel.class));
        assertThat(forwarded).isNotNull();

        registry.sessionIdChanged(null, "pre-oauth-id");
        assertThat(registry.isSessionRevoked("pre-oauth-id")).isTrue();
    }
}
