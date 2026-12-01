package ssatr.tracker;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Aplicația principală Java pentru Tema 04 – Tracker personal de autobuz.
 */
public class BusTrackerApp {

    private static final double DIST_NEAR_M = 400.0;         // <= 400 m: pleacă spre stație
    private static final double DIST_APPROACHING_M = 1500.0; // <= 1500 m: pregătește-te
    private static final long VEHICLE_STALE_MS = 120_000L;   // 2 min fără actualizare => inactiv
    private static final int MAX_REPORTED_AGE_S = 180;

    private final Config cfg;
    private final CtpApiClient api;
    private final MqttBridge mqtt;
    private final Map<Integer, RabbitVehicleConsumer.VehicleMessage> vehicles = new ConcurrentHashMap<>();

    // Selecția curentă a utilizatorului
    private volatile CtpApiClient.LineSummary selectedLine;
    private volatile CtpApiClient.DirectionDetails selectedDirection;
    private volatile CtpApiClient.StopInfo selectedStop;

    private volatile boolean boarded = false;
    private volatile String lastSentPayload = "";
    private volatile String lastStatusLine = "Se așteaptă date din RabbitMQ...";

    public BusTrackerApp(Config cfg, CtpApiClient api, MqttBridge mqtt) {
        this.cfg = cfg;
        this.api = api;
        this.mqtt = mqtt;
    }

    public static void main(String[] args) throws Exception {
        Config cfg = Config.load();
        CtpApiClient api = new CtpApiClient(cfg.ctpBaseUrl, cfg.ctpApiKey);
        BlockingQueue<String> eventsInbox = new LinkedBlockingQueue<>();

        System.out.println("=== Tema 04: Tracker personal de autobuz (CTP Cluj) ===");
        System.out.println("Student: " + cfg.student + " | ESP32: " + cfg.deviceId);

        List<CtpApiClient.LineSummary> allLines = api.getLines();
        allLines.sort(Comparator.comparing(l -> l.line == null ? "" : l.line));
        System.out.println("[REST] Încărcate " + allLines.size() + " linii CTP Cluj.");

        try (MqttBridge mqtt = new MqttBridge(cfg, eventsInbox)) {
            BusTrackerApp app = new BusTrackerApp(cfg, api, mqtt);

            try (RabbitVehicleConsumer rabbit = new RabbitVehicleConsumer(cfg, app::onVehicleUpdate)) {
                // Thread dedicat evenimentelor primite de la ESP32 (buton BOOT)
                Thread eventThread = new Thread(() -> app.processEspEvents(eventsInbox), "esp-events");
                eventThread.setDaemon(true);
                eventThread.start();

                // Evaluare periodică la fiecare 5 secunde (actualizează ESP32 și expiră vehicule vechi)
                ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
                scheduler.scheduleAtFixedRate(app::evaluateAndPublish, 2, 5, TimeUnit.SECONDS);

                try {
                    app.runConsole(allLines);
                } finally {
                    scheduler.shutdownNow();
                }
            }
        }
        System.out.println("Aplicație oprită curat.");
    }

    private void onVehicleUpdate(RabbitVehicleConsumer.VehicleMessage v) {
        vehicles.put(v.id, v);
    }

