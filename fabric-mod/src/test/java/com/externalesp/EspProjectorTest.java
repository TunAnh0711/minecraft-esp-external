package com.externalesp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
    void trajectorySimulationFlagResetsCleanly() {
        assertFalse(TrajectoryPredictor.isSimulating());
        boolean inside = TrajectoryPredictor.runIsolatedSimulation(TrajectoryPredictor::isSimulating);
        assertTrue(inside);
        assertFalse(TrajectoryPredictor.isSimulating());

        assertThrows(IllegalStateException.class, () ->
            TrajectoryPredictor.runIsolatedSimulation(() -> {
                assertTrue(TrajectoryPredictor.isSimulating());
                throw new IllegalStateException("boom");
            })
        );
        assertFalse(TrajectoryPredictor.isSimulating(), "Simulation flag must reset even on exception");
    }

    @Test
    void fixedPointFormattersHandleZerosPositivesAndNegatives() {
        assertEquals("0.0000", EspBridge.fmt4(0.0f));
        assertEquals("0.0000", EspBridge.fmt4(-0.0f));
        assertEquals("1.0000", EspBridge.fmt4(1.0f));
        assertEquals("-0.0523", EspBridge.fmt4(-0.0523f));
        assertEquals("-0.0500", EspBridge.fmt4(-0.05f));
        assertEquals("-0.0005", EspBridge.fmt4(-0.0005f));
        assertEquals("-12.3456", EspBridge.fmt4(-12.3456f));
        assertEquals("0.0000", EspBridge.fmt4(Float.NaN));

        assertEquals("0.0", EspBridge.fmt1(0.0f));
        assertEquals("0.0", EspBridge.fmt1(-0.0f));
        assertEquals("1.0", EspBridge.fmt1(1.0f));
        assertEquals("18.5", EspBridge.fmt1(18.5f));
        assertEquals("-0.1", EspBridge.fmt1(-0.1f));
        assertEquals("-2.5", EspBridge.fmt1(-2.49f));
    }

    @Test
    void priorityTierSortingPreservesPlayersAndWaypointsOverLavaFlood() {
        List<EspBridge.Item> items = new ArrayList<>();
        // 250 close lava blocks (distSq = 1..250)
        for (int i = 1; i <= 250; i++) {
            items.add(new EspBridge.Item(0.5f, 0.5f, 0.05f, 0.05f, "#FF5500", "Lava", "lava", i));
        }
        // Distant waypoint, player, hostile, and storage
        items.add(new EspBridge.Item(0.5f, 0.5f, 0.05f, 0.1f, "#FFAA00", "Double Chest", "storage", 1600.0));
        items.add(new EspBridge.Item(0.5f, 0.5f, 0.05f, 0.1f, "#FF5555", "Creeper", "hostile", 2500.0));
        items.add(new EspBridge.Item(0.5f, 0.5f, 0.05f, 0.1f, "#00FF88", "Alex", "player", 10_000.0));
        items.add(new EspBridge.Item(0.5f, 0.5f, 0.05f, 0.1f, "#FF66FF", "Scene1", "waypoint", 40_000.0));

        EspBridge.sortByPriority(items);
        List<EspBridge.Item> sliced = items.subList(0, EspBridge.MAX_ITEMS);

        // Tier 0: Alex (distSq=10000) then Scene1 (distSq=40000)
        assertEquals("Alex", sliced.get(0).label());
        assertEquals("Scene1", sliced.get(1).label());
        // Tier 1: Creeper
        assertEquals("Creeper", sliced.get(2).label());
        // Tier 2: Double Chest
        assertEquals("Double Chest", sliced.get(3).label());
        // Remaining 196 slots filled by nearest lava blocks
        assertEquals("lava", sliced.get(4).kind());
        assertEquals(1.0, sliced.get(4).distSq(), 1e-6);
        assertEquals(EspBridge.MAX_ITEMS, sliced.size());
    }

    @Test
    void blockScannerColorPaletteCoversAllTwelveOreFamilies() {
        assertEquals("#D8AF93", BlockScanner.colorForBlockPath("deepslate_iron_ore"));
        assertEquals("#E87C56", BlockScanner.colorForBlockPath("copper_ore"));
        assertEquals("#3366FF", BlockScanner.colorForBlockPath("lapis_ore"));
        assertEquals("#FF2222", BlockScanner.colorForBlockPath("deepslate_redstone_ore"));
        assertEquals("#666677", BlockScanner.colorForBlockPath("coal_ore"));
        assertEquals("#F0EAE1", BlockScanner.colorForBlockPath("nether_quartz_ore"));
        assertEquals("#B366FF", BlockScanner.colorForBlockPath("budding_amethyst"));
        assertEquals("#FF8844", BlockScanner.colorForBlockPath("trial_spawner"));
        assertEquals("#CC66FF", BlockScanner.colorForBlockPath("spawner"));
        assertEquals("#00EEFF", BlockScanner.colorForBlockPath("diamond_ore"));
        assertEquals("#FF6633", BlockScanner.colorForBlockPath("ancient_debris"));
        assertEquals("#33FF66", BlockScanner.colorForBlockPath("emerald_ore"));
        assertEquals("#FFD700", BlockScanner.colorForBlockPath("gold_ore"));
        assertEquals(BlockScanner.LAVA_COLOR, BlockScanner.colorForBlockPath("lava"));
    }

    @Test
    void jsonV22SerializationIncludesHeldItemWaypoints3dCornersClippedEdgesHealthAndTrails() {
        float[] corners = new float[16];
        for (int i = 0; i < 16; i++) corners[i] = i * 0.05f;
        float[] edges = new float[]{0.1f, 0.2f, 0.3f, 0.4f};

        EspBridge.Item player = new EspBridge.Item(
            0.42f, 0.35f, 0.08f, 0.16f, "#00FF88", "Steve", "player",
            144.0, 12, 18.5f, 20.0f, corners, null, "Diamond Sword | Totem"
        );
        EspBridge.Item waypoint = new EspBridge.Item(
            0.60f, 0.28f, 0.04f, 0.09f, "#FF55FF", "Boss", "waypoint",
            1600.0, 40, -1f, -1f, corners, null, null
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
            12345L, 1732700000000L,
            List.of(player, waypoint, nearChest, flatMob), 200, List.of(trail)
        );
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();

        assertEquals(12345L, root.get("pid").getAsLong());
        assertEquals(1732700000000L, root.get("ts").getAsLong());

        JsonArray items = root.getAsJsonArray("items");
        assertEquals(4, items.size());

        JsonObject jPlayer = items.get(0).getAsJsonObject();
        assertEquals("Steve", jPlayer.get("l").getAsString());
        assertEquals("player", jPlayer.get("k").getAsString());
        assertEquals(12, jPlayer.get("d").getAsInt());
        assertEquals(18.5f, jPlayer.get("hp").getAsFloat(), 0.01f);
        assertEquals(20.0f, jPlayer.get("mhp").getAsFloat(), 0.01f);
        assertEquals("Diamond Sword | Totem", jPlayer.get("it").getAsString());
        assertEquals(16, jPlayer.getAsJsonArray("p").size());
        assertFalse(jPlayer.has("e"));

        JsonObject jWaypoint = items.get(1).getAsJsonObject();
        assertEquals("Boss", jWaypoint.get("l").getAsString());
        assertEquals("waypoint", jWaypoint.get("k").getAsString());
        assertEquals("#FF55FF", jWaypoint.get("c").getAsString());
        assertEquals(40, jWaypoint.get("d").getAsInt());
        assertFalse(jWaypoint.has("it"));
        assertFalse(jWaypoint.has("hp"));

        JsonObject jChest = items.get(2).getAsJsonObject();
        assertEquals("Double Chest", jChest.get("l").getAsString());
        assertFalse(jChest.has("p"));
        assertEquals(4, jChest.getAsJsonArray("e").size());
        assertFalse(jChest.has("hp"));
        assertFalse(jChest.has("it"));

        JsonObject jMob = items.get(3).getAsJsonObject();
        assertFalse(jMob.has("p"));
        assertFalse(jMob.has("e"));
        assertEquals(14.0f, jMob.get("hp").getAsFloat(), 0.01f);

        assertEquals("Diamond Sword | Totem", EspBridge.formatHeldItems("Diamond Sword", "Totem of Undying"));
        assertEquals("Mace", EspBridge.formatHeldItems("Mace", ""));
        assertEquals("Totem", EspBridge.formatHeldItems("", "Totem of Undying"));
        assertEquals("", EspBridge.formatHeldItems("", ""));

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
              "lavaEsp": true,
              "hitboxExpand": 0.4,
              "hitboxPlayersOnly": false,
              "blockLabels": false,
              "tracers": true,
              "showHeldItem": false,
              "waypoints": "Scene1:100,64,-200;Boss:0,70,0:#FF55FF\\nBadEntry;NoColor:1,2,3:#GGGGGG;CamA:-12.5,80.5,42.25:#00ff88"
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
        assertTrue(cfg.lavaEsp());
        assertEquals(0.4f, cfg.hitboxExpand(), 1e-4f);
        assertFalse(cfg.hitboxPlayersOnly());
        assertFalse(cfg.blockLabels());
        assertTrue(cfg.tracers());
        assertFalse(cfg.showHeldItem());

        List<EspConfig.Waypoint> wps = cfg.waypointsList();
        assertEquals(3, wps.size());
        assertEquals(new EspConfig.Waypoint("Scene1", 100.0, 64.0, -200.0, "#FF66FF"), wps.get(0));
        assertEquals(new EspConfig.Waypoint("Boss", 0.0, 70.0, 0.0, "#FF55FF"), wps.get(1));
        assertEquals(new EspConfig.Waypoint("CamA", -12.5, 80.5, 42.25, "#00FF88"), wps.get(2));

        assertTrue(cfg.matchesEntityFilter("zombie", "Zombie"));
        assertTrue(cfg.matchesEntityFilter("iron_golem", "Big Villager Guard"));
        assertFalse(cfg.matchesEntityFilter("skeleton", "Skeleton"));

        // Defaults for v2.2 keys when omitted
        EspConfig low = EspConfig.parseJson("{\"blockRadius\": 4}");
        assertNotNull(low);
        assertEquals(EspConfig.MIN_BLOCK_RADIUS, low.blockRadius());
        assertTrue(low.espEnabled());
        assertTrue(low.blockLabels());
        assertFalse(low.tracers());
        assertTrue(low.showHeldItem());
        assertEquals("", low.waypoints());
        assertTrue(low.waypointsList().isEmpty());

        Path badFile = tmpDir.resolve("bad.json");
        Files.writeString(badFile, "{not valid json", StandardCharsets.UTF_8);
        assertSame(cfg, EspConfig.loadFromPath(badFile, cfg));
    }

    @Test
    void autoSwapToolSkipsNearlyBrokenToolsAndGuardsSwordsOnLeavesVsCobweb() {
        double brokenPick = AutoSwapTool.scoreTool(true, 8.0f, 1561, 1560);
        double healthyPick = AutoSwapTool.scoreTool(true, 6.0f, 250, 100);
        double wrongFastTool = AutoSwapTool.scoreTool(false, 9.0f, 1561, 0);

        assertTrue(brokenPick < 0.0, "Tool with <= 1 durability remaining should be skipped");
        assertTrue(healthyPick > wrongFastTool, "Correct tool for drops should beat non-matching tool");

        // Sword on leaves (destroySpeed = 1.5f, correctForDrops = false) -> rejected (< 0)
        double swordOnLeaves = AutoSwapTool.scoreTool(false, 1.5f, 1561, 0, true);
        assertTrue(swordOnLeaves < 0.0, "Sword must be rejected on leaves (speed 1.5, not correct for drops)");

        // Sword on cobweb (destroySpeed = 15.0f, correctForDrops = true) -> accepted (> 10000)
        double swordOnCobweb = AutoSwapTool.scoreTool(true, 15.0f, 1561, 0, true);
        assertTrue(swordOnCobweb > 10_000.0, "Sword must be accepted on cobweb");

        // Sword on bamboo (destroySpeed >= 10.0f, correctForDrops = false) -> accepted (>= 10.0)
        double swordOnBamboo = AutoSwapTool.scoreTool(false, 60.0f, 1561, 0, true);
        assertTrue(swordOnBamboo >= 60.0, "Sword must be accepted on fast-breakable blocks like bamboo");

        // Efficiency V Iron Pickaxe (6 + 26 = 32) beats unenchanted Diamond Pickaxe (8)
        double effIron = AutoSwapTool.scoreTool(true, 6.0f, 250, 0, false, 5, 0);
        double plainDiamond = AutoSwapTool.scoreTool(true, 8.0f, 1561, 0, false, 0, 0);
        assertTrue(effIron > plainDiamond, "Efficiency V iron pickaxe must outscore unenchanted diamond pickaxe");

        // Fortune/Silk Touch breaks ties between equal-speed matching tools
        double plainPick = AutoSwapTool.scoreTool(true, 8.0f, 1561, 0, false, 5, 0);
        double fortunePick = AutoSwapTool.scoreTool(true, 8.0f, 1561, 0, false, 5, 3);
        assertTrue(fortunePick > plainPick, "Fortune/Silk Touch pickaxe must win tie-breaker over plain pickaxe");
    }

    @Test
    void trajectorySupportsWindChargePotionPitchOffsetAndMultishotSpread() {
        // Potion launched horizontally (pitch 0) with -20 deg offset launches upward (+Y)
        Vec3 potionVel = TrajectoryPredictor.launchVelocity(0.0f, 0.0f, -20.0f, 0.5);
        assertTrue(potionVel.y > 0.15, "Splash potion -20 deg pitch offset must launch upward, got " + potionVel.y);
        assertEquals(0.5, potionVel.length(), 1e-6);

        // Wind charge with zero gravity and zero drag travels straight
        Vec3 windVel = TrajectoryPredictor.launchVelocity(0.0f, 0.0f, 1.5);
        TrajectoryPredictor.FreeArcResult windArc = TrajectoryPredictor.simulateFreeArc(
            new Vec3(0.0, 10.0, 0.0), windVel, 0.0, 1.0, 20, 0.0
        );
        assertEquals(10.0, windArc.hitPos().y, 1e-6, "Wind charge must stay level under zero gravity");
        assertEquals(30.0, windArc.hitPos().z, 1e-4, "Wind charge should travel 1.5 * 20 = 30 blocks in 20 ticks");

        // Multishot yaw spread diverges symmetrically left and right of center
        Vec3 left = TrajectoryPredictor.launchVelocity(-TrajectoryPredictor.MULTISHOT_SPREAD_DEG, 0.0f, 3.15);
        Vec3 right = TrajectoryPredictor.launchVelocity(TrajectoryPredictor.MULTISHOT_SPREAD_DEG, 0.0f, 3.15);
        assertEquals(-left.x, right.x, 1e-6);
        assertEquals(left.z, right.z, 1e-6);
    }

    @Test
    void utf8ByteLengthMatchesJdkAndChunkKeyPacksSignedCoordsDistinctly() {
        String sample = "Steve [S] • Kim cương 💎 12m";
        assertEquals(sample.getBytes(StandardCharsets.UTF_8).length, EspBridge.utf8ByteLength(sample));
        assertEquals(0, EspBridge.utf8ByteLength(""));

        long k1 = BlockScanner.packChunkKey(-1, -1);
        long k2 = BlockScanner.packChunkKey(-1, 0);
        long k3 = BlockScanner.packChunkKey(0, -1);
        long k4 = BlockScanner.packChunkKey(1, 1);
        assertNotEquals(k1, k2);
        assertNotEquals(k1, k3);
        assertNotEquals(k2, k3);
        assertNotEquals(k1, k4);
    }

    @Test
    void combatWeaponPrioritizesAxeOverSwordAndAutoShieldDetectsIncomingProjectiles() {
        double woodenAxe = AutoSwapTool.scoreWeapon(true, false, 7.0, 59, 0);
        double netheriteSword = AutoSwapTool.scoreWeapon(false, true, 8.0, 2031, 0);
        double brokenAxe = AutoSwapTool.scoreWeapon(true, false, 9.0, 1561, 1560);
        double diamondAxe = AutoSwapTool.scoreWeapon(true, false, 9.0, 1561, 0);

        assertTrue(woodenAxe > netheriteSword, "Any healthy Axe must outscore any Sword");
        assertTrue(diamondAxe > woodenAxe, "Higher damage Axe must outscore weaker Axe");
        assertTrue(brokenAxe < 0.0, "Nearly broken Axe (<= 1 durability) must be skipped");

        Vec3 playerCenter = new Vec3(0.0, 1.0, 0.0);
        assertTrue(AutoShield.isProjectileThreat(
            new Vec3(0.0, 1.2, -10.0), new Vec3(0.0, -0.02, 1.5), playerCenter
        ), "Incoming arrow heading straight toward player must trigger AutoShield");
        assertFalse(AutoShield.isProjectileThreat(
            new Vec3(0.0, 1.2, -10.0), new Vec3(0.0, 0.0, -1.5), playerCenter
        ), "Arrow flying away from player must NOT trigger AutoShield");
        assertFalse(AutoShield.isProjectileThreat(
            new Vec3(5.0, 1.2, -10.0), new Vec3(0.0, 0.0, 1.5), playerCenter
        ), "Arrow passing 5 blocks to the side must NOT trigger AutoShield");
    }
}
