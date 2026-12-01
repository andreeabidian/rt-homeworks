package ssatr.tracker;

import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.List;

/**
 * Client HTTP pentru API-ul REST CTP Cluj live (/api/lines și /api/line?route_id=N).
 */
public class CtpApiClient {

    private final String baseUrl;
    private final String apiKey;
    private final HttpClient http;
    private final Gson gson = new Gson();

    public CtpApiClient(String baseUrl, String apiKey) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public List<LineSummary> getLines() throws IOException, InterruptedException {
        String json = getJson("/api/lines");
        LinesResponse resp = gson.fromJson(json, LinesResponse.class);
        return (resp != null && resp.lines != null) ? resp.lines : Collections.emptyList();
    }

    public LineDetails getLineDetails(int routeId) throws IOException, InterruptedException {
        String json = getJson("/api/line?route_id=" + routeId);
        return gson.fromJson(json, LineDetails.class);
    }

    private String getJson(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("X-API-Key", apiKey)
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("API REST a răspuns cu codul " + response.statusCode() + ": " + response.body());
        }
        return response.body();
    }

    // --- Modele JSON ---

    public static class LinesResponse {
        public List<LineSummary> lines;
    }

    public static class LineSummary {
        @SerializedName("route_id")
        public int routeId;
        public String line;
        public String name;
        public String type;
        public List<DirectionSummary> directions;
    }

    public static class DirectionSummary {
        @SerializedName("trip_id")
        public String tripId;
        @SerializedName("direction_id")
        public int directionId;
        public String headsign;
    }

    public static class LineDetails {
        @SerializedName("route_id")
        public int routeId;
        public String line;
        public List<DirectionDetails> directions;
    }

    public static class DirectionDetails {
        @SerializedName("trip_id")
        public String tripId;
        @SerializedName("direction_id")
        public int directionId;
        public String headsign;
        public List<StopInfo> stops;
    }

    public static class StopInfo {
        public int id;
        public String name;
        public double lat;
        public double lon;
    }
}