    private void processEspEvents(BlockingQueue<String> inbox) {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                String msg = inbox.take();
                String[] parts = msg.split(";");
                String event = parts.length >= 3 ? parts[2] : msg;

                if ("BOARDED".equalsIgnoreCase(event)) {
                    boarded = true;
                    String lineName = selectedLine != null ? selectedLine.line : "-";
                    System.out.printf("%n[ESP32 - BOOT] Confirmare primită! Ai urcat în autobuzul %s.%n"
                                    + "Urmărirea a fost pusă pe pauză. Tastează 'resume' sau apasă din nou BOOT pentru reluare.%n> ",
                            lineName);
                } else if ("RESUME".equalsIgnoreCase(event)) {
                    boarded = false;
                    lastSentPayload = "";
                    System.out.printf("%n[ESP32 - BOOT] Urmărirea a fost reluată de pe placă.%n> ");
                    evaluateAndPublish();
                } else {
                    System.out.printf("%n[ESP32] Eveniment: %s%n> ", msg);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private void evaluateAndPublish() {
        CtpApiClient.LineSummary line = selectedLine;
        CtpApiClient.DirectionDetails dir = selectedDirection;
        CtpApiClient.StopInfo stop = selectedStop;
        if (line == null || dir == null || stop == null) {
            return;
        }
        if (boarded) {
            return;
        }

        long now = System.currentTimeMillis();
        RabbitVehicleConsumer.VehicleMessage bestExactTrip = null;
        double bestExactDist = Double.MAX_VALUE;

        RabbitVehicleConsumer.VehicleMessage bestUnknownTrip = null;
        double bestUnknownDist = Double.MAX_VALUE;

        for (RabbitVehicleConsumer.VehicleMessage v : vehicles.values()) {
            if (now - v.receivedAtMs > VEHICLE_STALE_MS) continue;
            if (v.age != null && v.age > MAX_REPORTED_AGE_S) continue;
            if (v.routeId == null || v.routeId != line.routeId) continue;

            double dist = haversineMeters(v.lat, v.lon, stop.lat, stop.lon);
            if (v.tripId != null && !v.tripId.isBlank()) {
                if (v.tripId.equals(dir.tripId) && dist < bestExactDist) {
                    bestExactDist = dist;
                    bestExactTrip = v;
                }
            } else if (dist < bestUnknownDist) {
                // Fallback pentru vehicule reale fără trip_id raportat
                bestUnknownDist = dist;
                bestUnknownTrip = v;
            }
        }

        RabbitVehicleConsumer.VehicleMessage closest = bestExactTrip != null ? bestExactTrip : bestUnknownTrip;
        double distM = bestExactTrip != null ? bestExactDist : bestUnknownDist;

        String zone;
        int distInt;
        String busLabel;

        if (closest == null) {
            zone = "NONE";
            distInt = -1;
            busLabel = "-";
            lastStatusLine = String.format("Linia %s -> stația '%s': niciun vehicul activ detectat încă.",
                    line.line, stop.name);
        } else {
            distInt = (int) Math.round(distM);
            busLabel = closest.label != null ? closest.label : String.valueOf(closest.id);
            if (distM <= DIST_NEAR_M) {
                zone = "NEAR";
            } else if (distM <= DIST_APPROACHING_M) {
                zone = "APPROACHING";
            } else {
                zone = "FAR";
            }
            lastStatusLine = String.format(
                    "Linia %s (vehicul #%s) -> stația '%s': %d m | Zonă: %s | Viteză: %s km/h",
                    line.line, busLabel, stop.name, distInt, zone,
                    closest.speed != null ? String.format("%.0f", closest.speed) : "?");
        }

        String safeLine = sanitize(line.line);
        String payload = String.format("UPDATE;%s;%d;%s", zone, distInt, safeLine);

        // Publicăm periodic ca placa să nu expire (watchdog 90 s)
        mqtt.publish(cfg.commandTopic(), payload);

        if (!payload.equals(lastSentPayload)) {
            lastSentPayload = payload;
            System.out.printf("%n[TRACKER] %s%n> ", lastStatusLine);
        }
    }

    private void runConsole(List<CtpApiClient.LineSummary> allLines) throws Exception {
        Scanner sc = new Scanner(System.in);
        selectLineAndStop(sc, allLines);

        System.out.println("\nComenzi disponibile: status | change | resume | exit");
        while (true) {
            System.out.print("> ");
            if (!sc.hasNextLine()) break;
            String cmd = sc.nextLine().trim().toLowerCase();

            switch (cmd) {
                case "":
                    break;
                case "status":
                    System.out.println((boarded ? "[URCAT ÎN AUTOBUZ] " : "") + lastStatusLine);
                    break;
                case "change":
                    boarded = false;
                    lastSentPayload = "";
                    mqtt.publish(cfg.commandTopic(), "RESET");
                    selectLineAndStop(sc, allLines);
                    break;
                case "resume":
                    boarded = false;
                    lastSentPayload = "";
                    mqtt.publish(cfg.commandTopic(), "RESET");
                    System.out.println("Urmărirea a fost reluată.");
                    evaluateAndPublish();
                    break;
                case "exit":
                    mqtt.publish(cfg.commandTopic(), "RESET");
                    return;
                default:
                    System.out.println("Comandă necunoscută. Folosește: status | change | resume | exit");
            }
        }
    }

    private void selectLineAndStop(Scanner sc, List<CtpApiClient.LineSummary> allLines) throws Exception {
        // 1. Alegere linie
        CtpApiClient.LineSummary chosenLine = null;
        while (chosenLine == null) {
            System.out.print("\nIntrodu numărul liniei dorite (ex: 24B, 35, 6, 30) sau 'list' pentru toate: ");
            String input = sc.nextLine().trim();
            if ("list".equalsIgnoreCase(input)) {
                for (CtpApiClient.LineSummary l : allLines) {
                    System.out.printf("  %-5s (%-10s) - %s [route_id=%d]%n", l.line, l.type, l.name, l.routeId);
                }
                continue;
            }
            List<CtpApiClient.LineSummary> matches = allLines.stream()
                    .filter(l -> l.line != null && l.line.equalsIgnoreCase(input))
                    .toList();

            if (matches.isEmpty()) {
                System.out.println("Linia '" + input + "' nu a fost găsită. Scrie 'list' ca să vezi liniile.");
            } else if (matches.size() == 1) {
                chosenLine = matches.get(0);
            } else {
                System.out.println("Există mai multe linii cu numărul " + input + ". Alege indexul:");
                for (int i = 0; i < matches.size(); i++) {
                    System.out.printf("  [%d] %s (%s) [route_id=%d]%n",
                            i + 1, matches.get(i).name, matches.get(i).type, matches.get(i).routeId);
                }
                int idx = readIndex(sc, matches.size());
                chosenLine = matches.get(idx);
            }
        }

        // 2. Încărcare sensuri și stații din REST
        CtpApiClient.LineDetails details = api.getLineDetails(chosenLine.routeId);
        if (details == null || details.directions == null || details.directions.isEmpty()) {
            System.out.println("Nu există sensuri disponibile pentru această linie.");
            return;
        }

        System.out.println("\nAlege sensul pentru linia " + chosenLine.line + ":");
        for (int i = 0; i < details.directions.size(); i++) {
            CtpApiClient.DirectionDetails d = details.directions.get(i);
            System.out.printf("  [%d] Spre %s (%d stații)%n",
                    i + 1, d.headsign, d.stops != null ? d.stops.size() : 0);
        }
        CtpApiClient.DirectionDetails chosenDir = details.directions.get(readIndex(sc, details.directions.size()));

        // 3. Alegere stație
        System.out.println("\nAlege stația dorită (în ordinea traseului):");
        for (int i = 0; i < chosenDir.stops.size(); i++) {
            System.out.printf("  [%2d] %s%n", i + 1, chosenDir.stops.get(i).name);
        }
        CtpApiClient.StopInfo chosenStop = chosenDir.stops.get(readIndex(sc, chosenDir.stops.size()));

        this.selectedLine = chosenLine;
        this.selectedDirection = chosenDir;
        this.selectedStop = chosenStop;
        this.boarded = false;
        this.lastSentPayload = "";

        System.out.printf("%n>>> Urmărire activă: linia %s spre %s, stația '%s'.%n",
                chosenLine.line, chosenDir.headsign, chosenStop.name);
        evaluateAndPublish();
    }

    private static int readIndex(Scanner sc, int max) {
        while (true) {
            System.out.print("Alege [1-" + max + "]: ");
            try {
                int val = Integer.parseInt(sc.nextLine().trim());
                if (val >= 1 && val <= max) return val - 1;
            } catch (NumberFormatException ignored) { }
            System.out.println("Introdu un număr valid între 1 și " + max + ".");
        }
    }

    private static String sanitize(String s) {
        if (s == null) return "?";
        String clean = s.replace(";", "").trim();
        return clean.length() > 12 ? clean.substring(0, 12) : clean;
    }

    private static double haversineMeters(double lat1, double lon1, double lat2, double lon2) {
        final double R = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * R * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }
}