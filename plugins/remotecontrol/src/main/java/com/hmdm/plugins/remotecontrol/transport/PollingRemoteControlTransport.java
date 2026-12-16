/*
 * SPDX-FileCopyrightText: 2024-2026 Medulla / Natsu, http://www.medulla-tech.io
 * SPDX-License-Identifier: GPL-3.0-or-later
*/

package com.hmdm.plugins.remotecontrol.transport;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.hmdm.notification.PushSenderPolling;
import com.hmdm.notification.persistence.domain.PushMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * Sends remote control messages through the HTTP long polling channel.
 * A device answers its poll, then polls again, so a message is retried briefly until a poll is waiting.
 * Messages are delivered one at a time in order, on a single background thread.
 * Device signals come back over HTTP POST and are forwarded by RemoteControlResource, so open and close do nothing here.
 */
@Singleton
public class PollingRemoteControlTransport implements RemoteControlTransport {

    private static final Logger logger = LoggerFactory.getLogger(PollingRemoteControlTransport.class);

    private static final long DELIVERY_TIMEOUT_MS = 20000;
    private static final long RETRY_INTERVAL_MS = 100;

    private final PushSenderPolling pushSenderPolling;
    private final ExecutorService deliveryExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "rc-polling-delivery");
        thread.setDaemon(true);
        return thread;
    });

    @Inject
    public PollingRemoteControlTransport(PushSenderPolling pushSenderPolling) {
        this.pushSenderPolling = pushSenderPolling;
    }

    @Override
    public void open(Target target, Consumer<String> onDeviceMessage) {
    }

    @Override
    public void close(Target target) {
    }

    @Override
    public boolean send(Target target, String messageType, String payloadJson) {
        PushMessage message = new PushMessage(messageType, payloadJson, target.getDeviceId());
        try {
            deliveryExecutor.execute(() -> deliver(message));
            return true;
        } catch (RejectedExecutionException e) {
            logger.error("Cannot queue {} for device {}", messageType, target.getDeviceNumber(), e);
            return false;
        }
    }

    private void deliver(PushMessage message) {
        long deadline = System.currentTimeMillis() + DELIVERY_TIMEOUT_MS;
        while (!pushSenderPolling.sendRealtime(message)) {
            if (System.currentTimeMillis() >= deadline) {
                logger.warn("Device {} did not poll within {} ms, dropped {}",
                        message.getDeviceId(), DELIVERY_TIMEOUT_MS, message.getMessageType());
                return;
            }
            try {
                Thread.sleep(RETRY_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
