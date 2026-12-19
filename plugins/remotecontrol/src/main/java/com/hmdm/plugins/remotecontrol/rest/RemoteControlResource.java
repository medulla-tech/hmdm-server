/*
 * SPDX-FileCopyrightText: 2024-2026 Medulla / Natsu, http://www.medulla-tech.io
 * SPDX-License-Identifier: GPL-3.0-or-later
*/

package com.hmdm.plugins.remotecontrol.rest;

import com.hmdm.persistence.UnsecureDAO;
import com.hmdm.persistence.domain.Configuration;
import com.hmdm.persistence.domain.Device;
import com.hmdm.plugins.remotecontrol.persistence.domain.RemoteControlSession;
import com.hmdm.plugins.remotecontrol.persistence.domain.RemoteControlSettings;
import com.hmdm.plugins.remotecontrol.persistence.mapper.RemoteControlMapper;
import com.hmdm.rest.json.Response;
import com.hmdm.security.SecurityContext;
import com.hmdm.util.CryptoUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.net.URLDecoder;
import java.util.UUID;

@Singleton
@Path("/plugins/remotecontrol")
public class RemoteControlResource {

    private static final Logger logger = LoggerFactory.getLogger(RemoteControlResource.class);

    private static final String HEADER_SIGNATURE = "X-Request-Signature";

    private final RemoteControlMapper mapper;
    private final UnsecureDAO unsecureDAO;
    private final RemoteControlSignalingService signalingService;
    private final boolean secureEnrollment;
    private final String hashSecret;

    @Inject
    public RemoteControlResource(RemoteControlMapper mapper,
                                 UnsecureDAO unsecureDAO,
                                 RemoteControlSignalingService signalingService,
                                 @Named("secure.enrollment") boolean secureEnrollment,
                                 @Named("hash.secret") String hashSecret) {
        this.mapper = mapper;
        this.unsecureDAO = unsecureDAO;
        this.signalingService = signalingService;
        this.secureEnrollment = secureEnrollment;
        this.hashSecret = hashSecret;
    }

    @POST
    @Path("/private/sessions/{deviceNumber}/start")
    @Produces(MediaType.APPLICATION_JSON)
    public Response startSession(@PathParam("deviceNumber") String deviceNumber) {
        try {
            return SecurityContext.get().getCurrentUser().map(user -> {
                Device device = unsecureDAO.getDeviceByNumber(deviceNumber);
                if (device == null) {
                    return Response.ERROR("Device not found: " + deviceNumber);
                }

                RemoteControlSession existing = mapper.findActiveSessionByDevice(deviceNumber);
                if (existing != null) {
                    // Always stop existing session and start a new one
                    mapper.updateSessionStatus(existing.getId(), RemoteControlSession.STATUS_ENDED, System.currentTimeMillis());
                    signalingService.stopSignaling(existing.getId());
                    logger.info("Stopped existing remote control session {} for device {} to start a new one", existing.getId(), deviceNumber);
                }

                RemoteControlSettings settings = mapper.findSettings(user.getCustomerId());
                if (settings == null) {
                    settings = new RemoteControlSettings();
                    settings.setStunUrl(RemoteControlSettings.DEFAULT_STUN_URL);
                    settings.setTurnUrl("");
                    settings.setTurnUsername("");
                    settings.setTurnPassword("");
                }

                RemoteControlSession session = new RemoteControlSession();
                session.setCustomerId(user.getCustomerId());
                session.setDeviceId(device.getId());
                session.setDeviceNumber(deviceNumber);
                session.setAdminUserId(user.getId());
                session.setStatus(RemoteControlSession.STATUS_PENDING);
                session.setToken(UUID.randomUUID().toString().replace("-", ""));
                session.setStartTs(System.currentTimeMillis());
                mapper.insertSession(session);

                // Use oldNumber for MQTT topic if available (device subscribes to oldNumber)
                String mqttTopic = device.getOldNumber() != null ? device.getOldNumber() : deviceNumber;
                signalingService.startSignaling(session.getId(), device.getId(), deviceNumber, mqttTopic, getPushOptions(device));
                signalingService.sendStartCommand(session.getId(),
                        settings.getStunUrl(), settings.getTurnUrl(),
                        settings.getTurnUsername(), settings.getTurnPassword());

                return Response.OK(session);
            }).orElse(Response.PERMISSION_DENIED());
        } catch (Exception e) {
            logger.error("Failed to start remote control session for device {}", deviceNumber, e);
            return Response.INTERNAL_ERROR();
        }
    }

