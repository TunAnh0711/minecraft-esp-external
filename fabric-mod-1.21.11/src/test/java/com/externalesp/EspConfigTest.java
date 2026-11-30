package com.externalesp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
            true, false, Float.NaN, true, false, true, ""
        );
        assertEquals(EspConfig.MIN_HITBOX_EXPAND, nanCfg.hitboxExpand(), 1e-4f, "NaN hitboxExpand falls back to 0");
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
}
