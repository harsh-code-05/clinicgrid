package com.harsh.hospitalmanagement.websocket;

import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionIdListener;
import jakarta.servlet.http.HttpSessionListener;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks revoked/destroyed HTTP session IDs and active WebSocket sessions bound to HTTP sessions
 * so logout, session rotation, or credential revocation immediately terminates and rejects further STOMP signaling.
 */
@Component
public class HttpSessionRevocationRegistry implements HttpSessionListener, HttpSessionIdListener {

    private static final long REVOCATION_RETENTION_SECONDS = 3600L;
    private static final int MAX_REVOKED_ENTRIES = 10_000;

    private final ConcurrentHashMap<String, Instant> revokedSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> revokedWebSocketSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<WebSocketSession>> activeSocketsByHttpSession = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> httpSessionByWebSocketId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<String>> activePasswordSessionsByUser = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> userIdByPasswordSession = new ConcurrentHashMap<>();

    public void registerWebSocketSession(String httpSessionId, WebSocketSession socket) {
        if (httpSessionId == null || httpSessionId.isBlank() || socket == null) {
            return;
        }
        String wsSessionId = normalizeWebSocketSessionId(socket);
        if (isSessionRevoked(httpSessionId)) {
            markWebSocketSessionRevoked(wsSessionId);
            closeQuietly(socket);
            return;
        }
        boolean[] rejected = {false};
        activeSocketsByHttpSession.compute(httpSessionId, (ignored, existing) -> {
            if (isSessionRevoked(httpSessionId)) {
                rejected[0] = true;
                return existing;
            }
            Set<WebSocketSession> set = existing != null ? existing : ConcurrentHashMap.newKeySet();
            set.add(socket);
            if (wsSessionId != null) {
                httpSessionByWebSocketId.put(wsSessionId, httpSessionId);
            }
            return set;
        });
        if (rejected[0] || isSessionRevoked(httpSessionId)) {
            markWebSocketSessionRevoked(wsSessionId);
            if (wsSessionId != null) {
                httpSessionByWebSocketId.remove(wsSessionId, httpSessionId);
            }
            closeQuietly(socket);
            closeSocketsForSession(httpSessionId);
        }
    }

    public void unregisterWebSocketSession(String httpSessionId, WebSocketSession socket) {
        if (httpSessionId == null || socket == null) {
            return;
        }
        String wsSessionId = normalizeWebSocketSessionId(socket);
        activeSocketsByHttpSession.computeIfPresent(httpSessionId, (ignored, sockets) -> {
            sockets.remove(socket);
            return sockets.isEmpty() ? null : sockets;
        });
        if (wsSessionId != null) {
            if (isSessionRevoked(httpSessionId)) {
                markWebSocketSessionRevoked(wsSessionId);
            }
            httpSessionByWebSocketId.remove(wsSessionId, httpSessionId);
        }
    }

    public void registerPasswordSession(long userId, String httpSessionId) {
        if (httpSessionId == null || httpSessionId.isBlank()) {
            return;
        }
        if (isSessionRevoked(httpSessionId)) {
            return;
        }
        Long previousUser = userIdByPasswordSession.put(httpSessionId, userId);
        if (previousUser != null && previousUser != userId) {
            removePasswordSessionFromUser(previousUser, httpSessionId);
        }
        activePasswordSessionsByUser.compute(userId, (ignored, existing) -> {
            Set<String> set = existing != null ? existing : ConcurrentHashMap.newKeySet();
            set.add(httpSessionId);
            return set;
        });
        if (isSessionRevoked(httpSessionId)) {
            userIdByPasswordSession.remove(httpSessionId, userId);
            removePasswordSessionFromUser(userId, httpSessionId);
        }
    }

    public void revokePasswordSessionsForUser(long userId, String preservedSessionId) {
        Set<String> tracked = activePasswordSessionsByUser.remove(userId);
        if (tracked == null || tracked.isEmpty()) {
            return;
        }
        List<String> toRevoke = new ArrayList<>();
        for (String sessionId : tracked) {
            if (preservedSessionId != null && preservedSessionId.equals(sessionId)) {
                continue;
            }
            userIdByPasswordSession.remove(sessionId, userId);
            toRevoke.add(sessionId);
        }
        for (String sessionId : toRevoke) {
            markSessionRevoked(sessionId);
        }
    }

    public void markSessionRevoked(String httpSessionId) {
        if (httpSessionId == null || httpSessionId.isBlank()) {
            return;
        }
        Long userId = userIdByPasswordSession.remove(httpSessionId);
        if (userId != null) {
            removePasswordSessionFromUser(userId, httpSessionId);
        }
        recordRevoked(revokedSessions, httpSessionId);
        closeSocketsForSession(httpSessionId);
    }

