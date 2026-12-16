/*
 * SPDX-FileCopyrightText: 2024-2026 Medulla / Natsu, http://www.medulla-tech.io
 * SPDX-License-Identifier: GPL-3.0-or-later
*/

package com.hmdm.plugins.remotecontrol.transport;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.hmdm.notification.PushSenderMqtt;

import java.util.function.Consumer;

@Singleton
public class MqttRemoteControlTransport implements RemoteControlTransport {

    private final PushSenderMqtt pushSenderMqtt;

    @Inject
    public MqttRemoteControlTransport(PushSenderMqtt pushSenderMqtt) {
        this.pushSenderMqtt = pushSenderMqtt;
    }

    @Override
    public void open(Target target, Consumer<String> onDeviceMessage) {
        pushSenderMqtt.subscribe(inboundTopic(target), (topic, payload) -> onDeviceMessage.accept(payload));
    }

    @Override
    public void close(Target target) {
        pushSenderMqtt.unsubscribe(inboundTopic(target));
    }

    @Override
    public boolean send(Target target, String messageType, String payloadJson) {
        if (!pushSenderMqtt.isConnected()) {
            return false;
        }
        String topic = target.getMqttTopic() != null ? target.getMqttTopic() : target.getDeviceNumber();
        pushSenderMqtt.publishRaw(topic, "{\"messageType\": \"" + messageType + "\", \"payload\": " + payloadJson + "}");
        return true;
    }

    private static String inboundTopic(Target target) {
        return "rc/toServer/" + target.getDeviceNumber();
    }
}
