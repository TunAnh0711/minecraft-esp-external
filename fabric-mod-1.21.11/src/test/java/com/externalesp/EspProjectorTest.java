package com.externalesp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector2f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EspProjectorTest {

    private static Matrix4f testProjView() {
        // Standard perspective looking down -Z (identity view rotation), 90 deg vertical FOV, 16:9 aspect.
        Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(90.0), 16.0f / 9.0f, 0.05f, 1000.0f);
        Matrix4f view = new Matrix4f(); // identity
        return proj.mul(view);
    }

    @Test
    void centerPointProjectsToHalfHalf() {
        Matrix4f pv = testProjView();
        Vector4f clip = new Vector4f();
        Vector2f out = new Vector2f();

        assertTrue(EspProjector.projectPoint(pv, 0.0, 0.0, -10.0, clip, out));
        assertEquals(0.5f, out.x, 1e-4f);
        assertEquals(0.5f, out.y, 1e-4f);
    }

    @Test
    void behindCameraIsRejected() {
        Matrix4f pv = testProjView();
        Vector4f clip = new Vector4f();
        Vector2f out = new Vector2f();

        assertFalse(EspProjector.projectPoint(pv, 0.0, 0.0, 10.0, clip, out));
        assertFalse(EspProjector.projectPoint(pv, 0.0, 0.0, 0.0, clip, out));
    }

    @Test
    void aabbInFrontProjectsCentered() {
        Matrix4f pv = testProjView();
        EspProjector.Rect rect = EspProjector.projectAabb(
            pv,
            0.0, 0.0, 0.0,
            -1.0, -1.0, -11.0,
            1.0, 1.0, -9.0
        );

        assertNotNull(rect);
        assertTrue(rect.x() > 0.0f && rect.x() < 0.5f);
        assertTrue(rect.y() > 0.0f && rect.y() < 0.5f);
        assertEquals(0.5f, rect.x() + rect.w() * 0.5f, 1e-4f);
        assertEquals(0.5f, rect.y() + rect.h() * 0.5f, 1e-4f);
    }

    @Test
    void aabbBehindCameraReturnsNull() {
        Matrix4f pv = testProjView();
        assertNull(EspProjector.projectAabb(pv, 0.0, 0.0, 0.0, -1.0, -1.0, 5.0, 1.0, 1.0, 7.0));
        assertNull(EspProjector.projectAabb3d(pv, 0.0, 0.0, 0.0, -1.0, -1.0, 5.0, 1.0, 1.0, 7.0));
    }

    @Test
    void partiallyOffscreenAabbIsClampedToUnitSquare() {
        Matrix4f pv = testProjView();
        EspProjector.Rect rect = EspProjector.projectAabb(
            pv,
            0.0, 0.0, 0.0,
            15.0, -1.0, -11.0,
            25.0, 1.0, -9.0
        );

        assertNotNull(rect);
        assertTrue(rect.x() >= 0.0f && rect.x() < 1.0f);
        assertTrue(rect.x() + rect.w() <= 1.0f + 1e-6f);
        assertTrue(rect.y() >= 0.0f && rect.y() + rect.h() <= 1.0f + 1e-6f);
    }

    @Test
    void completelyOffscreenAabbReturnsNull() {
        Matrix4f pv = testProjView();
        assertNull(EspProjector.projectAabb(pv, 0.0, 0.0, 0.0, 100.0, -1.0, -11.0, 102.0, 1.0, -9.0));
        assertNull(EspProjector.projectAabb3d(pv, 0.0, 0.0, 0.0, 100.0, -1.0, -11.0, 102.0, 1.0, -9.0));
    }

    @Test
    void projectAabb3dProducesAllEightCornersInOrder() {
        Matrix4f pv = testProjView();
        EspProjector.ProjectedBox pb = EspProjector.projectAabb3d(
            pv,
            0.0, 0.0, 0.0,
            -1.0, -1.0, -11.0,
            1.0, 1.0, -9.0
        );

        assertNotNull(pb);
        assertNotNull(pb.corners16());
        assertNull(pb.clippedEdges());
        assertEquals(16, pb.corners16().length);

        float c0x = pb.corners16()[0];
        float c4x = pb.corners16()[4 * 2];
        assertTrue(c4x < c0x, "Closer left corner should have smaller screen X than farther left corner");

        float c0y = pb.corners16()[1];
        float c2y = pb.corners16()[2 * 2 + 1];
        assertTrue(c2y < c0y, "Higher world Y should project to smaller screen Y (top-left origin)");

        assertEquals(0.5f, pb.rect().x() + pb.rect().w() * 0.5f, 1e-4f);
        assertEquals(0.5f, pb.rect().y() + pb.rect().h() * 0.5f, 1e-4f);
    }

    @Test
    void projectAabb3dStraddlingNearPlaneProducesClippedEdges() {
        Matrix4f pv = testProjView();
        EspProjector.ProjectedBox pb = EspProjector.projectAabb3d(
            pv,
            0.0, 0.0, 0.0,
            -1.0, -1.0, -5.0,
            1.0, 1.0, 2.0
        );

        assertNotNull(pb);
        assertNull(pb.corners16(), "Straddling box must not emit full corners16");
        assertNotNull(pb.clippedEdges(), "Straddling box must emit clippedEdges");
        assertEquals(32, pb.clippedEdges().length);
        for (float f : pb.clippedEdges()) {
            assertTrue(Float.isFinite(f));
        }
        assertNotNull(pb.rect());
        assertTrue(pb.rect().w() > 0.0f && pb.rect().h() > 0.0f);
    }

    @Test
    void projectPolylineSkipsBehindCameraAndProjectsArc() {
        Matrix4f pv = testProjView();
        List<Vec3> pts = List.of(
            new Vec3(0.0, 0.0, 5.0),
            new Vec3(0.0, 0.0, -4.0),
            new Vec3(1.0, 0.5, -8.0),
            new Vec3(2.0, -0.5, -12.0)
        );
        float[] projected = EspProjector.projectPolyline(pv, 0.0, 0.0, 0.0, pts);
        assertTrue(projected.length >= 6);
        assertEquals(0, projected.length % 2);
        for (float f : projected) {
            assertTrue(Float.isFinite(f));
        }
    }

    @Test
    void trajectoryMathArrowAndEnderPearlParabolicLanding() {
        assertEquals(0.0f, TrajectoryPredictor.bowPowerForTicks(0), 1e-5f);
        assertEquals(1.0f, TrajectoryPredictor.bowPowerForTicks(20), 1e-5f);
        assertTrue(TrajectoryPredictor.bowPowerForTicks(10) > 0.4f && TrajectoryPredictor.bowPowerForTicks(10) < 0.45f);
        assertFalse(TrajectoryPredictor.isSimulating(), "Simulation guard must default to false");

        Vec3 arrowVel = TrajectoryPredictor.launchVelocity(0.0f, -45.0f, 3.0);
        TrajectoryPredictor.FreeArcResult arrowArc = TrajectoryPredictor.simulateFreeArc(
            new Vec3(0.0, 1.62, 0.0), arrowVel, 0.05, 0.99, 140, 0.0
        );
        assertEquals(0.0, arrowArc.hitPos().y, 1e-6);
        double arrowRange = Math.hypot(arrowArc.hitPos().x, arrowArc.hitPos().z);
        assertTrue(arrowRange > 105.0 && arrowRange < 125.0, "Unexpected arrow range: " + arrowRange);
        assertTrue(arrowArc.ticks() > 60 && arrowArc.ticks() < 120);

        Vec3 pearlVel = TrajectoryPredictor.launchVelocity(90.0f, -30.0f, 1.5);
        TrajectoryPredictor.FreeArcResult pearlArc = TrajectoryPredictor.simulateFreeArc(
            new Vec3(0.0, 1.62, 0.0), pearlVel, 0.03, 0.99, 140, 0.0
        );
        assertEquals(0.0, pearlArc.hitPos().y, 1e-6);
        assertTrue(pearlArc.hitPos().x < -25.0 && pearlArc.hitPos().x > -70.0,
            "Unexpected pearl landing X: " + pearlArc.hitPos().x);
        assertEquals(0.0, pearlArc.hitPos().z, 1e-4);
    }

    @Test
    void fixedPointFloatFormatterMatchesExpectedValuesIncludingNegatives() {
        assertEquals("0.0000", EspBridge.fmt4(0.0f));
        assertEquals("0.0000", EspBridge.fmt4(-0.0f));
        assertEquals("1.0000", EspBridge.fmt4(1.0f));
        assertEquals("0.4200", EspBridge.fmt4(0.42f));
        assertEquals("-0.0500", EspBridge.fmt4(-0.05f));
        assertEquals("-0.0523", EspBridge.fmt4(-0.0523f));
        assertEquals("-0.0009", EspBridge.fmt4(-0.0009f));
        assertEquals("12.3456", EspBridge.fmt4(12.3456f));
        assertEquals("0.0000", EspBridge.fmt4(Float.NaN));
        assertEquals("0.0000", EspBridge.fmt4(Float.POSITIVE_INFINITY));

        assertEquals("0.0", EspBridge.fmt1(0.0f));
        assertEquals("0.0", EspBridge.fmt1(-0.04f));
        assertEquals("-0.5", EspBridge.fmt1(-0.5f));
        assertEquals("18.5", EspBridge.fmt1(18.5f));
        assertEquals("20.0", EspBridge.fmt1(20.0f));
        assertEquals("0.0", EspBridge.fmt1(Float.NaN));
    }

    @Test
    void priorityBudgetSortingPreservesPlayersAndWaypointsAheadOfLavaFlood() {
        List<EspBridge.Item> items = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            items.add(new EspBridge.Item(
                0.5f, 0.5f, 0.05f, 0.05f, "#FF5500", "Lava", "lava", 4.0 + i
            ));
        }
        items.add(new EspBridge.Item(0.4f, 0.4f, 0.1f, 0.2f, "#55CCFF", "Cow", "mob", 25.0));
        items.add(new EspBridge.Item(0.4f, 0.4f, 0.1f, 0.1f, "#FFEE55", "Golden Apple x12", "item", 16.0));
        items.add(new EspBridge.Item(0.3f, 0.3f, 0.1f, 0.1f, "#00EEFF", "Diamond Ore", "block", 900.0));
        items.add(new EspBridge.Item(0.3f, 0.3f, 0.1f, 0.1f, "#FFAA00", "Double Chest", "storage", 400.0));
        items.add(new EspBridge.Item(0.2f, 0.2f, 0.1f, 0.2f, "#FF5555", "Creeper", "hostile", 100.0));
        items.add(new EspBridge.Item(0.5f, 0.5f, 0.08f, 0.18f, "#00FF88", "Steve", "player", 2500.0));
        items.add(new EspBridge.Item(0.6f, 0.4f, 0.06f, 0.14f, "#FF66FF", "Scene 1", "waypoint", 10_000.0));

        EspBridge.sortItemsByPriority(items);

        // Tier 0: Steve (distSq=2500) then Scene 1 (distSq=10000)
        assertEquals("player", items.get(0).kind());
        assertEquals("Steve", items.get(0).label());
        assertEquals("waypoint", items.get(1).kind());
        assertEquals("Scene 1", items.get(1).label());
        // Tier 1: hostile
        assertEquals("hostile", items.get(2).kind());
        // Tier 2: storage (400) then block (900)
        assertEquals("storage", items.get(3).kind());
        assertEquals("block", items.get(4).kind());
        // Tier 3: item (16) then mob (25)
        assertEquals("item", items.get(5).kind());
        assertEquals("mob", items.get(6).kind());
        // Tier 4: lava last
        assertEquals("lava", items.get(7).kind());
        assertEquals("lava", items.get(199).kind());
    }

    @Test
    void jsonV22SerializationIncludesHeldItemWaypoints3dCornersAndTrails() {
        float[] corners = new float[16];
        for (int i = 0; i < 16; i++) corners[i] = i * 0.05f;
        float[] edges = new float[]{0.1f, 0.2f, 0.3f, 0.4f};

        String held = EspBridge.formatHeldItems("Mace", "Totem of Undying");
        assertEquals("Mace | Totem", held);
        assertEquals("Diamond Sword", EspBridge.formatHeldItems("Diamond Sword", ""));
        assertNull(EspBridge.formatHeldItems("", null));

        EspBridge.Item player = new EspBridge.Item(
            0.42f, 0.35f, 0.08f, 0.16f, "#00FF88", "Steve", "player",
            144.0, 12, 18.5f, 20.0f, corners, null, held
        );
        EspBridge.Item waypoint = new EspBridge.Item(
            0.60f, 0.30f, 0.05f, 0.12f, "#FF66FF", "Scene 1 Cue", "waypoint",
            1444.0, 38, -1f, -1f, corners, null, null
        );
        EspBridge.Item nearChest = new EspBridge.Item(
            0.1f, 0.2f, 0.3f, 0.4f, "#FFAA00", "Double Chest", "storage",
            4.0, 2, -1f, -1f, null, edges
        );
        EspBridge.Item flatMob = new EspBridge.Item(
            0.5f, 0.5f, 0.05f, 0.1f, "#FF5555", "Zombie", "hostile",
            81.0, 9, 14.0f, 20.0f, null, null
        );
        EspBridge.Trail trail = new EspBridge.Trail(
            "#00FFFF",
            new float[]{0.5f, 0.52f, 0.55f, 0.44f},
            new float[]{0.55f, 0.44f},
            "Pearl 24m"
        );

        String json = EspBridge.serializeJson(
            12345L, 1732700000000L, List.of(player, waypoint, nearChest, flatMob), 200, List.of(trail)
        );
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();

        assertEquals(12345L, root.get("pid").getAsLong());
        assertEquals(1732700000000L, root.get("ts").getAsLong());

        JsonArray items = root.getAsJsonArray("items");
        assertEquals(4, items.size());

        JsonObject jPlayer = items.get(0).getAsJsonObject();
        assertEquals("Steve", jPlayer.get("l").getAsString());
        assertEquals("player", jPlayer.get("k").getAsString());
        assertEquals("Mace | Totem", jPlayer.get("it").getAsString());
        assertEquals(12, jPlayer.get("d").getAsInt());
        assertEquals(18.5f, jPlayer.get("hp").getAsFloat(), 0.01f);
        assertEquals(20.0f, jPlayer.get("mhp").getAsFloat(), 0.01f);
        assertEquals(16, jPlayer.getAsJsonArray("p").size());
        assertFalse(jPlayer.has("e"));

        JsonObject jWaypoint = items.get(1).getAsJsonObject();
        assertEquals("Scene 1 Cue", jWaypoint.get("l").getAsString());
        assertEquals("waypoint", jWaypoint.get("k").getAsString());
        assertEquals("#FF66FF", jWaypoint.get("c").getAsString());
        assertEquals(38, jWaypoint.get("d").getAsInt());
        assertFalse(jWaypoint.has("it"));
        assertFalse(jWaypoint.has("hp"));

        JsonObject jChest = items.get(2).getAsJsonObject();
        assertFalse(jChest.has("p"));
        assertEquals(4, jChest.getAsJsonArray("e").size());
        assertFalse(jChest.has("hp"));

        JsonObject jMob = items.get(3).getAsJsonObject();
        assertFalse(jMob.has("p"));
        assertFalse(jMob.has("e"));
        assertEquals(14.0f, jMob.get("hp").getAsFloat(), 0.01f);

        JsonArray trails = root.getAsJsonArray("trails");
        assertEquals(1, trails.size());
        JsonObject jTrail = trails.get(0).getAsJsonObject();
        assertEquals("#00FFFF", jTrail.get("c").getAsString());
        assertEquals(4, jTrail.getAsJsonArray("pts").size());
        assertEquals(2, jTrail.getAsJsonArray("hit").size());
        assertEquals("Pearl 24m", jTrail.get("hl").getAsString());
    }

    @Test
    void boundedJsonNeverExceedsMaxUdpBytes() {
        float[] corners = new float[16];
        List<EspBridge.Item> many = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            many.add(new EspBridge.Item(
                0.1f, 0.1f, 0.2f, 0.2f, "#00EEFF", "Diamond Ore " + i, "block",
                i, i, -1f, -1f, corners, null
            ));
        }
        String bounded = EspBridge.serializeBoundedJson(1L, 2L, many, 400, List.of(), 10_000);
        assertTrue(bounded.getBytes(StandardCharsets.UTF_8).length <= 10_000);
        assertTrue(JsonParser.parseString(bounded).isJsonObject());
    }

    @Test
    void espConfigParsesAll21KeysWaypointsClampsAndHandlesMalformedJson(@TempDir Path tmpDir) throws Exception {
        String customJson = """
            {
              "espEnabled": false,
              "box3d": false,
              "showPlayers": true,
              "showHostiles": false,
              "showPassives": false,
              "showItems": true,
              "entityFilter": " Zombie , villager ",
              "nametags": false,
              "showStorage": false,
              "blockEsp": true,
              "blockIds": "diamond_ore,gold_ore",
              "blockRadius": 500,
              "trajectories": false,
              "autoSwapTool": true,
              "blockLabels": false,
              "lavaEsp": true,
              "hitboxExpand": 0.45,
              "hitboxPlayersOnly": false,
              "tracers": true,
              "showHeldItem": false,
              "waypoints": "Scene1:100,64,-200;Boss:0,70.5,0:#ff55ff\\nBrokenEntry;NoCoords:;BadNum:1,x,3"
            }
            """;

        EspConfig cfg = EspConfig.parseJson(customJson);
        assertNotNull(cfg);
        assertFalse(cfg.espEnabled());
        assertFalse(cfg.box3d());
        assertTrue(cfg.showPlayers());
        assertFalse(cfg.showHostiles());
        assertFalse(cfg.showPassives());
        assertTrue(cfg.showItems());
        assertFalse(cfg.nametags());
        assertFalse(cfg.showStorage());
        assertTrue(cfg.blockEsp());
        assertEquals("diamond_ore,gold_ore", cfg.blockIds());
        assertEquals(EspConfig.MAX_BLOCK_RADIUS, cfg.blockRadius());
        assertFalse(cfg.trajectories());
        assertTrue(cfg.autoSwapTool());
        assertFalse(cfg.blockLabels());
        assertTrue(cfg.lavaEsp());
        assertEquals(0.45f, cfg.hitboxExpand(), 1e-5f);
        assertFalse(cfg.hitboxPlayersOnly());
        assertTrue(cfg.tracers());
        assertFalse(cfg.showHeldItem());

        List<EspConfig.Waypoint> wps = cfg.waypointsList();
        assertEquals(2, wps.size());
        assertEquals("Scene1", wps.get(0).label());
        assertEquals(100.0, wps.get(0).x(), 1e-6);
        assertEquals(64.0, wps.get(0).y(), 1e-6);
        assertEquals(-200.0, wps.get(0).z(), 1e-6);
        assertEquals("#FF66FF", wps.get(0).color());

        assertEquals("Boss", wps.get(1).label());
        assertEquals(0.0, wps.get(1).x(), 1e-6);
        assertEquals(70.5, wps.get(1).y(), 1e-6);
        assertEquals(0.0, wps.get(1).z(), 1e-6);
        assertEquals("#FF55FF", wps.get(1).color());

        assertTrue(cfg.matchesEntityFilter("zombie", "Zombie"));
        assertTrue(cfg.matchesEntityFilter("iron_golem", "Big Villager Guard"));
        assertFalse(cfg.matchesEntityFilter("skeleton", "Skeleton"));

        // Clamp checks for radius and hitboxExpand
        EspConfig clamped = EspConfig.parseJson("{\"blockRadius\": 4, \"hitboxExpand\": 9.5}");
        assertNotNull(clamped);
        assertEquals(EspConfig.MIN_BLOCK_RADIUS, clamped.blockRadius());
        assertEquals(EspConfig.MAX_HITBOX_EXPAND, clamped.hitboxExpand(), 1e-5f);
        assertTrue(clamped.blockLabels());
        assertTrue(clamped.showHeldItem());
        assertFalse(clamped.tracers());

        EspConfig negExpand = EspConfig.parseJson("{\"hitboxExpand\": -0.5}");
        assertNotNull(negExpand);
        assertEquals(EspConfig.MIN_HITBOX_EXPAND, negExpand.hitboxExpand(), 1e-5f);

        // Volatile get() returns non-null immediately without throwing
        assertNotNull(EspConfig.get());

        // Invalid JSON keeps fallback
        Path badFile = tmpDir.resolve("bad.json");
        Files.writeString(badFile, "{not valid json", StandardCharsets.UTF_8);
        assertSame(cfg, EspConfig.loadFromPath(badFile, cfg));
    }

    @Test
    void autoSwapToolSkipsNearlyBrokenToolsAndGuardsSwords() {
        double brokenPick = AutoSwapTool.scoreTool(true, 8.0f, 1561, 1560, false);
        double healthyPick = AutoSwapTool.scoreTool(true, 6.0f, 250, 100, false);
        double wrongFastTool = AutoSwapTool.scoreTool(false, 9.0f, 1561, 0, false);

        assertTrue(brokenPick < 0.0, "Tool with <= 1 durability remaining should be skipped");
        assertTrue(healthyPick > wrongFastTool, "Correct tool for drops should beat non-matching tool");

        // Sword guard: reject sword on leaves/dirt (speed 1.5, not correct for drops)
        double swordOnLeaves = AutoSwapTool.scoreTool(false, 1.5f, 1561, 0, true);
        assertTrue(swordOnLeaves < 0.0, "Sword must be rejected on leaves/dirt");

        // Accept sword on cobweb (correctForDrops=true, speed 15.0) and bamboo (speed >= 10.0)
        double swordOnCobweb = AutoSwapTool.scoreTool(true, 15.0f, 1561, 0, true);
        double swordOnBamboo = AutoSwapTool.scoreTool(false, 15.0f, 1561, 0, true);
        assertTrue(swordOnCobweb > 10_000.0, "Sword must be accepted on cobweb");
        assertTrue(swordOnBamboo >= 15.0, "Sword must be accepted on bamboo");
    }

    @Test
    void blockScannerOrePaletteCoversAllTwelveFamiliesAndLava() {
        assertEquals("#FF5500", BlockScanner.colorForBlockPath("lava"));
        assertEquals("#00EEFF", BlockScanner.colorForBlockPath("deepslate_diamond_ore"));
        assertEquals("#FF6633", BlockScanner.colorForBlockPath("ancient_debris"));
        assertEquals("#33FF66", BlockScanner.colorForBlockPath("emerald_ore"));
        assertEquals("#FFD700", BlockScanner.colorForBlockPath("deepslate_gold_ore"));
        assertEquals("#D8AF93", BlockScanner.colorForBlockPath("deepslate_iron_ore"));
        assertEquals("#E87C56", BlockScanner.colorForBlockPath("copper_ore"));
        assertEquals("#3366FF", BlockScanner.colorForBlockPath("lapis_ore"));
        assertEquals("#FF2222", BlockScanner.colorForBlockPath("deepslate_redstone_ore"));
        assertEquals("#666677", BlockScanner.colorForBlockPath("coal_ore"));
        assertEquals("#F0EAE1", BlockScanner.colorForBlockPath("nether_quartz_ore"));
        assertEquals("#B366FF", BlockScanner.colorForBlockPath("budding_amethyst"));
        assertEquals("#FF8844", BlockScanner.colorForBlockPath("trial_spawner"));
        assertEquals("#CC66FF", BlockScanner.colorForBlockPath("spawner"));
    }

    @Test
    void hitboxClipExpandedHitsSideMarginAndRespectsInsideFlag() {
        AABB target = new AABB(-0.3, 0.0, -5.3, 0.3, 1.8, -4.7);
        Vec3 eye = new Vec3(0.0, 1.2, 0.0);
        Vec3 offAxisEnd = new Vec3(0.8, 1.2, -6.0);
        assertNull(HitboxExpand.clipExpanded(target, 0.0, eye, offAxisEnd, true));

        Vec3 expandedHit = HitboxExpand.clipExpanded(target, 1.0, eye, offAxisEnd, true);
        assertNotNull(expandedHit, "Expanded margin (+1.0) must hit off-axis ray at 0.8m offset");
        assertTrue(expandedHit.z > -4.7, "Expanded front face extends closer than vanilla box");

        Vec3 closeEye = new Vec3(0.0, 1.2, -4.2);
        Vec3 closeEnd = new Vec3(0.0, 1.2, -7.2);
        assertEquals(closeEye, HitboxExpand.clipExpanded(target, 1.0, closeEye, closeEnd, true));
        assertNull(HitboxExpand.clipExpanded(target, 1.0, closeEye, closeEnd, false));

        Vec3 lookForward = new Vec3(0.0, 0.0, -1.0);
        assertTrue(HitboxExpand.canPickInside(target, closeEye, lookForward, Double.POSITIVE_INFINITY));
        assertFalse(HitboxExpand.canPickInside(target, closeEye, new Vec3(0.0, 0.0, 1.0), Double.POSITIVE_INFINITY));
        assertFalse(HitboxExpand.canPickInside(target, closeEye, lookForward, 0.1));
        assertTrue(HitboxExpand.canPickInside(target, new Vec3(0.0, 1.0, -5.0), new Vec3(0.0, 0.0, 1.0), 0.0));

        assertFalse(HitboxExpand.affects(null, null, EspConfig.DEFAULTS));
    }
}
