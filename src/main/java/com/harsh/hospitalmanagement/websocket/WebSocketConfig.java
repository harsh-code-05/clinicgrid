package com.harsh.hospitalmanagement.websocket;

import com.harsh.hospitalmanagement.security.LocalAccount;
import com.harsh.hospitalmanagement.service.VideoConsultationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.SubscribableChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.server.support.HttpSessionHandshakeInterceptor;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Configuration
@EnableWebSocketMessageBroker
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final VideoConsultationService videoConsultationService;
    private final SubscribableChannel clientOutboundChannel;
    private final HttpSessionRevocationRegistry sessionRevocationRegistry;
    private final java.util.concurrent.ConcurrentHashMap<String, LocalAccount> actorByWebSocketId =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Object closedWebSocketLock = new Object();
    private final java.util.Set<String> closedWebSocketIds = java.util.Collections.newSetFromMap(
            new java.util.LinkedHashMap<String, Boolean>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> eldest) {
                    return size() > 10_000;
                }
            });

    private static final Pattern TOPIC_PATTERN = Pattern.compile("^/topic/video/room/(\\d+)$");
    private static final Pattern APP_PATTERN = Pattern.compile("^/app/video/signal/(\\d+)$");

    private static final java.util.Set<StompCommand> PERMITTED_CLIENT_COMMANDS = java.util.Set.of(
            StompCommand.CONNECT,
            StompCommand.STOMP,
            StompCommand.SUBSCRIBE,
            StompCommand.UNSUBSCRIBE,
            StompCommand.SEND,
            StompCommand.DISCONNECT,
            StompCommand.ACK,
            StompCommand.NACK
    );

    private final String frontendUrl;
    private final String additionalOrigins;
    private final boolean allowLocalhost;

    public WebSocketConfig(
            VideoConsultationService videoConsultationService,
            @Lazy @Qualifier("clientOutboundChannel") SubscribableChannel clientOutboundChannel,
            @org.springframework.beans.factory.annotation.Value("${app.frontend.url:http://localhost:5173/}") String frontendUrl,
            @org.springframework.beans.factory.annotation.Value("${app.cors.allowed-origins:}") String additionalOrigins,
            @org.springframework.beans.factory.annotation.Value("${app.cors.allow-localhost:true}") boolean allowLocalhost
    ) {
        this(videoConsultationService, clientOutboundChannel, null, frontendUrl, additionalOrigins, allowLocalhost);
    }

    @Autowired
    public WebSocketConfig(
            VideoConsultationService videoConsultationService,
            @Lazy @Qualifier("clientOutboundChannel") SubscribableChannel clientOutboundChannel,
            @Autowired(required = false) HttpSessionRevocationRegistry sessionRevocationRegistry,
            @org.springframework.beans.factory.annotation.Value("${app.frontend.url:http://localhost:5173/}") String frontendUrl,
            @org.springframework.beans.factory.annotation.Value("${app.cors.allowed-origins:}") String additionalOrigins,
            @org.springframework.beans.factory.annotation.Value("${app.cors.allow-localhost:true}") boolean allowLocalhost
    ) {
        this.videoConsultationService = videoConsultationService;
        this.clientOutboundChannel = clientOutboundChannel;
        this.sessionRevocationRegistry = sessionRevocationRegistry;
        this.frontendUrl = frontendUrl;
        this.additionalOrigins = additionalOrigins;
        this.allowLocalhost = allowLocalhost;
    }

    private String[] resolveAllowedOriginPatterns() {
        java.util.Set<String> patterns = new java.util.LinkedHashSet<>();
        if (frontendUrl != null && !frontendUrl.isBlank()) {
            String norm = frontendUrl.replaceAll("/+$", "").trim();
            if (!norm.isEmpty()) patterns.add(norm);
        }
        if (allowLocalhost) {
            patterns.add("http://localhost:[*]");
            patterns.add("http://localhost:*");
            patterns.add("http://127.0.0.1:[*]");
            patterns.add("http://127.0.0.1:*");
            patterns.add("http://localhost:5173");
            patterns.add("http://127.0.0.1:5173");
        }
        if (additionalOrigins != null && !additionalOrigins.isBlank()) {
            for (String origin : additionalOrigins.split(",")) {
                String trimmed = origin.replaceAll("/+$", "").trim();
                if (!trimmed.isEmpty() && !"*".equals(trimmed)) {
                    patterns.add(trimmed);
                }
            }
        }
        if (patterns.isEmpty()) {
            return new String[0];
        }
        return patterns.toArray(new String[0]);
    }

    private void sendErrorToClient(StompHeaderAccessor accessor, String errorMessage) {
        if (clientOutboundChannel != null && accessor != null && accessor.getSessionId() != null) {
            try {
                StompHeaderAccessor errorAccessor = StompHeaderAccessor.create(StompCommand.ERROR);
                String sanitized = (errorMessage != null && !errorMessage.isBlank())
                        ? errorMessage.replaceAll("[\\r\\n]+", " ").trim()
                        : "Access denied";
                if (sanitized.length() > 200) {
                    sanitized = sanitized.substring(0, 200);
                }
                errorAccessor.setMessage(sanitized);
                errorAccessor.setSessionId(accessor.getSessionId());
                if (accessor.getReceipt() != null) {
                    errorAccessor.setReceiptId(accessor.getReceipt());
                }
                clientOutboundChannel.send(MessageBuilder.createMessage(
                        new byte[0], errorAccessor.getMessageHeaders()
                ));
            } catch (Exception e) {
                // ignore delivery failure
            }
        }
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.setPreserveReceiveOrder(true);
        String[] allowedOrigins = resolveAllowedOriginPatterns();

        registry.addEndpoint("/ws/signaling")
                .setAllowedOriginPatterns(allowedOrigins)
                .addInterceptors(new HttpSessionHandshakeInterceptor());

        registry.addEndpoint("/ws/signaling")
                .setAllowedOriginPatterns(allowedOrigins)
                .addInterceptors(new HttpSessionHandshakeInterceptor())
                .withSockJS();
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic", "/queue");
        registry.setApplicationDestinationPrefixes("/app");
        registry.setUserDestinationPrefix("/user");
        registry.setPreservePublishOrder(true);
    }

    @Override
    public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
        registration.addDecoratorFactory((WebSocketHandler delegate) -> new WebSocketHandlerDecorator(delegate) {
            @Override
            public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                super.afterConnectionEstablished(session);
                if (sessionRevocationRegistry != null) {
                    String httpSessionId = extractHttpSessionId(session.getAttributes());
                    if (httpSessionId != null) {
                        sessionRevocationRegistry.registerWebSocketSession(httpSessionId, session);
                    }
                }
            }

            @Override
            public void afterConnectionClosed(WebSocketSession session, CloseStatus closeStatus) throws Exception {
                if (session != null && session.getId() != null) {
                    markWebSocketClosed(session.getId());
                }
                if (sessionRevocationRegistry != null && session != null) {
                    String httpSessionId = extractHttpSessionId(session.getAttributes());
                    if (httpSessionId != null) {
                        sessionRevocationRegistry.unregisterWebSocketSession(httpSessionId, session);
                    }
                }
                super.afterConnectionClosed(session, closeStatus);
            }
        });
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(createInboundChannelInterceptor());
    }

    @Override
    public void configureClientOutboundChannel(ChannelRegistration registration) {
        registration.interceptors(createOutboundChannelInterceptor());
    }

    ChannelInterceptor createOutboundChannelInterceptor() {
        return new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                SimpMessageHeaderAccessor accessor =
                        MessageHeaderAccessor.getAccessor(message, SimpMessageHeaderAccessor.class);
                if (accessor == null) {
                    return message;
                }
                String wsSessionId = accessor.getSessionId();
                if (sessionRevocationRegistry != null) {
                    if (wsSessionId != null && sessionRevocationRegistry.isWebSocketSessionRevoked(wsSessionId)) {
                        return null;
                    }
                    String httpSessionId = extractHttpSessionId(accessor.getSessionAttributes());
                    if (httpSessionId != null && sessionRevocationRegistry.isSessionRevoked(httpSessionId)) {
                        return null;
                    }
                }
                String destination = accessor.getDestination();
                if (destination != null && videoConsultationService != null) {
                    Matcher matcher = TOPIC_PATTERN.matcher(destination);
                    if (matcher.matches()) {
                        Long appointmentId = parseBoundedAppointmentId(matcher.group(1));
                        if (appointmentId == null) {
                            return null;
                        }
                        LocalAccount subscriberActor = resolveSubscriberActor(accessor, wsSessionId);
                        if (subscriberActor == null) {
                            return null;
                        }
                        try {
                            videoConsultationService.validateSignalingAccess(appointmentId, subscriberActor);
                        } catch (RuntimeException denied) {
                            return null;
                        }
                    }
                }
                return message;
            }
        };
    }

    private LocalAccount resolveSubscriberActor(SimpMessageHeaderAccessor accessor, String wsSessionId) {
        if (accessor.getUser() instanceof Authentication auth && auth.isAuthenticated()) {
            try {
                return LocalAccount.require(auth);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return wsSessionId != null ? actorByWebSocketId.get(wsSessionId) : null;
    }

    private void registerActorIfOpen(String wsSessionId, LocalAccount actor) {
        if (wsSessionId == null || wsSessionId.isBlank() || actor == null) {
            return;
        }
        synchronized (closedWebSocketLock) {
            if (closedWebSocketIds.contains(wsSessionId)) {
                return;
            }
            actorByWebSocketId.put(wsSessionId, actor);
        }
    }

    private void markWebSocketClosed(String wsSessionId) {
        if (wsSessionId == null || wsSessionId.isBlank()) {
            return;
        }
        synchronized (closedWebSocketLock) {
            closedWebSocketIds.add(wsSessionId);
            actorByWebSocketId.remove(wsSessionId);
        }
    }

    private static Long parseBoundedAppointmentId(String raw) {
        try {
            long id = Long.parseLong(raw);
            return id > 0 && id <= 10_000_000_000L ? id : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String extractHttpSessionId(Map<String, Object> sessionAttributes) {
        if (sessionAttributes == null) {
            return null;
        }
        Object raw = sessionAttributes.get(HttpSessionHandshakeInterceptor.HTTP_SESSION_ID_ATTR_NAME);
        return raw instanceof String s && !s.isBlank() ? s : null;
    }

    ChannelInterceptor createInboundChannelInterceptor() {
        return new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                StompHeaderAccessor accessor =
                        MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
                if (accessor == null) {
                    return message;
                }

                StompCommand command = accessor.getCommand();
                if (command != null && !PERMITTED_CLIENT_COMMANDS.contains(command)) {
                    sendErrorToClient(accessor, "Client command not permitted: " + command);
                    throw new AccessDeniedException("Client command not permitted: " + command);
                }

                if (command != null && command != StompCommand.DISCONNECT && sessionRevocationRegistry != null) {
                    String httpSessionId = extractHttpSessionId(accessor.getSessionAttributes());
                    if (httpSessionId != null && sessionRevocationRegistry.isSessionRevoked(httpSessionId)) {
                        sendErrorToClient(accessor, "HTTP session logged out or invalidated");
                        throw new AccessDeniedException("HTTP session logged out or invalidated");
                    }
                }

                if (command == StompCommand.DISCONNECT) {
                    markWebSocketClosed(accessor.getSessionId());
                } else if (command == StompCommand.CONNECT || command == StompCommand.STOMP) {
                    Authentication auth = (Authentication) accessor.getUser();
                    if (auth == null || !auth.isAuthenticated()) {
                        sendErrorToClient(accessor, "Unauthenticated WebSocket connection");
                        throw new AccessDeniedException("Unauthenticated WebSocket connection");
                    }
                    registerActorIfOpen(accessor.getSessionId(), LocalAccount.require(auth));
                } else if (command == StompCommand.SUBSCRIBE) {
                    String destination = accessor.getDestination();
                    if (destination == null) {
                        sendErrorToClient(accessor, "Destination required for subscription");
                        throw new AccessDeniedException("Destination required for subscription");
                    }
                    Matcher matcher = TOPIC_PATTERN.matcher(destination);
                    if (!matcher.matches()) {
                        sendErrorToClient(accessor, "Unauthorized subscription destination: " + destination);
                        throw new AccessDeniedException("Unauthorized subscription destination: " + destination);
                    }
                    Long appointmentId = parseBoundedAppointmentId(matcher.group(1));
                    if (appointmentId == null) {
                        sendErrorToClient(accessor, "Invalid appointment ID");
                        throw new AccessDeniedException("Invalid appointment ID");
                    }
                    Authentication auth = (Authentication) accessor.getUser();
                    if (auth == null) {
                        sendErrorToClient(accessor, "Unauthenticated subscription");
                        throw new AccessDeniedException("Unauthenticated subscription");
                    }
                    LocalAccount actor = LocalAccount.require(auth);
                    try {
                        videoConsultationService.validateSignalingAccess(appointmentId, actor);
                    } catch (Exception ex) {
                        sendErrorToClient(accessor, ex.getMessage());
                        throw ex;
                    }
                    registerActorIfOpen(accessor.getSessionId(), actor);
                } else if (command == StompCommand.SEND) {
                    String destination = accessor.getDestination();
                    if (destination == null) {
                        sendErrorToClient(accessor, "Destination required for send");
                        throw new AccessDeniedException("Destination required for send");
                    }
                    if (destination.startsWith("/topic/") || destination.startsWith("/queue/")) {
                        sendErrorToClient(accessor, "Direct publishing to broker destination is forbidden: " + destination);
                        throw new AccessDeniedException("Direct publishing to broker destination is forbidden: " + destination);
                    }
                    Matcher matcher = APP_PATTERN.matcher(destination);
                    if (!matcher.matches()) {
                        sendErrorToClient(accessor, "Unauthorized message destination: " + destination);
                        throw new AccessDeniedException("Unauthorized message destination: " + destination);
                    }
                    Long appointmentId;
                    try {
                        appointmentId = Long.parseLong(matcher.group(1));
                    } catch (NumberFormatException e) {
                        sendErrorToClient(accessor, "Invalid appointment ID");
                        throw new AccessDeniedException("Invalid appointment ID");
                    }
                    if (appointmentId <= 0 || appointmentId > 10_000_000_000L) {
                        sendErrorToClient(accessor, "Invalid appointment ID");
                        throw new AccessDeniedException("Invalid appointment ID");
                    }
                    Authentication auth = (Authentication) accessor.getUser();
                    if (auth == null) {
                        sendErrorToClient(accessor, "Unauthenticated signaling message");
                        throw new AccessDeniedException("Unauthenticated signaling message");
                    }
                    LocalAccount actor = LocalAccount.require(auth);
                    try {
                        videoConsultationService.validateSignalingAccess(appointmentId, actor);
                    } catch (Exception ex) {
                        sendErrorToClient(accessor, ex.getMessage());
                        throw ex;
                    }
                    registerActorIfOpen(accessor.getSessionId(), actor);
                }

                return message;
            }
        };
    }
}
