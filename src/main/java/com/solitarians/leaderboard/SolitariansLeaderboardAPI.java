
package com.solitarians.leaderboard;

import ch.njol.skript.variables.Variables;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import me.clip.placeholderapi.PlaceholderAPI;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SolitariansLeaderboardAPI extends JavaPlugin {

    private HttpServer server;

    private final AtomicReference<String> cachedJson =
            new AtomicReference<>("{\"status\":\"starting\"}");

    private String accessKey = "";

    private static final PlainTextComponentSerializer PLAIN_TEXT =
            PlainTextComponentSerializer.plainText();

    @Override
    public void onEnable() {
        saveDefaultConfig();

        accessKey = getConfig().getString("access-key", "");

        long refresh = Math.max(
                10L,
                getConfig().getLong("refresh-seconds", 30L)
        );

        refreshSnapshot();

        Bukkit.getScheduler().runTaskTimer(
                this,
                this::refreshSnapshot,
                refresh * 20L,
                refresh * 20L
        );

        startHttpServer();
    }

    private void refreshSnapshot() {

        List<Map<String, Object>> shards = new ArrayList<>();
        List<Map<String, Object>> kills = new ArrayList<>();

        // Use an online player as PlaceholderAPI context.
        Player context = Bukkit.getOnlinePlayers()
                .stream()
                .findFirst()
                .orElse(null);

        // SHARDS
        for (int rank = 1; rank <= 10; rank++) {

            String name = resolve(
                    context,
                    "%ajlb_lb_skript_shards.uuid??0_" +
                            rank + "_alltime_name%"
            );

            String value = resolve(
                    context,
                    "%ajlb_lb_skript_shards.uuid??0_" +
                            rank + "_alltime_value%"
            );

            addEntry(shards, rank, name, value);
        }

        // WEEKLY KILLS
        for (int rank = 1; rank <= 10; rank++) {

            String name = resolve(
                    context,
                    "%ajlb_lb_statistic_player_kills_" +
                            rank + "_weekly_name%"
            );

            String value = resolve(
                    context,
                    "%ajlb_lb_statistic_player_kills_" +
                            rank + "_weekly_value%"
            );

            addEntry(kills, rank, name, value);
        }

        // COMBINED ELO
        List<Map<String, Object>> elo = new ArrayList<>();

        try {

            Set<String> uniquePlayers = collectPlayerUUIDs();

            for (String uuid : uniquePlayers) {

                Object tttValue = getVariable("ttt.elo::" + uuid);

                // Only include players registered in TTT.
                if (tttValue == null) {
                    continue;
                }

                long tttElo = parseElo(tttValue);
                long memoryElo = getElo("mm.elo::" + uuid);

                String name = getPlayerName(uuid);

                Map<String, Object> entry = new LinkedHashMap<>();

                entry.put("uuid", uuid);
                entry.put("name", name);
                entry.put("ttt", tttElo);
                entry.put("memory", memoryElo);
                entry.put("total", tttElo + memoryElo);

                elo.add(entry);
            }

        } catch (Throwable ex) {

            getLogger().warning(
                    "Could not read Skript ELO variables: "
                            + ex.getMessage()
            );
        }

        // SORT BY TOTAL ELO
        elo.sort((a, b) -> {

            int totalCompare = Long.compare(
                    (long) b.get("total"),
                    (long) a.get("total")
            );

            if (totalCompare != 0) {
                return totalCompare;
            }

            int tttCompare = Long.compare(
                    (long) b.get("ttt"),
                    (long) a.get("ttt")
            );

            if (tttCompare != 0) {
                return tttCompare;
            }

            return String.valueOf(a.get("name"))
                    .compareToIgnoreCase(
                            String.valueOf(b.get("name"))
                    );
        });

        // TOP 10 ELO
        List<Map<String, Object>> topElo = new ArrayList<>();

        for (int i = 0; i < Math.min(10, elo.size()); i++) {

            Map<String, Object> entry = elo.get(i);

            Map<String, Object> ranked = new LinkedHashMap<>();

            ranked.put("rank", i + 1);
            ranked.put("uuid", entry.get("uuid"));
            ranked.put("name", entry.get("name"));
            ranked.put("ttt", entry.get("ttt"));
            ranked.put("memory", entry.get("memory"));
            ranked.put("total", entry.get("total"));

            topElo.add(ranked);
        }

        String json =
                "{\"server\":\"SOLITARIANS\"" +
                ",\"updated\":\"" + Instant.now() + "\"" +

                ",\"shards\":{\"period\":\"alltime\",\"players\":" +
                entriesJson(shards) + "}" +

                ",\"kills\":{\"period\":\"weekly\",\"players\":" +
                entriesJson(kills) + "}" +

                ",\"elo\":{\"status\":\"available\",\"players\":" +
                eloJson(topElo) + "}" +

                "}";

        cachedJson.set(json);
    }

    private Set<String> collectPlayerUUIDs() {

        Set<String> result = new LinkedHashSet<>();

        // First: read the Skript player registry.
        Object registry = getVariable("ttt.players::*");

        if (registry instanceof Map<?, ?> players) {

            for (Map.Entry<?, ?> entry : players.entrySet()) {

                addUUID(result, entry.getValue());
                addUUID(result, entry.getKey());
            }
        }

        // Second: use Bukkit's known player records.
        // This also provides a fallback if the Skript list
        // cannot be read as expected.
        for (OfflinePlayer offlinePlayer : Bukkit.getOfflinePlayers()) {

            if (offlinePlayer.getUniqueId() == null) {
                continue;
            }

            String uuid = offlinePlayer.getUniqueId().toString();

            if (getVariable("ttt.elo::" + uuid) != null) {
                result.add(uuid);
            }
        }

        return result;
    }

    private void addUUID(Set<String> result, Object value) {

        if (value == null) {
            return;
        }

        String uuid = clean(value.toString());

        try {
            result.add(UUID.fromString(uuid).toString());
        } catch (IllegalArgumentException ignored) {
        }
    }

    private Object getVariable(String name) {

        try {
            return Variables.getVariable(name, null, false);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private long getElo(String variable) {

        Object value = getVariable(variable);

        if (value == null) {
            return 1000L;
        }

        return parseElo(value);
    }

    private long parseElo(Object value) {

        try {

            if (value instanceof Number number) {
                return Math.max(0L, number.longValue());
            }

            return Math.max(
                    0L,
                    Long.parseLong(value.toString().trim())
            );

        } catch (Exception ignored) {
            return 1000L;
        }
    }

    private String getPlayerName(String uuid) {

        // FIRST: Bukkit player name.
        try {

            OfflinePlayer offlinePlayer =
                    Bukkit.getOfflinePlayer(UUID.fromString(uuid));

            String offlineName = offlinePlayer.getName();

            if (offlineName != null && !offlineName.isBlank()) {
                return clean(offlineName);
            }

        } catch (Throwable ignored) {
        }

        // SECOND: Skript stored name.
        try {

            Object storedName = getVariable("ttt.name::" + uuid);

            if (storedName instanceof Component component) {

                String name = clean(PLAIN_TEXT.serialize(component));

                if (!name.isBlank()) {
                    return name;
                }
            }

            if (storedName != null) {

                String raw = storedName.toString();

                Matcher matcher = Pattern.compile(
                        "content='([^']*)'"
                ).matcher(raw);

                if (matcher.find()) {

                    String extracted = clean(matcher.group(1));

                    if (!extracted.isBlank()) {
                        return extracted;
                    }
                }

                if (!raw.startsWith("TextComponentImpl")
                        && !raw.isBlank()) {
                    return clean(raw);
                }
            }

        } catch (Throwable ignored) {
        }

        return uuid.substring(0, 8);
    }

    private String resolve(Player context, String placeholder) {

        try {

            String result = PlaceholderAPI.setPlaceholders(
                    context,
                    placeholder
            );

            return clean(result);

        } catch (Throwable ex) {

            getLogger().warning(
                    "Could not resolve placeholder " +
                            placeholder + ": " + ex.getMessage()
            );

            return "";
        }
    }

    private void addEntry(
            List<Map<String, Object>> list,
            int rank,
            String name,
            String value
    ) {

        name = clean(name);
        value = clean(value);

        if (name.isBlank()
                || name.startsWith("%")
                || name.equalsIgnoreCase("unknown")
                || name.equalsIgnoreCase("loading")) {
            return;
        }

        Map<String, Object> item = new LinkedHashMap<>();

        item.put("rank", rank);
        item.put("name", name);
        item.put("value", parseNumber(value));

        list.add(item);
    }

    private String clean(String value) {

        if (value == null) {
            return "";
        }

        return value
                .replaceAll("[\\r\\n\\t]", " ")
                .trim();
    }

    private long parseNumber(String value) {

        try {

            String normalized = value
                    .replace(",", "")
                    .replaceAll("[^0-9.\\-]", "");

            if (normalized.isBlank()) {
                return 0L;
            }

            return (long) Double.parseDouble(normalized);

        } catch (Exception ignored) {
            return 0L;
        }
    }

    private String entriesJson(
            List<Map<String, Object>> entries
    ) {

        StringBuilder out = new StringBuilder("[");

        for (int i = 0; i < entries.size(); i++) {

            if (i > 0) {
                out.append(',');
            }

            Map<String, Object> entry = entries.get(i);

            out.append("{\"rank\":")
                    .append(entry.get("rank"))
                    .append(",\"name\":\"")
                    .append(escape(String.valueOf(entry.get("name"))))
                    .append("\",\"value\":")
                    .append(entry.get("value"))
                    .append('}');
        }

        return out.append(']').toString();
    }

    private String eloJson(
            List<Map<String, Object>> entries
    ) {

        StringBuilder out = new StringBuilder("[");

        for (int i = 0; i < entries.size(); i++) {

            if (i > 0) {
                out.append(',');
            }

            Map<String, Object> entry = entries.get(i);

            out.append("{\"rank\":")
                    .append(entry.get("rank"))
                    .append(",\"uuid\":\"")
                    .append(escape(String.valueOf(entry.get("uuid"))))
                    .append("\",\"name\":\"")
                    .append(escape(String.valueOf(entry.get("name"))))
                    .append("\",\"ttt\":")
                    .append(entry.get("ttt"))
                    .append(",\"memory\":")
                    .append(entry.get("memory"))
                    .append(",\"total\":")
                    .append(entry.get("total"))
                    .append('}');
        }

        return out.append(']').toString();
    }

    private String escape(String value) {

        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\b", "\\b")
                .replace("\f", "\\f")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private void startHttpServer() {

        try {

            String host = getConfig().getString(
                    "host",
                    "0.0.0.0"
            );

            int port = getConfig().getInt(
                    "port",
                    25599
            );

            server = HttpServer.create(
                    new InetSocketAddress(host, port),
                    0
            );

            server.createContext(
                    "/leaderboard",
                    this::handleRequest
            );

            server.setExecutor(
                    Executors.newFixedThreadPool(2, runnable -> {

                        Thread thread = new Thread(
                                runnable,
                                "SolitariansLeaderboard-HTTP"
                        );

                        thread.setDaemon(true);
                        return thread;
                    })
            );

            server.start();

            getLogger().info(
                    "SOLITARIANS Leaderboard API listening on "
                            + host + ":" + port + "/leaderboard"
            );

        } catch (IOException ex) {

            getLogger().severe(
                    "Could not start API: " + ex.getMessage()
            );
        }
    }

    private void handleRequest(HttpExchange exchange)
            throws IOException {

        if (!"GET".equalsIgnoreCase(
                exchange.getRequestMethod()
        )) {

            exchange.getResponseHeaders().set("Allow", "GET");

            send(
                    exchange,
                    405,
                    "{\"error\":\"GET only\"}"
            );

            return;
        }

        if (!accessKey.isBlank()) {

            String query =
                    exchange.getRequestURI().getRawQuery();

            if (query == null
                    || !query.contains("key=" + accessKey)) {

                send(
                        exchange,
                        403,
                        "{\"error\":\"forbidden\"}"
                );

                return;
            }
        }

        exchange.getResponseHeaders().set(
                "Content-Type",
                "application/json; charset=utf-8"
        );

        exchange.getResponseHeaders().set(
                "Access-Control-Allow-Origin",
                "*"
        );

        send(exchange, 200, cachedJson.get());
    }

    private void send(
            HttpExchange exchange,
            int status,
            String body
    ) throws IOException {

        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);

        exchange.getResponseHeaders().set(
                "Cache-Control",
                "no-store"
        );

        exchange.sendResponseHeaders(
                status,
                bytes.length
        );

        try (var stream = exchange.getResponseBody()) {
            stream.write(bytes);
        }
    }

    @Override
    public void onDisable() {

        if (server != null) {
            server.stop(0);
        }
    }
}