    @POST
    @Path("/private/sessions/{sessionId}/stop")
    @Produces(MediaType.APPLICATION_JSON)
    public Response stopSession(@PathParam("sessionId") int sessionId) {
        try {
            return SecurityContext.get().getCurrentUser().map(user -> {
                RemoteControlSession session = mapper.findSessionById(sessionId, user.getCustomerId());
                if (session == null) {
                    return Response.ERROR("Session not found");
                }
                if (RemoteControlSession.STATUS_ENDED.equals(session.getStatus())
                        || RemoteControlSession.STATUS_ERROR.equals(session.getStatus())) {
                    return Response.ERROR("Session already ended");
                }
                mapper.updateSessionStatus(sessionId, RemoteControlSession.STATUS_ENDED, System.currentTimeMillis());
                signalingService.stopSignaling(sessionId);
                return Response.OK();
            }).orElse(Response.PERMISSION_DENIED());
        } catch (Exception e) {
            logger.error("Failed to stop remote control session {}", sessionId, e);
            return Response.INTERNAL_ERROR();
        }
    }

    @GET
    @Path("/private/sessions/{sessionId}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getSession(@PathParam("sessionId") int sessionId) {
        try {
            return SecurityContext.get().getCurrentUser().map(user -> {
                RemoteControlSession session = mapper.findSessionById(sessionId, user.getCustomerId());
                if (session == null) {
                    return Response.ERROR("Session not found");
                }
                return Response.OK(session);
            }).orElse(Response.PERMISSION_DENIED());
        } catch (Exception e) {
            logger.error("Failed to get remote control session {}", sessionId, e);
            return Response.INTERNAL_ERROR();
        }
    }

    /**
     * Receives an RC signal (SDP answer, ICE candidate) from a device that polls instead of using MQTT.
     * The body is the raw device JSON, forwarded unchanged to the browser of the active session.
     */
    @POST
    @Path("/public/sessions/{deviceNumber}/signal")
    public jakarta.ws.rs.core.Response postDeviceSignal(@PathParam("deviceNumber") String deviceNumber,
                                                      @Context HttpServletRequest request,
                                                      String body) {
        if (!isSignatureValid(request)) {
            return jakarta.ws.rs.core.Response.status(jakarta.ws.rs.core.Response.Status.FORBIDDEN).build();
        }
        if (body == null || body.trim().isEmpty()) {
            return jakarta.ws.rs.core.Response.status(jakarta.ws.rs.core.Response.Status.BAD_REQUEST).build();
        }
        if (!signalingService.handleDeviceSignal(deviceNumber, body)) {
            return jakarta.ws.rs.core.Response.status(jakarta.ws.rs.core.Response.Status.NOT_FOUND).build();
        }
        return jakarta.ws.rs.core.Response.ok().build();
    }

    private boolean isSignatureValid(HttpServletRequest request) {
        if (!secureEnrollment) {
            return true;
        }
        try {
            String path = URLDecoder.decode(request.getRequestURI(), "UTF8");
            String signature = request.getHeader(HEADER_SIGNATURE);
            return signature != null && signature.equalsIgnoreCase(CryptoUtil.getSHA1String(hashSecret + path));
        } catch (Exception e) {
            logger.error("Failed to verify signal request signature", e);
            return false;
        }
    }

    private String getPushOptions(Device device) {
        Integer configurationId = device.getConfigurationId();
        if (configurationId == null) {
            return null;
        }
        Configuration configuration = unsecureDAO.getConfigurationById(configurationId);
        return configuration != null ? configuration.getPushOptions() : null;
    }
}
