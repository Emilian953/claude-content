package com.sap.hackaton2025;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;

import static org.apache.commons.lang3.StringUtils.strip;

public class HackClient {
    private static final String BASE_URL = "http://localhost:8080";
    private static final String API_KEY = "501569cb-4f55-445b-9d63-69ce025a8f4e"; // UUID required
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public void run() {
        String sid = startSession();
        System.out.println("SESSION-ID=" + sid);
        Path outDir = Paths.get("out/hourly-json");
        try {
            Files.createDirectories(outDir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        String prev = null;

        for (int h = 0; h < 720; h++) {
            int day = h / 24;      // <- ziua curentă
            int hour = h % 24;      // <- OBLIGATORIU 0..23

//            String payload = StrategySimple.build(day, hour, prev, "HUB1");
            String payload = StrategyVerySimple.build(day, hour, prev, "HUB1");
            String json = playRound(sid, payload);

            Path f = outDir.resolve("day%02d_hour%02d.json".formatted(day, hour));
            try {
                Files.writeString(f, json, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            System.out.println("saved " + f);
            prev = json;
        }

        try {
            Path last = outDir.resolve("day29_hour23.json");

            // ia ultimul rând neneglijabil din răspuns
            String lastLine = null;
            for (String line : Files.readAllLines(last, StandardCharsets.UTF_8)) {
                if (!line.isBlank()) lastLine = line.trim();
            }
            if (lastLine == null) throw new IllegalStateException("Răspuns gol în " + last);

            // extrage ULTIMUL număr (acceptă E/e)
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)")
                    .matcher(lastLine);
            String token = null;
            while (m.find()) token = m.group(1);
            if (token == null) throw new IllegalStateException("Nu am găsit niciun număr pe ultimul rând");

            // convertește la BigDecimal + double
            java.math.BigDecimal bd = new java.math.BigDecimal(token);
            double asDouble = bd.doubleValue();           // convenabil pentru calcule/loguri
            String asPlain = bd.toPlainString();          // fără notație științifică

            System.out.println("FINAL SCORE (plain) : " + asPlain);
            System.out.println("FINAL SCORE (double): " + asDouble);

            String ts = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).toString();
            java.nio.file.Path p = java.nio.file.Paths.get("out/final_score.txt");

            String block =
                    "timestamp_utc=" + ts + System.lineSeparator() +
                            "plain=" + asPlain + System.lineSeparator() +
                            "double=" + asDouble + System.lineSeparator() +
                            System.lineSeparator() + "\n"; // separă intrările

            java.nio.file.Files.writeString(
                    p,
                    block,
                    java.nio.charset.StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        System.out.println("Gata!");
    }

    private String startSession() {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/api/v1/session/start"))
                .header("API-KEY", HackClient.API_KEY)
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        return strip(send(req));
    }

    private String playRound(String sid, String body) {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/api/v1/play/round"))
                .header("API-KEY", HackClient.API_KEY).header("SESSION-ID", sid)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        return send(req);
    }

    private String send(HttpRequest r) {
        String apiKey = r.headers().allValues("API-KEY").toString().replaceAll("[\\[\\]]", "");
        String sessionId = r.headers().allValues("SESSION-ID").toString().replaceAll("[\\[\\]]", "");
        try {
            HttpResponse<String> resp = http.send(r, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                throw new RuntimeException("HTTP " + resp.statusCode() + " for " + r.method() + " " + r.uri()
                        + " [API-KEY=" + apiKey + ", SESSION-ID=" + sessionId + "] : " + resp.body());
            }
            return resp.body();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }
}
