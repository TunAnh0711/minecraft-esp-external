package com.externalesp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Shared v2.2 configuration (21 mod-side keys; EspConfig.cs owns 22, with {@code language} overlay-only)
 * polled from ~/.external-esp-config.json (or -DexternalEsp.config)
 * on client ticks at most once every 250ms. {@link #get()} is a zero-cost volatile read.
 */
public final class EspConfig {
    public static final String DEFAULT_BLOCK_IDS =
        "diamond_ore,deepslate_diamond_ore,ancient_debris,spawner,emerald_ore";
    public static final int MIN_BLOCK_RADIUS = 16;
    public static final int MAX_BLOCK_RADIUS = 96;
    public static final int DEFAULT_BLOCK_RADIUS = 48;
    public static final int MIN_MAX_ESP_DISTANCE = 16;
    public static final int MAX_MAX_ESP_DISTANCE = 512;
    public static final int DEFAULT_MAX_ESP_DISTANCE = 128;
    public static final float MIN_HITBOX_EXPAND = 0.0F;
    public static final float MAX_HITBOX_EXPAND = 1.0F;
    public static final String DEFAULT_WAYPOINT_COLOR = "#FF66FF";
    public static final String TRACER_BOTTOM = "bottom";
    public static final String TRACER_CENTER = "center";

    private static final long POLL_INTERVAL_NS = 250_000_000L;

    public record Waypoint(String label, double x, double y, double z, String color) {
    }

    public static final EspConfig DEFAULTS = new EspConfig(
        true, true, true, true, true, true, "", true, true, true,
        DEFAULT_BLOCK_IDS, DEFAULT_BLOCK_RADIUS, true, false,
        true, false, MIN_HITBOX_EXPAND, true,
        false, true, "",
        DEFAULT_MAX_ESP_DISTANCE, true, TRACER_BOTTOM, false
    );

    private static final Path CONFIG_PATH = Path.of(System.getProperty(
        "externalEsp.config",
        Path.of(System.getProperty("user.home"), ".external-esp-config.json").toString()
    ));

    private static volatile EspConfig current = DEFAULTS;
    private static long lastCheckNs;
    private static FileTime lastModified;
    private static long lastSize = -1L;

    private final boolean espEnabled;
    private final boolean box3d;
    private final boolean showPlayers;
    private final boolean showHostiles;
    private final boolean showPassives;
    private final boolean showItems;
    private final String entityFilter;
    private final List<String> entityFilterTokens;
    private final boolean nametags;
    private final boolean showStorage;
    private final boolean blockEsp;
    private final String blockIds;
    private final int blockRadius;
    private final boolean trajectories;
    private final boolean autoSwapTool;
    private final boolean blockLabels;
    private final boolean lavaEsp;
    private final float hitboxExpand;
    private final boolean hitboxPlayersOnly;
    private final boolean tracers;
    private final boolean showHeldItem;
    private final String waypoints;
    private final List<Waypoint> waypointsList;
    private final int maxEspDistance;
    private final boolean showHud;
    private final String tracerOrigin;
    private final boolean autoShield;

    public EspConfig(
        boolean espEnabled,
        boolean box3d,
        boolean showPlayers,
        boolean showHostiles,
        boolean showPassives,
        boolean showItems,
        String entityFilter,
        boolean nametags,
        boolean showStorage,
        boolean blockEsp,
        String blockIds,
        int blockRadius,
        boolean trajectories,
        boolean autoSwapTool,
        boolean blockLabels,
        boolean lavaEsp,
        float hitboxExpand,
        boolean hitboxPlayersOnly,
        boolean tracers,
        boolean showHeldItem,
        String waypoints
    ) {
        this(
            espEnabled, box3d, showPlayers, showHostiles, showPassives, showItems,
            entityFilter, nametags, showStorage, blockEsp, blockIds, blockRadius,
            trajectories, autoSwapTool, blockLabels, lavaEsp, hitboxExpand, hitboxPlayersOnly,
            tracers, showHeldItem, waypoints,
            DEFAULT_MAX_ESP_DISTANCE, true, TRACER_BOTTOM, false
        );
    }

    public EspConfig(
        boolean espEnabled,
        boolean box3d,
        boolean showPlayers,
        boolean showHostiles,
        boolean showPassives,
        boolean showItems,
        String entityFilter,
        boolean nametags,
        boolean showStorage,
        boolean blockEsp,
        String blockIds,
        int blockRadius,
        boolean trajectories,
        boolean autoSwapTool,
        boolean blockLabels,
        boolean lavaEsp,
        float hitboxExpand,
        boolean hitboxPlayersOnly,
        boolean tracers,
        boolean showHeldItem,
        String waypoints,
        int maxEspDistance,
        boolean showHud,
        String tracerOrigin,
        boolean autoShield
    ) {
        this.espEnabled = espEnabled;
        this.box3d = box3d;
        this.showPlayers = showPlayers;
        this.showHostiles = showHostiles;
        this.showPassives = showPassives;
        this.showItems = showItems;
        this.entityFilter = entityFilter == null ? "" : entityFilter;
        this.entityFilterTokens = parseTokens(this.entityFilter);
        this.nametags = nametags;
        this.showStorage = showStorage;
        this.blockEsp = blockEsp;
        this.blockIds = blockIds == null ? DEFAULT_BLOCK_IDS : blockIds;
        this.blockRadius = Math.max(MIN_BLOCK_RADIUS, Math.min(MAX_BLOCK_RADIUS, blockRadius));
        this.trajectories = trajectories;
        this.autoSwapTool = autoSwapTool;
        this.blockLabels = blockLabels;
        this.lavaEsp = lavaEsp;
        float cleanExpand = Float.isFinite(hitboxExpand) ? hitboxExpand : MIN_HITBOX_EXPAND;
        this.hitboxExpand = Math.max(MIN_HITBOX_EXPAND, Math.min(MAX_HITBOX_EXPAND, cleanExpand));
        this.hitboxPlayersOnly = hitboxPlayersOnly;
        this.tracers = tracers;
        this.showHeldItem = showHeldItem;
        this.waypoints = waypoints == null ? "" : waypoints;
        this.waypointsList = parseWaypoints(this.waypoints);
        this.maxEspDistance = Math.max(MIN_MAX_ESP_DISTANCE, Math.min(MAX_MAX_ESP_DISTANCE, maxEspDistance));
        this.showHud = showHud;
        this.tracerOrigin = (tracerOrigin != null && TRACER_CENTER.equalsIgnoreCase(tracerOrigin.trim()))
            ? TRACER_CENTER : TRACER_BOTTOM;
        this.autoShield = autoShield;
    }

    /**
     * Zero-cost volatile read safe for hot render and entity pick-radius paths.
     */
    public static EspConfig get() {
        return current;
    }

    /**
     * Called from client tick; checks disk mtime/size at most once every 250ms.
     */
    public static void tickPoll() {
        long nowNs = System.nanoTime();
        if (lastCheckNs == 0L || nowNs - lastCheckNs >= POLL_INTERVAL_NS) {
            lastCheckNs = nowNs;
            pollFile();
        }
    }

    private static void pollFile() {
        try {
            if (!Files.isRegularFile(CONFIG_PATH)) {
                return;
            }
            FileTime mtime = Files.getLastModifiedTime(CONFIG_PATH);
            long size = Files.size(CONFIG_PATH);
            if (mtime.equals(lastModified) && size == lastSize) {
                return;
            }
            String json = Files.readString(CONFIG_PATH, StandardCharsets.UTF_8);
            EspConfig parsed = parseJson(json);
            if (parsed != null) {
                current = parsed;
                lastModified = mtime;
                lastSize = size;
            }
        } catch (IOException | RuntimeException ignored) {
            // Keep previous valid config on transient IO/parse errors.
        }
    }

    public static EspConfig parseJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonElement root = JsonParser.parseString(json);
            if (!root.isJsonObject()) {
                return null;
            }
            JsonObject o = root.getAsJsonObject();
            return new EspConfig(
                boolOr(o, "espEnabled", DEFAULTS.espEnabled),
                boolOr(o, "box3d", DEFAULTS.box3d),
                boolOr(o, "showPlayers", DEFAULTS.showPlayers),
                boolOr(o, "showHostiles", DEFAULTS.showHostiles),
                boolOr(o, "showPassives", DEFAULTS.showPassives),
                boolOr(o, "showItems", DEFAULTS.showItems),
                strOr(o, "entityFilter", DEFAULTS.entityFilter),
                boolOr(o, "nametags", DEFAULTS.nametags),
                boolOr(o, "showStorage", DEFAULTS.showStorage),
                boolOr(o, "blockEsp", DEFAULTS.blockEsp),
                strOr(o, "blockIds", DEFAULTS.blockIds),
                intOr(o, "blockRadius", DEFAULTS.blockRadius),
                boolOr(o, "trajectories", DEFAULTS.trajectories),
                boolOr(o, "autoSwapTool", DEFAULTS.autoSwapTool),
                boolOr(o, "blockLabels", DEFAULTS.blockLabels),
                boolOr(o, "lavaEsp", DEFAULTS.lavaEsp),
                floatOr(o, "hitboxExpand", DEFAULTS.hitboxExpand),
                boolOr(o, "hitboxPlayersOnly", DEFAULTS.hitboxPlayersOnly),
                boolOr(o, "tracers", DEFAULTS.tracers),
                boolOr(o, "showHeldItem", DEFAULTS.showHeldItem),
                strOr(o, "waypoints", DEFAULTS.waypoints),
                intOr(o, "maxEspDistance", DEFAULTS.maxEspDistance),
                boolOr(o, "showHud", DEFAULTS.showHud),
                strOr(o, "tracerOrigin", DEFAULTS.tracerOrigin),
                boolOr(o, "autoShield", DEFAULTS.autoShield)
            );
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    public static EspConfig loadFromPath(Path path, EspConfig fallback) {
        try {
            if (!Files.isRegularFile(path)) {
                return fallback;
            }
            EspConfig parsed = parseJson(Files.readString(path, StandardCharsets.UTF_8));
            return parsed != null ? parsed : fallback;
        } catch (IOException ignored) {
            return fallback;
        }
    }

    /**
     * Parses semicolon (';') or newline ('\n') separated entries of the form
     * {@code Label:x,y,z} or {@code Label:x,y,z:#RRGGBB}. Malformed entries are ignored.
     */
    public static List<Waypoint> parseWaypoints(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String[] entries = raw.split("[;\\r\\n]+");
        List<Waypoint> out = new ArrayList<>(entries.length);
        for (String entry : entries) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int firstColon = trimmed.indexOf(':');
            if (firstColon <= 0 || firstColon >= trimmed.length() - 1) {
                continue;
            }

            String label;
            String coordsPart;
            String color = DEFAULT_WAYPOINT_COLOR;

            int lastColon = trimmed.lastIndexOf(':');
            if (lastColon > firstColon) {
                String tail = trimmed.substring(lastColon + 1).trim();
                String middle = trimmed.substring(firstColon + 1, lastColon).trim();
                if (middle.indexOf(',') >= 0) {
                    if (!isValidHexColor(tail)) {
                        continue;
                    }
                    label = trimmed.substring(0, firstColon).trim();
                    coordsPart = middle;
                    color = tail.toUpperCase(Locale.ROOT);
                } else {
                    label = trimmed.substring(0, lastColon).trim();
                    coordsPart = tail;
                }
            } else {
                label = trimmed.substring(0, firstColon).trim();
                coordsPart = trimmed.substring(firstColon + 1).trim();
            }

            if (label.isEmpty()) {
                continue;
            }
            String[] coords = coordsPart.split(",");
            if (coords.length != 3) {
                continue;
            }
            try {
                double x = Double.parseDouble(coords[0].trim());
                double y = Double.parseDouble(coords[1].trim());
                double z = Double.parseDouble(coords[2].trim());
                if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                    continue;
                }
                out.add(new Waypoint(label, x, y, z, color));
            } catch (NumberFormatException ignored) {
                // Skip malformed coordinates.
            }
        }
        return List.copyOf(out);
    }

    private static boolean isValidHexColor(String s) {
        if (s == null || s.length() != 7 || s.charAt(0) != '#') {
            return false;
        }
        for (int i = 1; i < 7; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static boolean boolOr(JsonObject o, String key, boolean def) {
        JsonElement el = o.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            return def;
        }
        return el.getAsBoolean();
    }

    private static String strOr(JsonObject o, String key, String def) {
        JsonElement el = o.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            return def;
        }
        return el.getAsString();
    }

    private static int intOr(JsonObject o, String key, int def) {
        JsonElement el = o.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            return def;
        }
        return el.getAsInt();
    }

    private static float floatOr(JsonObject o, String key, float def) {
        JsonElement el = o.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            return def;
        }
        return el.getAsFloat();
    }

    private static List<String> parseTokens(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        String[] parts = csv.split(",");
        List<String> out = new ArrayList<>(parts.length);
        for (String part : parts) {
            String t = part.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return List.copyOf(out);
    }

    public boolean matchesEntityFilter(String registryPath, String displayName) {
        if (entityFilterTokens.isEmpty()) {
            return true;
        }
        String pathLower = registryPath == null ? "" : registryPath.toLowerCase(Locale.ROOT);
        String nameLower = displayName == null ? "" : displayName.toLowerCase(Locale.ROOT);
        for (String token : entityFilterTokens) {
            if (pathLower.contains(token) || nameLower.contains(token)) {
                return true;
            }
        }
        return false;
    }

    public boolean espEnabled() { return espEnabled; }
    public boolean box3d() { return box3d; }
    public boolean showPlayers() { return showPlayers; }
    public boolean showHostiles() { return showHostiles; }
    public boolean showPassives() { return showPassives; }
    public boolean showItems() { return showItems; }
    public String entityFilter() { return entityFilter; }
    public boolean nametags() { return nametags; }
    public boolean showStorage() { return showStorage; }
    public boolean blockEsp() { return blockEsp; }
    public String blockIds() { return blockIds; }
    public int blockRadius() { return blockRadius; }
    public boolean trajectories() { return trajectories; }
    public boolean autoSwapTool() { return autoSwapTool; }
    public boolean blockLabels() { return blockLabels; }
    public boolean lavaEsp() { return lavaEsp; }
    public float hitboxExpand() { return hitboxExpand; }
    public boolean hitboxPlayersOnly() { return hitboxPlayersOnly; }
    public boolean tracers() { return tracers; }
    public boolean showHeldItem() { return showHeldItem; }
    public String waypoints() { return waypoints; }
    public List<Waypoint> waypointsList() { return waypointsList; }
    public int maxEspDistance() { return maxEspDistance; }
    public boolean showHud() { return showHud; }
    public String tracerOrigin() { return tracerOrigin; }
    public boolean autoShield() { return autoShield; }
}
