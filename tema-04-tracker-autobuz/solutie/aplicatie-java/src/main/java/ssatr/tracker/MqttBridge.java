package ssatr.tracker;

import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.io.Closeable;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;

/**
 * Puntea MQTT dintre aplicația Java și placa ESP32-C3.
 */
public class MqttBridge implements Closeable {

    private final MqttClient client;

    public MqttBridge(Config cfg, BlockingQueue<String> eventsInbox) throws MqttException {
        String clientId = cfg.student + "-tracker-" + System.currentTimeMillis();
        this.client = new MqttClient(cfg.mqttBroker, clientId, new MemoryPersistence());

        MqttConnectOptions options = new MqttConnectOptions();
        options.setCleanSession(true);
        options.setAutomaticReconnect(true);
        client.connect(options);

        String eventsTopic = cfg.eventsTopic();
        client.subscribe(eventsTopic, 1, (topic, msg) ->
                eventsInbox.offer(new String(msg.getPayload(), StandardCharsets.UTF_8)));

        System.out.println("[MQTT] Conectat la " + cfg.mqttBroker + ", abonat la " + eventsTopic);
    }

    public void publish(String topic, String payload) {
        try {
            MqttMessage msg = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
            msg.setQos(1);
            client.publish(topic, msg);
        } catch (MqttException e) {
            System.err.println("[MQTT] Eroare la publicare: " + e.getMessage());
        }
    }

    @Override
    public void close() {
        try {
            if (client.isConnected()) client.disconnect();
            client.close();
        } catch (Exception ignored) { }
    }
}