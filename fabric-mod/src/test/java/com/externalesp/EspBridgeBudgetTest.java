package com.externalesp;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EspBridgeBudgetTest {

    private static List<EspBridge.Item> items(int count) {
        List<EspBridge.Item> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(new EspBridge.Item(0.1f, 0.1f, 0.2f, 0.2f, "#00FF88",
                "Entity " + i, i == 0 ? "waypoint" : "lava", 10.0 + i));
        }
        return out;
    }

    private static List<EspBridge.Trail> trails(int count, int floats) {
        float[] pts = new float[floats];
        for (int i = 0; i < floats; i++) {
            pts[i] = 0.5f;
        }
        List<EspBridge.Trail> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(new EspBridge.Trail("#00FFFF", pts, new float[]{0.5f, 0.5f}, "Pearl 24m"));
        }
        return out;
    }

    @Test
    void oversizedTrailsNeverDropTheWholeFrame() {
        String json = EspBridge.serializeBoundedJson(1234L, 1L, items(200), 200,
            trails(64, 4000), 60_000, EspBridge.PROTOCOL_VERSION, 7L);
        int bytes = json.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(bytes <= 60_000, "frame must fit the UDP budget, got " + bytes);
        assertTrue(json.contains("\"v\":2"), "protocol version is present");
        assertTrue(json.contains("\"seq\":7"), "sequence number is present");
        assertTrue(json.contains("waypoint"), "highest-priority item must survive");
    }

    @Test
    void trailPointCountIsDecimatedAndCapped() {
        String json = EspBridge.serializeBoundedJson(1234L, 1L, List.of(), 0,
            trails(1, 8000), 60_000, EspBridge.PROTOCOL_VERSION, 8L);
        assertTrue(json.getBytes(StandardCharsets.UTF_8).length <= 60_000);
        int start = json.indexOf("\"pts\":[");
        assertTrue(start >= 0, "trail must still be emitted");
        String arr = json.substring(start + 7, json.indexOf(']', start));
        assertTrue(arr.isEmpty() || arr.split(",", -1).length <= 512,
            "trail points must be decimated to <= 512 floats");
    }

    @Test
    void legacyEnvelopeStaysUnchanged() {
        String json = EspBridge.serializeJson(1234L, 1L, List.of(), 0);
        assertFalse(json.contains("\"v\":"), "legacy envelope has no protocol version");
        assertFalse(json.contains("\"seq\":"), "legacy envelope has no sequence number");
    }
}