    public boolean isSessionRevoked(String httpSessionId) {
        return isEntryRevoked(revokedSessions, httpSessionId);
    }

    public boolean isWebSocketSessionRevoked(String webSocketSessionId) {
        if (webSocketSessionId == null || webSocketSessionId.isBlank()) {
            return false;
        }
        String httpSessionId = httpSessionByWebSocketId.get(webSocketSessionId);
        if (httpSessionId != null && isSessionRevoked(httpSessionId)) {
            markWebSocketSessionRevoked(webSocketSessionId);
            httpSessionByWebSocketId.remove(webSocketSessionId, httpSessionId);
            return true;
        }
        return isEntryRevoked(revokedWebSocketSessions, webSocketSessionId);
    }

    @Override
    public void sessionDestroyed(HttpSessionEvent se) {
        if (se != null && se.getSession() != null) {
            markSessionRevoked(se.getSession().getId());
        }
    }

    @Override
    public void sessionIdChanged(HttpSessionEvent se, String oldSessionId) {
        if (oldSessionId != null && !oldSessionId.isBlank()) {
            markSessionRevoked(oldSessionId);
        }
    }

    private void removePasswordSessionFromUser(long userId, String httpSessionId) {
        activePasswordSessionsByUser.computeIfPresent(userId, (ignored, sessions) -> {
            sessions.remove(httpSessionId);
            return sessions.isEmpty() ? null : sessions;
        });
    }

    private void markWebSocketSessionRevoked(String webSocketSessionId) {
        if (webSocketSessionId == null || webSocketSessionId.isBlank()) {
            return;
        }
        recordRevoked(revokedWebSocketSessions, webSocketSessionId);
    }

    private static String normalizeWebSocketSessionId(WebSocketSession socket) {
        String id = socket.getId();
        return id != null && !id.isBlank() ? id : null;
    }

    private void closeSocketsForSession(String httpSessionId) {
        Set<WebSocketSession> sockets = activeSocketsByHttpSession.remove(httpSessionId);
        if (sockets != null) {
            for (WebSocketSession socket : sockets) {
                String wsSessionId = socket != null ? normalizeWebSocketSessionId(socket) : null;
                if (wsSessionId != null) {
                    markWebSocketSessionRevoked(wsSessionId);
                    httpSessionByWebSocketId.remove(wsSessionId, httpSessionId);
                }
                closeQuietly(socket);
            }
        }
    }

    private static boolean isEntryRevoked(ConcurrentHashMap<String, Instant> map, String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        Instant revokedAt = map.get(key);
        if (revokedAt == null) {
            return false;
        }
        if (revokedAt.plusSeconds(REVOCATION_RETENTION_SECONDS).isBefore(Instant.now())) {
            map.remove(key, revokedAt);
            return false;
        }
        return true;
    }

    private static void closeQuietly(WebSocketSession socket) {
        if (socket != null && socket.isOpen()) {
            try {
                socket.close(CloseStatus.POLICY_VIOLATION.withReason("HTTP session invalidated"));
            } catch (IOException ignored) {
                // Socket may already be closing or closed.
            }
        }
    }

    private static void recordRevoked(ConcurrentHashMap<String, Instant> map, String key) {
        synchronized (map) {
            if (!map.containsKey(key) && map.size() >= MAX_REVOKED_ENTRIES) {
                pruneToCapacityLocked(map, MAX_REVOKED_ENTRIES - 1);
            }
            map.put(key, Instant.now());
        }
    }

    private static void pruneToCapacityLocked(ConcurrentHashMap<String, Instant> map, int maxEntriesBeforeInsert) {
        Instant cutoff = Instant.now().minusSeconds(REVOCATION_RETENTION_SECONDS);
        int targetSize = Math.min((MAX_REVOKED_ENTRIES * 3) / 4, maxEntriesBeforeInsert);
        Iterator<Map.Entry<String, Instant>> it = map.entrySet().iterator();
        while (it.hasNext() && map.size() > targetSize) {
            if (it.next().getValue().isBefore(cutoff)) {
                it.remove();
            }
        }
        if (map.size() > targetSize) {
            List<Map.Entry<String, Instant>> snapshot = new ArrayList<>(map.entrySet());
            snapshot.sort(Map.Entry.comparingByValue());
            int toRemove = Math.max(0, snapshot.size() - targetSize);
            for (int i = 0; i < toRemove && map.size() > targetSize; i++) {
                Map.Entry<String, Instant> entry = snapshot.get(i);
                map.remove(entry.getKey(), entry.getValue());
            }
        }
    }
}
