/*
 * SPDX-FileCopyrightText: 2024-2026 Medulla / Natsu, http://www.medulla-tech.io
 * SPDX-License-Identifier: GPL-3.0-or-later
*/

package com.hmdm.notification;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.hmdm.notification.persistence.NotificationDAO;
import com.hmdm.notification.persistence.domain.PushMessage;

import jakarta.servlet.AsyncContext;
import java.util.*;

@Singleton
public class PushSenderPolling implements PushSender {
    private final NotificationDAO notificationDAO;
    private final Map<Integer, DeviceEntry> deviceIdMap = new HashMap<>();
    private final Map<AsyncContext, DeviceEntry> deviceContextMap = new HashMap<>();

    @Inject
    public PushSenderPolling(NotificationDAO notificationDAO) {
        this.notificationDAO = notificationDAO;
    }

    @Override
    public void init() {
        // Do nothing here
    }

    @Override
    public int send(PushMessage message) {
        DeviceEntry deviceEntry = deviceIdMap.get(message.getDeviceId());
        if (deviceEntry == null) {
            // Device is offline,
            return notificationDAO.send(message);
        }
        List<PushMessage> toDeliver = new ArrayList<>(notificationDAO.getPendingMessagesForDelivery(message.getDeviceId()));
        toDeliver.add(message);
        if (!attach(deviceEntry, toDeliver)) {
            storeAll(toDeliver);
        }
        return 0;
    }

    /**
     * Delivers a message only to a device that is waiting in a long poll right now.
     * Unlike {@link #send(PushMessage)}, nothing is stored for offline devices.
     *
     * @return true if the message was handed to a waiting device
     */
    public boolean sendRealtime(PushMessage message) {
        DeviceEntry deviceEntry = deviceIdMap.get(message.getDeviceId());
        return deviceEntry != null && attach(deviceEntry, Collections.singletonList(message));
    }

    public void sendPending(int deviceId, List<PushMessage> messages) {
        DeviceEntry deviceEntry = deviceIdMap.get(deviceId);
        if (deviceEntry == null) {
            // We shouldn't be here as this method is called from LongPollingServlet when a device is online
            return;
        }
        if (!attach(deviceEntry, messages)) {
            storeAll(messages);
        }
    }

    /**
     * Hands messages to a device's waiting poll.
     *
     * @return false if that poll has already been answered; nothing is attached then
     */
    private boolean attach(DeviceEntry deviceEntry, List<PushMessage> messages) {
        synchronized (deviceEntry.messages) {
            if (deviceEntry.answered) {
                return false;
            }
            deviceEntry.messages.addAll(messages);
        }
        answer(deviceEntry);
        return true;
    }

    // Completes the poll only once, so a message and a timeout cannot both complete it
    private void answer(DeviceEntry deviceEntry) {
        synchronized (deviceEntry.messages) {
            if (deviceEntry.answered) {
                return;
            }
            deviceEntry.answered = true;
        }
        deviceEntry.context.complete();
    }

    // Messages that missed a poll are kept in the database until the device polls again
    private void storeAll(List<PushMessage> messages) {
        for (PushMessage message : messages) {
            notificationDAO.send(message);
        }
    }

    /**
     * Completes a poll whose timeout expired, using the same guard as message delivery.
     * A missing entry means the poll already finished, so there is nothing to complete.
     */
    public void completeOnTimeout(AsyncContext asyncContext) {
        DeviceEntry deviceEntry = deviceContextMap.get(asyncContext);
        if (deviceEntry != null) {
            answer(deviceEntry);
        }
    }

    public List<PushMessage> getPendingMessages(AsyncContext asyncContext) {
        DeviceEntry deviceEntry = deviceContextMap.get(asyncContext);
        List<PushMessage> result = new LinkedList<>();
        if (deviceEntry != null) {
            synchronized (deviceEntry.messages) {
                result.addAll(deviceEntry.messages);
                deviceEntry.messages.clear();
            }
        }
        return result;
    }

    public void register(Integer deviceId, AsyncContext asyncContext) {
        DeviceEntry deviceEntry = new DeviceEntry(deviceId, asyncContext);
        deviceIdMap.put(deviceId, deviceEntry);
        deviceContextMap.put(asyncContext, deviceEntry);
    }

    public void unregister(AsyncContext asyncContext) {
        DeviceEntry deviceEntry = deviceContextMap.get(asyncContext);
        if (deviceEntry != null) {
            // Remove only this entry: the device may already have started a newer poll
            deviceIdMap.remove(deviceEntry.deviceId, deviceEntry);
            deviceContextMap.remove(asyncContext);
        }
    }

    public class DeviceEntry {
        public Integer deviceId;
        public AsyncContext context;
        public final List<PushMessage> messages = new LinkedList<>();
        // Guarded by messages: once set, the poll response is being sent and nothing more is attached
        private boolean answered = false;

        public DeviceEntry(Integer deviceId, AsyncContext context) {
            this.deviceId = deviceId;
            this.context = context;
        }
    }
}
