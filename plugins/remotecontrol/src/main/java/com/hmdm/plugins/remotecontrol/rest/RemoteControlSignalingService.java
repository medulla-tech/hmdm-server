/*
 * SPDX-FileCopyrightText: 2024-2026 Medulla / Natsu, http://www.medulla-tech.io
 * SPDX-License-Identifier: GPL-3.0-or-later
*/

package com.hmdm.plugins.remotecontrol.rest;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.hmdm.plugins.remotecontrol.transport.MqttRemoteControlTransport;
import com.hmdm.plugins.remotecontrol.transport.PollingRemoteControlTransport;
import com.hmdm.plugins.remotecontrol.transport.RemoteControlTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.websocket.Session;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Singleton
public class RemoteControlSignalingService {

    private static final Logger logger = LoggerFactory.getLogger(RemoteControlSignalingService.class);

    private static final String PUSH_OPTIONS_MQTT_WORKER = "mqttWorker";
    private static final String PUSH_OPTIONS_MQTT_ALARM = "mqttAlarm";

    private static volatile RemoteControlSignalingService INSTANCE;

    private final RemoteControlTransport mqttTransport;
    private final RemoteControlTransport pollingTransport;

    private final ConcurrentHashMap<Integer, Session> webSocketSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, ActiveSession> activeSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> sessionByDevice = new ConcurrentHashMap<>();

    private static final class ActiveSession {
        private final RemoteControlTransport.Target target;
        private final RemoteControlTransport transport;

        ActiveSession(RemoteControlTransport.Target target, RemoteControlTransport transport) {
            this.target = target;
            this.transport = transport;
        }
    }

    @Inject
    public RemoteControlSignalingService(MqttRemoteControlTransport mqttTransport,
                                         PollingRemoteControlTransport pollingTransport) {
        this.mqttTransport = mqttTransport;
        this.pollingTransport = pollingTransport;
        INSTANCE = this;
    }

    public static RemoteControlSignalingService getInstance() {
        return INSTANCE;
    }

    /**
     * @param pushOptions the device configuration's push option: MQTT devices use MQTT, all others use HTTP polling
     */
    public void startSignaling(int sessionId, int deviceId, String deviceNumber, String mqttTopic, String pushOptions) {
        Integer previousSessionId = sessionByDevice.get(deviceNumber);
        if (previousSessionId != null && previousSessionId != sessionId) {
            stopSignaling(previousSessionId);
        }

        RemoteControlTransport.Target target = new RemoteControlTransport.Target(deviceId, deviceNumber, mqttTopic);
        RemoteControlTransport transport = transportFor(pushOptions);
        activeSessions.put(sessionId, new ActiveSession(target, transport));
        sessionByDevice.put(deviceNumber, sessionId);
        transport.open(target, payload -> forwardToWebSocket(sessionId, payload));
    }

    public void stopSignaling(int sessionId) {
        ActiveSession active = activeSessions.remove(sessionId);
        if (active != null) {
            sessionByDevice.remove(active.target.getDeviceNumber(), sessionId);
            // Tell the device to stop the RC session
            active.transport.send(active.target, "rcStop", "{}");
            active.transport.close(active.target);
        }
        Session ws = webSocketSessions.remove(sessionId);
        if (ws != null && ws.isOpen()) {
            try {
                ws.close();
            } catch (Exception e) {
                logger.error("Error closing WebSocket for session {}", sessionId, e);
            }
        }
    }

    public void registerWebSocket(int sessionId, Session ws) {
        webSocketSessions.put(sessionId, ws);
    }

    public void unregisterWebSocket(int sessionId) {
        webSocketSessions.remove(sessionId);
    }

    public void sendToDevice(int sessionId, String message) {
        ActiveSession active = activeSessions.get(sessionId);
        if (active == null) return;
        if (!active.transport.send(active.target, "rcSignal", message)) {
            logger.warn("Could not send rcSignal for session {} to device {}", sessionId, active.target.getDeviceNumber());
        }
    }

    /**
     * Forwards a signal posted by a polling device to the browser of its active session.
     *
     * @return false if the device has no active session or its browser is not connected
     */
    public boolean handleDeviceSignal(String deviceNumber, String payload) {
        Integer sessionId = sessionByDevice.get(deviceNumber);
        return sessionId != null && forwardToWebSocket(sessionId, payload);
    }

    /**
     * @param stunUrls comma-separated STUN servers in order of preference
     */
    public void sendStartCommand(int sessionId, String stunUrls, String turnUrl, String turnUsername, String turnPassword) {
        ActiveSession active = activeSessions.get(sessionId);
        if (active == null) {
            logger.warn("No active signaling for session {}, rcStartSession not sent", sessionId);
            return;
        }
        List<String> stunList = splitUrls(stunUrls);
        String payload = "{\"sessionId\":" + sessionId
                + ",\"stunUrl\":\"" + escapeJson(stunList.isEmpty() ? "" : stunList.get(0)) + "\""
                + ",\"stunUrls\":" + toJsonArray(stunList)
                + ",\"turnUrl\":\"" + escapeJson(turnUrl) + "\""
                + ",\"turnUsername\":\"" + escapeJson(turnUsername) + "\""
                + ",\"turnPassword\":\"" + escapeJson(turnPassword) + "\""
                + "}";
        logger.info("Sending rcStartSession to device {}, sessionId={}", active.target.getDeviceNumber(), sessionId);
        if (!active.transport.send(active.target, "rcStartSession", payload)) {
            logger.warn("rcStartSession for session {} was not sent to device {}", sessionId, active.target.getDeviceNumber());
        }
    }

    private RemoteControlTransport transportFor(String pushOptions) {
        if (PUSH_OPTIONS_MQTT_WORKER.equals(pushOptions) || PUSH_OPTIONS_MQTT_ALARM.equals(pushOptions)) {
            return mqttTransport;
        }
        return pollingTransport;
    }

    private boolean forwardToWebSocket(int sessionId, String payload) {
        Session ws = webSocketSessions.get(sessionId);
        if (ws == null || !ws.isOpen()) {
            return false;
        }
        try {
            synchronized (ws) {
                ws.getBasicRemote().sendText(payload);
            }
            return true;
        } catch (Exception e) {
            logger.error("Failed to forward device signal to WebSocket for session {}", sessionId, e);
            return false;
        }
    }

    private static List<String> splitUrls(String value) {
        if (value == null) return Collections.emptyList();
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

    private String toJsonArray(List<String> values) {
        return values.stream()
                .map(v -> "\"" + escapeJson(v) + "\"")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private String escapeJson(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
