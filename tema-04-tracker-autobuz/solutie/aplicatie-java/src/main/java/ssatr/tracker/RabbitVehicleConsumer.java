package ssatr.tracker;

import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Consumă pozițiile vehiculelor din exchange-ul fanout RabbitMQ "cluj.vehicles"
 * folosind o coadă temporară proprie (nu coada comună ctp.cluj.vehicles).
 */
public class RabbitVehicleConsumer implements Closeable {

    private static final String EXCHANGE_NAME = "cluj.vehicles";

    private final Connection connection;
    private final Channel channel;
    private final Gson gson = new Gson();

    public RabbitVehicleConsumer(Config cfg, Consumer<VehicleMessage> onVehicle)
            throws IOException, TimeoutException {

        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(cfg.rabbitHost);
        factory.setPort(cfg.rabbitPort);
        factory.setUsername(cfg.rabbitUser);
        factory.setPassword(cfg.rabbitPass);
        factory.setAutomaticRecoveryEnabled(true);

        this.connection = factory.newConnection();
        this.channel = connection.createChannel();

        // Exchange fanout nedurabil, exact cum este declarat pe serverul cursului
        channel.exchangeDeclare(EXCHANGE_NAME, "fanout");
        String queueName = channel.queueDeclare().getQueue();
        channel.queueBind(queueName, EXCHANGE_NAME, "");

        System.out.println("[RabbitMQ] Conectat la " + cfg.rabbitHost + ":" + cfg.rabbitPort
                + ", coadă proprie legată de " + EXCHANGE_NAME);

        channel.basicConsume(queueName, true, (tag, delivery) -> {
            String json = new String(delivery.getBody(), StandardCharsets.UTF_8);
            try {
                VehicleMessage v = gson.fromJson(json, VehicleMessage.class);
                if (v != null && v.id != null && v.lat != null && v.lon != null) {
                    v.receivedAtMs = System.currentTimeMillis();
                    onVehicle.accept(v);
                }
            } catch (Exception ignored) {
                // Ignorăm eventuale mesaje incomplete/invalide din fluxul live
            }
        }, tag -> { });
    }

    @Override
    public void close() {
        try {
            if (channel != null && channel.isOpen()) channel.close();
        } catch (Exception ignored) { }
        try {
            if (connection != null && connection.isOpen()) connection.close();
        } catch (Exception ignored) { }
    }

    public static class VehicleMessage {
        public Integer id;
        public String label;
        @SerializedName("route_id")
        public Integer routeId;
        @SerializedName("trip_id")
        public String tripId;
        public String line;
        public String headsign;
        public Double lat;
        public Double lon;
        public Double speed;
        public Integer age;
        public String timestamp;

        public transient long receivedAtMs;
    }
}