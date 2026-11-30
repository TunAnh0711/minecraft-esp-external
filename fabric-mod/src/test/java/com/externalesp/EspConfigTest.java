package com.externalesp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class EspConfigTest {

    @Test
    void parsesLavaHitboxAndV22Fields() {
        String json = """
            {
              "blockEsp": false,
              "lavaEsp": true,
              "hitboxExpand": 0.45,
              "hitboxPlayersOnly": false,
              "blockIds": "diamond_ore",
              "blockRadius": 500,
              "blockLabels": false,
              "tracers": true,
              "showHeldItem": false,
              "waypoints": "Scene1:100,64,-200;Boss:0,70,0:#FF55FF"
            }
            """;

        EspConfig cfg = EspConfig.parseJson(json);

        assertNotNull(cfg, "config should parse");
        assertFalse(cfg.blockEsp());
        assertTrue(cfg.lavaEsp());
        assertFalse(cfg.hitboxPlayersOnly());
        assertEquals(0.45f, cfg.hitboxExpand(), 1e-4f);
        assertEquals("diamond_ore", cfg.blockIds());
        assertEquals(EspConfig.MAX_BLOCK_RADIUS, cfg.blockRadius(), "radius clamped to max");
        assertFalse(cfg.blockLabels());
        assertTrue(cfg.tracers());
        assertFalse(cfg.showHeldItem());
        assertEquals(2, cfg.waypointsList().size());
    }

    @Test
    void missingKeysFallBackToDefaults() {
        EspConfig cfg = EspConfig.parseJson("{\"hitboxExpand\":9.0}");

        assertNotNull(cfg);
        assertEquals(EspConfig.MAX_HITBOX_EXPAND, cfg.hitboxExpand(), 1e-4f, "over-range expand clamped");
        assertFalse(cfg.lavaEsp(), "lava ESP defaults to off");
        assertTrue(cfg.hitboxPlayersOnly(), "players-only defaults to on");
        assertTrue(cfg.blockLabels(), "blockLabels defaults to true");
        assertFalse(cfg.tracers(), "tracers defaults to false");
        assertTrue(cfg.showHeldItem(), "showHeldItem defaults to true");
        assertEquals("", cfg.waypoints());
        assertEquals(List.of(), cfg.waypointsList());
        assertEquals(EspConfig.DEFAULTS.blockIds(), cfg.blockIds());
        assertEquals(EspConfig.DEFAULT_BLOCK_RADIUS, cfg.blockRadius());
    }

    @Test
    void negativeHitboxClampedToZero() {
        EspConfig cfg = EspConfig.parseJson("{\"hitboxExpand\":-3.5}");

        assertNotNull(cfg);
        assertEquals(EspConfig.MIN_HITBOX_EXPAND, cfg.hitboxExpand(), 1e-4f);
    }

    @Test
    void nonNumericHitboxIgnored() {
        EspConfig cfg = EspConfig.parseJson("{\"hitboxExpand\":\"big\",\"lavaEsp\":\"yes\"}");

        assertNotNull(cfg);
        assertEquals(EspConfig.MIN_HITBOX_EXPAND, cfg.hitboxExpand(), 1e-4f);
        assertFalse(cfg.lavaEsp(), "non-boolean lavaEsp ignored");

        EspConfig nanCfg = new EspConfig(
            true, true, true, true, true, true, "", true, true, true,
            EspConfig.DEFAULT_BLOCK_IDS, EspConfig.DEFAULT_BLOCK_RADIUS, true, false,
            false, Float.NaN, true
        );
        assertEquals(EspConfig.MIN_HITBOX_EXPAND, nanCfg.hitboxExpand(), 1e-4f, "NaN hitboxExpand falls back to 0");
    }

    @Test
    void hitboxClipExpandedHitsSideMarginAndRespectsInsideFlag() {
        AABB target = new AABB(-0.3, 0.0, -5.3, 0.3, 1.8, -4.7);
        Vec3 eye = new Vec3(0.0, 1.2, 0.0);
        // Ray aimed 0.8 blocks right of center: misses vanilla [-0.3..0.3], hits expanded [-1.3..1.3]
        Vec3 offAxisEnd = new Vec3(0.8, 1.2, -6.0);
        assertNull(HitboxExpand.clipExpanded(target, 0.0, eye, offAxisEnd, true));

        Vec3 expandedHit = HitboxExpand.clipExpanded(target, 1.0, eye, offAxisEnd, true);
        assertNotNull(expandedHit, "Expanded margin (+1.0) must hit off-axis ray at 0.8m offset");
        assertTrue(expandedHit.z > -4.7, "Expanded front face extends closer than vanilla box");

        // Ray inside inflated box: returns eye when allowInside=true, null when allowInside=false
        Vec3 closeEye = new Vec3(0.0, 1.2, -4.2);
        Vec3 closeEnd = new Vec3(0.0, 1.2, -7.2);
        assertEquals(closeEye, HitboxExpand.clipExpanded(target, 1.0, closeEye, closeEnd, true));
        assertNull(HitboxExpand.clipExpanded(target, 1.0, closeEye, closeEnd, false));

        // Inside-pick guard prevents hitting behind-back or behind-wall entities via inflated boxes
        Vec3 lookForward = new Vec3(0.0, 0.0, -1.0);
        assertTrue(HitboxExpand.canPickInside(target, closeEye, lookForward, Double.POSITIVE_INFINITY));
        assertFalse(HitboxExpand.canPickInside(target, closeEye, new Vec3(0.0, 0.0, 1.0), Double.POSITIVE_INFINITY));
        assertFalse(HitboxExpand.canPickInside(target, closeEye, lookForward, 0.1));
        assertTrue(HitboxExpand.canPickInside(target, new Vec3(0.0, 1.0, -5.0), new Vec3(0.0, 0.0, 1.0), 0.0));

        // Null/disabled safety
        assertFalse(HitboxExpand.affects(null, null, EspConfig.DEFAULTS));
    }

    @Test
    void schemaDocumentsEveryModConfigKey() throws Exception {
        Path schemaPath = Path.of("..", "config.schema.json");
        assertTrue(Files.isRegularFile(schemaPath), "config.schema.json must exist at the external-esp root");
        JsonObject schema = JsonParser.parseString(Files.readString(schemaPath)).getAsJsonObject();
        Set<String> schemaKeys = schema.getAsJsonObject("properties").keySet();

        Set<String> modKeys = new HashSet<>();
        for (Field field : EspConfig.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            String name = field.getName();
            if (name.endsWith("Tokens") || name.endsWith("List")) {
                continue; // derived caches, not JSON keys
            }
            modKeys.add(name);
        }

        assertEquals(25, modKeys.size(), "the mod reads exactly 25 shared config keys");
        assertEquals(26, schemaKeys.size(), "the schema owns 26 keys incl. overlay-only language");
        assertTrue(schemaKeys.containsAll(modKeys), "every mod-side key must be documented in config.schema.json");
        assertTrue(schemaKeys.contains("language"), "language is overlay-only but still part of the schema");
    }

    @Test
    void parsesV23DistanceHudAndTracerOriginWithClamping() {
        EspConfig cfg = EspConfig.parseJson("""
            {
              "maxEspDistance": 256,
              "showHud": false,
              "tracerOrigin": "center",
              "autoShield": true
            }
            """);
        assertNotNull(cfg);
        assertEquals(256, cfg.maxEspDistance());
        assertFalse(cfg.showHud());
        assertEquals(EspConfig.TRACER_CENTER, cfg.tracerOrigin());
        assertTrue(cfg.autoShield());

        EspConfig clamped = EspConfig.parseJson("""
            {
              "maxEspDistance": 9999,
              "tracerOrigin": "unknown"
            }
            """);
        assertNotNull(clamped);
        assertEquals(EspConfig.MAX_MAX_ESP_DISTANCE, clamped.maxEspDistance());
        assertTrue(clamped.showHud(), "showHud defaults to true");
        assertEquals(EspConfig.TRACER_BOTTOM, clamped.tracerOrigin(), "unknown tracerOrigin falls back to bottom");

        EspConfig lowDist = EspConfig.parseJson("{\"maxEspDistance\": 2}");
        assertNotNull(lowDist);
        assertEquals(EspConfig.MIN_MAX_ESP_DISTANCE, lowDist.maxEspDistance());
    }
}
