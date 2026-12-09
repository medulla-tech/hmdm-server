/*
 * SPDX-FileCopyrightText: 2024-2026 Medulla / Natsu, http://www.medulla-tech.io
 * SPDX-License-Identifier: GPL-3.0-or-later
*/

package com.hmdm.plugins.remotecontrol.transport;

import java.util.function.Consumer;

/**
 * Carries remote control messages between the server and one device.
 */
public interface RemoteControlTransport {

    class Target {
        private final int deviceId;
        private final String deviceNumber;
        private final String mqttTopic;

        public Target(int deviceId, String deviceNumber, String mqttTopic) {
            this.deviceId = deviceId;
            this.deviceNumber = deviceNumber;
            this.mqttTopic = mqttTopic;
        }

        public int getDeviceId() {
            return deviceId;
        }

        public String getDeviceNumber() {
            return deviceNumber;
        }

        public String getMqttTopic() {
            return mqttTopic;
        }
    }

    void open(Target target, Consumer<String> onDeviceMessage);

    void close(Target target);

    /**
     * @return false if the message could not be handed to the transport
     */
    boolean send(Target target, String messageType, String payloadJson);
}
