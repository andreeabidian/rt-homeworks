package ssatr.tracker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public class Config {

    public final String ctpBaseUrl;
    public final String ctpApiKey;
    public final String rabbitHost;
    public final int rabbitPort;
    public final String rabbitUser;
    public final String rabbitPass;
    public final String mqttBroker;
    public final String student;
    public final String deviceId;

    private Config(Map<String, String> envFile) {
        this.ctpBaseUrl = get(envFile, "CTP_BASE_URL", "https://control.aut.utcluj.ro/publictransport");
        this.ctpApiKey  = require(envFile, "CTP_API_KEY");
        this.rabbitHost = get(envFile, "RABBIT_HOST", "control.aut.utcluj.ro");
        this.rabbitPort = Integer.parseInt(get(envFile, "RABBIT_PORT", "11156"));
        this.rabbitUser = require(envFile, "RABBIT_USER");
        this.rabbitPass = require(envFile, "RABBIT_PASS");
        this.mqttBroker = get(envFile, "MQTT_BROKER", "tcp://control.aut.utcluj.ro:11188");
        this.student    = get(envFile, "STUDENT", "andreea-bidian");
        this.deviceId   = get(envFile, "DEVICE_ID", "esp32-c897b8");
    }

    public static Config load() {
        Map<String, String> envFile = new HashMap<>();
        Path path = Path.of(".env");
        if (Files.exists(path)) {
            try {
                for (String raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                    String line = raw.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int idx = line.indexOf('=');
                    if (idx > 0) {
                        String key = line.substring(0, idx).trim();
                        String val = line.substring(idx + 1).trim();
                        if ((val.startsWith("\"") && val.endsWith("\""))
                                || (val.startsWith("'") && val.endsWith("'"))) {
                            val = val.substring(1, val.length() - 1);
                        }
                        envFile.put(key, val);
                    }
                }
            } catch (IOException e) {
                System.err.println("Avertisment: nu am putut citi .env: " + e.getMessage());
            }
        }
        return new Config(envFile);
    }

    private static String get(Map<String, String> envFile, String key, String fallback) {
        String fromEnv = System.getenv(key);
        if (fromEnv != null && !fromEnv.isBlank()) return fromEnv.trim();
        String fromFile = envFile.get(key);
        if (fromFile != null && !fromFile.isBlank()) return fromFile.trim();
        return fallback;
    }

    private static String require(Map<String, String> envFile, String key) {
        String val = get(envFile, key, "");
        if (val.isEmpty() || val.startsWith("PUNE_AICI_")) {
            throw new IllegalStateException(
                    "Lipsește setarea obligatorie " + key + ". Creează fișierul .env (copiat din .env.example) sau setează variabila de mediu.");
        }
        return val;
    }

    /** Topic-ul pe care placa ESP32 primește actualizări / comenzi. */
    public String commandTopic() {
        return "ssatr/" + student + "/devices/" + deviceId + "/commands";
    }

    /** Topic-ul pe care placa ESP32 publică confirmările butonului BOOT. */
    public String eventsTopic() {
        return "ssatr/" + student + "/devices/" + deviceId + "/events";
    }
}