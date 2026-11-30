package com.externalesp;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.minecraft.world.level.block.entity.DropperBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.SmokerBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class EspBridge {
    private static final long MIN_INTERVAL_NS = 1_000_000_000L / 120L;
    private static final int MAX_ITEMS = 200;
    private static final int MAX_UDP_BYTES = 60_000;
    public static final int MAX_TRAILS = 16;
    private static final int MAX_TRAIL_FLOATS = 512;
    public static final int PROTOCOL_VERSION = 2;
    private static final double STORAGE_RADIUS = 64.0;
    private static final double STORAGE_RADIUS_SQ = STORAGE_RADIUS * STORAGE_RADIUS;
    private static final int STORAGE_CHUNK_RADIUS = 4;
    private static final double MAX_WAYPOINT_DIST = 10_000.0;
    private static final double MAX_WAYPOINT_DIST_SQ = MAX_WAYPOINT_DIST * MAX_WAYPOINT_DIST;

    private static final long PID = ProcessHandle.current().pid();
    private static final int PORT = Integer.getInteger("externalEsp.port", 42069);
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static final Comparator<Item> ITEM_PRIORITY_ORDER = Comparator
        .comparingInt((Item i) -> priorityTier(i.kind()))
        .thenComparingDouble(Item::distSq);

    private static final Matrix4f PROJ_MODEL_VIEW = new Matrix4f();
    private static final List<Item> BUFFER = new ArrayList<>(256);
    private static final List<Trail> TRAIL_BUFFER = new ArrayList<>(16);

    private static DatagramSocket socket;
    private static long lastSendNs;
    private static long frameSeq;
    private static long lastOversizeLogNs;

    private EspBridge() {
    }

    public record Item(
        float x, float y, float w, float h,
        String color, String label, String kind,
        double distSq,
        int distM,
        float hp, float maxHp,
        float[] corners16,
        float[] clippedEdges,
        String heldItem
    ) {
        public Item(
            float x, float y, float w, float h,
            String color, String label, String kind,
            double distSq, int distM, float hp, float maxHp,
            float[] corners16, float[] clippedEdges
        ) {
            this(x, y, w, h, color, label, kind, distSq, distM, hp, maxHp, corners16, clippedEdges, null);
        }

        public Item(float x, float y, float w, float h, String color, String label, String kind, double distSq) {
            this(x, y, w, h, color, label, kind, distSq, -1, -1f, -1f, null, null, null);
        }
    }

    public record Trail(String color, float[] pts, float[] hit, String hitLabel) {
    }

    /**
     * Priority tiers for item budgeting:
     * 0 = waypoint & player, 1 = hostile, 2 = storage & block, 3 = mob & item, 4 = lava.
     */
    public static int priorityTier(String kind) {
        if (kind == null) {
            return 4;
        }
        return switch (kind) {
            case "waypoint", "player" -> 0;
            case "hostile" -> 1;
            case "storage", "block" -> 2;
            case "mob", "item" -> 3;
            default -> 4;
        };
    }

    public static void sortItemsByPriority(List<Item> items) {
        if (items.size() > 1) {
            items.sort(ITEM_PRIORITY_ORDER);
        }
    }

    public static void onRenderLevel(
        Minecraft mc,
        Matrix4fc projectionMatrix,
        Matrix4fc viewRotationMatrix,
        Vec3 cameraPos,
        float partialTicks
    ) {
        if (mc == null || mc.level == null || mc.player == null) {
            return;
        }

        long nowNs = System.nanoTime();
        if (nowNs - lastSendNs < MIN_INTERVAL_NS) {
            return;
        }
        lastSendNs = nowNs;

        EspConfig config = EspConfig.get();
        long nowMs = System.currentTimeMillis();

        if (!config.espEnabled()) {
            sendUdp(serializeJson(PID, nowMs, List.of(), 0, List.of(), PROTOCOL_VERSION, ++frameSeq));
            return;
        }

        PROJ_MODEL_VIEW.set(projectionMatrix).mul(viewRotationMatrix);
        double camX = cameraPos.x;
        double camY = cameraPos.y;
        double camZ = cameraPos.z;

        BUFFER.clear();
        TRAIL_BUFFER.clear();

        collectWaypoints(config, camX, camY, camZ);
        collectEntities(mc, config, camX, camY, camZ, partialTicks);
        if (config.showStorage()) {
            collectStorageBlocks(mc.level, mc.player.blockPosition(), config.box3d(), camX, camY, camZ);
        }
        if (config.blockEsp() || config.lavaEsp()) {
            collectCustomBlocks(mc.level, mc.player.blockPosition(), config, camX, camY, camZ);
        }
        if (config.trajectories()) {
            collectTrajectories(mc, camX, camY, camZ, partialTicks);
        }

        sortItemsByPriority(BUFFER);
        int count = Math.min(BUFFER.size(), MAX_ITEMS);

        String json = serializeBoundedJson(PID, nowMs, BUFFER, count, TRAIL_BUFFER, MAX_UDP_BYTES,
            PROTOCOL_VERSION, ++frameSeq);
        sendUdp(json);
    }

    private static void collectWaypoints(EspConfig config, double camX, double camY, double camZ) {
        List<EspConfig.Waypoint> waypoints = config.waypointsList();
        if (waypoints.isEmpty()) {
            return;
        }
        boolean box3d = config.box3d();
        for (EspConfig.Waypoint wp : waypoints) {
            double dx = wp.x() - camX;
            double dy = (wp.y() + 0.9) - camY;
            double dz = wp.z() - camZ;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > MAX_WAYPOINT_DIST_SQ) {
                continue;
            }
            addAabbItem(
                wp.x() - 0.3, wp.y(), wp.z() - 0.3,
                wp.x() + 0.3, wp.y() + 1.8, wp.z() + 0.3,
                wp.color(), wp.label(), "waypoint",
                distSq, box3d, camX, camY, camZ
            );
        }
    }

    private static void collectEntities(
        Minecraft mc,
        EspConfig config,
        double camX, double camY, double camZ,
        float partialTicks
    ) {
        boolean firstPerson = mc.options.getCameraType().isFirstPerson();
        boolean box3d = config.box3d();
        boolean showHeld = config.showHeldItem();
        Entity localPlayer = mc.player;

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (entity == localPlayer && firstPerson) {
                continue;
            }

            String color;
            String kind;
            if (entity instanceof Player) {
                if (!config.showPlayers()) continue;
                color = "#00FF88";
                kind = "player";
            } else if (entity instanceof Monster || entity instanceof Enemy) {
                if (!config.showHostiles()) continue;
                color = "#FF5555";
                kind = "hostile";
            } else if (entity instanceof LivingEntity) {
                if (!config.showPassives()) continue;
                color = "#55CCFF";
                kind = "mob";
            } else {
                if (!config.showItems()) continue;
                color = "#FFEE55";
                kind = "item";
            }

            String name;
            int itemCount = 1;
            if (entity instanceof ItemEntity itemEntity) {
                ItemStack stack = itemEntity.getItem();
                name = stack.getHoverName().getString();
                itemCount = stack.getCount();
            } else {
                name = entity.getDisplayName().getString();
            }
            if (name == null || name.isEmpty()) {
                name = entity.getName().getString();
            }

            String regPath = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).getPath();
            if (!config.matchesEntityFilter(regPath, name)) {
                continue;
            }
            if (itemCount > 1) {
                name = name + " x" + itemCount;
            }

            double ox = Mth.lerp(partialTicks, entity.xOld, entity.getX()) - entity.getX();
            double oy = Mth.lerp(partialTicks, entity.yOld, entity.getY()) - entity.getY();
            double oz = Mth.lerp(partialTicks, entity.zOld, entity.getZ()) - entity.getZ();

            AABB box = entity.getBoundingBox();
            double minX = box.minX + ox;
            double minY = box.minY + oy;
            double minZ = box.minZ + oz;
            double maxX = box.maxX + ox;
            double maxY = box.maxY + oy;
            double maxZ = box.maxZ + oz;

            EspProjector.Rect rect;
            float[] corners16 = null;
            float[] clippedEdges = null;
            if (box3d) {
                EspProjector.ProjectedBox pb = EspProjector.projectAabb3d(
                    PROJ_MODEL_VIEW, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ
                );
                if (pb == null) continue;
                rect = pb.rect();
                corners16 = pb.corners16();
                clippedEdges = pb.clippedEdges();
            } else {
                rect = EspProjector.projectAabb(
                    PROJ_MODEL_VIEW, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ
                );
                if (rect == null) continue;
            }

            double cx = (minX + maxX) * 0.5 - camX;
            double cy = (minY + maxY) * 0.5 - camY;
            double cz = (minZ + maxZ) * 0.5 - camZ;
            double distSq = cx * cx + cy * cy + cz * cz;
            int distM = (int) Math.round(Math.sqrt(distSq));

            float hp = -1f;
            float maxHp = -1f;
            if (entity instanceof LivingEntity living) {
                hp = living.getHealth() + living.getAbsorptionAmount();
                maxHp = living.getMaxHealth();
            }

            String heldItem = null;
            if (showHeld && entity instanceof Player player) {
                ItemStack main = player.getMainHandItem();
                ItemStack off = player.getOffhandItem();
                String mainName = main.isEmpty() ? null : main.getHoverName().getString();
                String offName = off.isEmpty() ? null : off.getHoverName().getString();
                heldItem = formatHeldItems(mainName, offName);
            }

            BUFFER.add(new Item(
                rect.x(), rect.y(), rect.w(), rect.h(),
                color, name, kind,
                distSq, distM, hp, maxHp,
                corners16, clippedEdges,
                heldItem
            ));
        }
    }

    public static String formatHeldItems(String mainName, String offName) {
        String m = shortenItemName(mainName);
        String o = shortenItemName(offName);
        if (m == null && o == null) {
            return null;
        }
        if (m != null && o != null) {
            return m + " | " + o;
        }
        return m != null ? m : o;
    }

    private static String shortenItemName(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.equalsIgnoreCase("Totem of Undying")) {
            return "Totem";
        }
        if (s.length() > 22) {
            return s.substring(0, 22).trim();
        }
        return s;
    }

    private static void collectStorageBlocks(
        ClientLevel level,
        BlockPos playerPos,
        boolean box3d,
        double camX, double camY, double camZ
    ) {
        int pcx = playerPos.getX() >> 4;
        int pcz = playerPos.getZ() >> 4;
        ClientChunkCache chunkSource = level.getChunkSource();

        for (int cx = pcx - STORAGE_CHUNK_RADIUS; cx <= pcx + STORAGE_CHUNK_RADIUS; cx++) {
            for (int cz = pcz - STORAGE_CHUNK_RADIUS; cz <= pcz + STORAGE_CHUNK_RADIUS; cz++) {
                LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
                if (chunk == null) {
                    continue;
                }
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    String shortName = storageBlockName(be);
                    if (shortName == null) {
                        continue;
                    }

                    BlockPos pos = be.getBlockPos();
                    BlockState state = be.getBlockState();

                    double minX;
                    double minY;
                    double minZ;
                    double maxX;
                    double maxY;
                    double maxZ;

                    if (be instanceof ChestBlockEntity && state.getBlock() instanceof ChestBlock && state.hasProperty(ChestBlock.TYPE)) {
                        ChestType type = state.getValue(ChestBlock.TYPE);
                        if (type == ChestType.RIGHT) {
                            BlockPos otherPos = pos.relative(ChestBlock.getConnectedDirection(state));
                            int ocx = otherPos.getX() >> 4;
                            int ocz = otherPos.getZ() >> 4;
                            if (Math.abs(ocx - pcx) <= STORAGE_CHUNK_RADIUS && Math.abs(ocz - pcz) <= STORAGE_CHUNK_RADIUS) {
                                LevelChunk otherChunk = chunkSource.getChunkNow(ocx, ocz);
                                if (otherChunk != null) {
                                    BlockState otherState = otherChunk.getBlockState(otherPos);
                                    if (otherState.is(state.getBlock())
                                        && otherState.hasProperty(ChestBlock.TYPE)
                                        && otherState.getValue(ChestBlock.TYPE) == ChestType.LEFT) {
                                        continue;
                                    }
                                }
                            }
                        }

                        AABB b1 = shapeOrUnitBounds(level, pos, state);
                        minX = pos.getX() + b1.minX;
                        minY = pos.getY() + b1.minY;
                        minZ = pos.getZ() + b1.minZ;
                        maxX = pos.getX() + b1.maxX;
                        maxY = pos.getY() + b1.maxY;
                        maxZ = pos.getZ() + b1.maxZ;

                        if (type == ChestType.LEFT) {
                            BlockPos otherPos = pos.relative(ChestBlock.getConnectedDirection(state));
                            LevelChunk otherChunk = chunkSource.getChunkNow(otherPos.getX() >> 4, otherPos.getZ() >> 4);
                            if (otherChunk != null) {
                                BlockState otherState = otherChunk.getBlockState(otherPos);
                                if (otherState.is(state.getBlock())
                                    && otherState.hasProperty(ChestBlock.TYPE)
                                    && otherState.getValue(ChestBlock.TYPE) == ChestType.RIGHT) {
                                    AABB b2 = shapeOrUnitBounds(level, otherPos, otherState);
                                    minX = Math.min(minX, otherPos.getX() + b2.minX);
                                    minY = Math.min(minY, otherPos.getY() + b2.minY);
                                    minZ = Math.min(minZ, otherPos.getZ() + b2.minZ);
                                    maxX = Math.max(maxX, otherPos.getX() + b2.maxX);
                                    maxY = Math.max(maxY, otherPos.getY() + b2.maxY);
                                    maxZ = Math.max(maxZ, otherPos.getZ() + b2.maxZ);
                                    shortName = (be instanceof TrappedChestBlockEntity) ? "Double Trapped Chest" : "Double Chest";
                                }
                            }
                        }
                    } else {
                        AABB b = shapeOrUnitBounds(level, pos, state);
                        minX = pos.getX() + b.minX;
                        minY = pos.getY() + b.minY;
                        minZ = pos.getZ() + b.minZ;
                        maxX = pos.getX() + b.maxX;
                        maxY = pos.getY() + b.maxY;
                        maxZ = pos.getZ() + b.maxZ;
                    }

                    double dx = (minX + maxX) * 0.5 - camX;
                    double dy = (minY + maxY) * 0.5 - camY;
                    double dz = (minZ + maxZ) * 0.5 - camZ;
                    double distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > STORAGE_RADIUS_SQ) {
                        continue;
                    }

                    addAabbItem(
                        minX, minY, minZ, maxX, maxY, maxZ,
                        "#FFAA00", shortName, "storage",
                        distSq, box3d, camX, camY, camZ
                    );
                }
            }
        }
    }

    private static void collectCustomBlocks(
        ClientLevel level,
        BlockPos playerPos,
        EspConfig config,
        double camX, double camY, double camZ
    ) {
        boolean box3d = config.box3d();
        List<BlockScanner.FoundBlock> blocks = BlockScanner.getBlocks(level, playerPos, config);
        if (blocks.isEmpty()) {
            return;
        }

        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (BlockScanner.FoundBlock block : blocks) {
            int bx = block.x();
            int by = block.y();
            int bz = block.z();
            mpos.set(bx, by, bz);

            double minX;
            double minY;
            double minZ;
            double maxX;
            double maxY;
            double maxZ;

            if (block.lava()) {
                float fluidH = level.getFluidState(mpos).getHeight(level, mpos);
                double height = Math.max(0.125, Math.min(1.0, fluidH));
                minX = bx;
                minY = by;
                minZ = bz;
                maxX = bx + 1.0;
                maxY = by + height;
                maxZ = bz + 1.0;
            } else {
                BlockState state = level.getBlockState(mpos);
                if (state.is(Blocks.LAVA)) {
                    float fluidH = level.getFluidState(mpos).getHeight(level, mpos);
                    double height = Math.max(0.125, Math.min(1.0, fluidH));
                    minX = bx;
                    minY = by;
                    minZ = bz;
                    maxX = bx + 1.0;
                    maxY = by + height;
                    maxZ = bz + 1.0;
                } else {
                    AABB b = shapeOrUnitBounds(level, mpos, state);
                    minX = bx + b.minX;
                    minY = by + b.minY;
                    minZ = bz + b.minZ;
                    maxX = bx + b.maxX;
                    maxY = by + b.maxY;
                    maxZ = bz + b.maxZ;
                }
            }

            double dx = (minX + maxX) * 0.5 - camX;
            double dy = (minY + maxY) * 0.5 - camY;
            double dz = (minZ + maxZ) * 0.5 - camZ;
            double distSq = dx * dx + dy * dy + dz * dz;

            addAabbItem(
                minX, minY, minZ, maxX, maxY, maxZ,
                block.color(), block.label(),
                block.lava() ? "lava" : "block",
                distSq, box3d, camX, camY, camZ
            );
        }
    }

    private static final AABB UNIT_CUBE = new AABB(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);

    private static AABB shapeOrUnitBounds(ClientLevel level, BlockPos pos, BlockState state) {
        VoxelShape shape = state.getShape(level, pos);
        if (shape != null && !shape.isEmpty()) {
            return shape.bounds();
        }
        return UNIT_CUBE;
    }

    private static void addAabbItem(
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ,
        String color, String label, String kind,
        double distSq, boolean box3d,
        double camX, double camY, double camZ
    ) {
        EspProjector.Rect rect;
        float[] corners16 = null;
        float[] clippedEdges = null;
        if (box3d) {
            EspProjector.ProjectedBox pb = EspProjector.projectAabb3d(
                PROJ_MODEL_VIEW, camX, camY, camZ,
                minX, minY, minZ, maxX, maxY, maxZ
            );
            if (pb == null) return;
            rect = pb.rect();
            corners16 = pb.corners16();
            clippedEdges = pb.clippedEdges();
        } else {
            rect = EspProjector.projectAabb(
                PROJ_MODEL_VIEW, camX, camY, camZ,
                minX, minY, minZ, maxX, maxY, maxZ
            );
            if (rect == null) return;
        }

        int distM = (int) Math.round(Math.sqrt(distSq));
        BUFFER.add(new Item(
            rect.x(), rect.y(), rect.w(), rect.h(),
            color, label, kind,
            distSq, distM, -1f, -1f,
            corners16, clippedEdges,
            null
        ));
    }

    private static void collectTrajectories(Minecraft mc, double camX, double camY, double camZ, float partialTicks) {
        List<TrajectoryPredictor.PredictedTrail> predicted = TrajectoryPredictor.predictAll(mc, partialTicks);
        for (TrajectoryPredictor.PredictedTrail trail : predicted) {
            float[] pts = EspProjector.projectPolyline(PROJ_MODEL_VIEW, camX, camY, camZ, trail.worldPoints());
            if (pts.length < 4) {
                continue;
            }
            float[] hit = EspProjector.projectSinglePoint(PROJ_MODEL_VIEW, camX, camY, camZ, trail.hitPos());
            TRAIL_BUFFER.add(new Trail(trail.color(), pts, hit, trail.hitLabel()));
        }
    }

    private static String storageBlockName(BlockEntity be) {
        if (be instanceof TrappedChestBlockEntity) return "Trapped Chest";
        if (be instanceof ChestBlockEntity) return "Chest";
        if (be instanceof BarrelBlockEntity) return "Barrel";
        if (be instanceof ShulkerBoxBlockEntity) return "Shulker";
        if (be instanceof EnderChestBlockEntity) return "Ender Chest";
        if (be instanceof HopperBlockEntity) return "Hopper";
        if (be instanceof BlastFurnaceBlockEntity) return "Blast Furnace";
        if (be instanceof SmokerBlockEntity) return "Smoker";
        if (be instanceof AbstractFurnaceBlockEntity) return "Furnace";
        if (be instanceof DropperBlockEntity) return "Dropper";
        if (be instanceof DispenserBlockEntity) return "Dispenser";
        if (be instanceof CrafterBlockEntity) return "Crafter";
        if (be instanceof BrewingStandBlockEntity) return "Brewing Stand";
        return null;
    }

    /**
     * Builds a frame that ALWAYS fits in one UDP datagram. Trails are bounded first
     * (count, point count and half the byte budget), then low-priority items are cut.
     * The list is priority-sorted by the caller, so waypoint/player items survive.
     */
    public static String serializeBoundedJson(
        long pid,
        long ts,
        List<Item> items,
        int limit,
        List<Trail> trails,
        int maxBytes
    ) {
        return serializeBoundedJson(pid, ts, items, limit, trails, maxBytes, -1, 0L);
    }

    public static String serializeBoundedJson(
        long pid,
        long ts,
        List<Item> items,
        int limit,
        List<Trail> trails,
        int maxBytes,
        int version,
        long seq
    ) {
        List<Trail> bounded = boundTrails(trails, Math.max(1024, maxBytes / 2));
        int currentLimit = Math.min(limit, items.size());
        String json = serializeJson(pid, ts, items, currentLimit, bounded, version, seq);
        while (currentLimit > 0 && byteLength(json) > maxBytes) {
            currentLimit = Math.max(0, (currentLimit * 3) / 4);
            json = serializeJson(pid, ts, items, currentLimit, bounded, version, seq);
        }
        if (byteLength(json) > maxBytes) {
            // Last resort: an items-only envelope always fits the datagram budget.
            json = serializeJson(pid, ts, items, currentLimit, List.of(), version, seq);
        }
        while (currentLimit > 0 && byteLength(json) > maxBytes) {
            currentLimit = Math.max(0, (currentLimit * 3) / 4);
            json = serializeJson(pid, ts, items, currentLimit, List.of(), version, seq);
        }
        return json;
    }

    private static int byteLength(String json) {
        return json.getBytes(StandardCharsets.UTF_8).length;
    }

    private static List<Trail> boundTrails(List<Trail> trails, int byteBudget) {
        if (trails == null || trails.isEmpty()) {
            return List.of();
        }
        List<Trail> out = new ArrayList<>(Math.min(trails.size(), MAX_TRAILS));
        int used = 0;
        for (Trail trail : trails) {
            if (out.size() >= MAX_TRAILS) {
                break;
            }
            float[] pts = decimateTrailPoints(trail.pts());
            int cost = 64 + pts.length * 8
                + (trail.hit() == null ? 0 : 24)
                + (trail.hitLabel() == null ? 0 : trail.hitLabel().length());
            if (!out.isEmpty() && used + cost > byteBudget) {
                break;
            }
            out.add(new Trail(trail.color(), pts, trail.hit(), trail.hitLabel()));
            used += cost;
        }
        return out;
    }

    private static float[] decimateTrailPoints(float[] pts) {
        if (pts == null) {
            return new float[0];
        }
        if (pts.length <= MAX_TRAIL_FLOATS) {
            return pts;
        }
        int pairs = MAX_TRAIL_FLOATS / 2;
        int srcPairs = pts.length / 2;
        float[] out = new float[pairs * 2];
        for (int i = 0; i < pairs; i++) {
            int src = (int) ((long) i * srcPairs / pairs) * 2;
            out[i * 2] = pts[src];
            out[i * 2 + 1] = pts[src + 1];
        }
        return out;
    }

    public static String serializeJson(long pid, long ts, List<Item> items, int limit) {
        return serializeJson(pid, ts, items, limit, List.of());
    }

    /** Legacy envelope (no v/seq), kept byte-for-byte for v1 senders and existing tests. */
    public static String serializeJson(long pid, long ts, List<Item> items, int limit, List<Trail> trails) {
        return serializeJson(pid, ts, items, limit, trails, -1, 0L);
    }

    public static String serializeJson(long pid, long ts, List<Item> items, int limit, List<Trail> trails,
                                       int version, long seq) {
        int n = Math.min(limit, items.size());
        int trailCount = trails == null ? 0 : trails.size();
        StringBuilder sb = new StringBuilder(96 + n * 192 + trailCount * 256);

        sb.append("{\"pid\":").append(pid)
            .append(",\"ts\":").append(ts);
        if (version >= 0) {
            sb.append(",\"v\":").append(version)
                .append(",\"seq\":").append(seq);
        }
        sb.append(",\"items\":[");

        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            Item item = items.get(i);
            sb.append("{\"x\":");
            appendFmt4(sb, item.x());
            sb.append(",\"y\":");
            appendFmt4(sb, item.y());
            sb.append(",\"w\":");
            appendFmt4(sb, item.w());
            sb.append(",\"h\":");
            appendFmt4(sb, item.h());
            sb.append(",\"c\":\"");
            appendJsonEscaped(sb, item.color());
            sb.append("\",\"l\":\"");
            appendJsonEscaped(sb, item.label());
            sb.append("\",\"k\":\"");
            appendJsonEscaped(sb, item.kind());
            sb.append('"');

            if (item.distM() >= 0) {
                sb.append(",\"d\":").append(item.distM());
            }
            if (item.maxHp() > 0f) {
                sb.append(",\"hp\":");
                appendFmt1(sb, Math.max(0f, item.hp()));
                sb.append(",\"mhp\":");
                appendFmt1(sb, item.maxHp());
            }
            if (item.heldItem() != null && !item.heldItem().isEmpty()) {
                sb.append(",\"it\":\"");
                appendJsonEscaped(sb, item.heldItem());
                sb.append('"');
            }
            if (item.corners16() != null && item.corners16().length == 16) {
                sb.append(",\"p\":");
                appendFloatArray(sb, item.corners16());
            } else if (item.clippedEdges() != null && item.clippedEdges().length >= 4) {
                sb.append(",\"e\":");
                appendFloatArray(sb, item.clippedEdges());
            }
            sb.append('}');
        }

        sb.append("],\"trails\":[");
        for (int i = 0; i < trailCount; i++) {
            if (i > 0) sb.append(',');
            Trail trail = trails.get(i);
            sb.append("{\"c\":\"");
            appendJsonEscaped(sb, trail.color());
            sb.append("\",\"pts\":");
            appendFloatArray(sb, trail.pts());
            if (trail.hit() != null && trail.hit().length == 2) {
                sb.append(",\"hit\":[");
                appendFmt4(sb, trail.hit()[0]);
                sb.append(',');
                appendFmt4(sb, trail.hit()[1]);
                sb.append(']');
                if (trail.hitLabel() != null && !trail.hitLabel().isEmpty()) {
                    sb.append(",\"hl\":\"");
                    appendJsonEscaped(sb, trail.hitLabel());
                    sb.append('"');
                }
            }
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static void appendFloatArray(StringBuilder sb, float[] arr) {
        sb.append('[');
        if (arr != null) {
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) sb.append(',');
                appendFmt4(sb, arr[i]);
            }
        }
        sb.append(']');
    }

    /**
     * Appends fixed-point 4-decimal float directly into StringBuilder without Formatter allocation.
     */
    public static void appendFmt4(StringBuilder sb, float v) {
        if (!Float.isFinite(v)) {
            sb.append("0.0000");
            return;
        }
        long scaled = Math.round((double) v * 10_000.0);
        if (scaled < 0L) {
            sb.append('-');
            scaled = -scaled;
        }
        long whole = scaled / 10_000L;
        int frac = (int) (scaled % 10_000L);
        sb.append(whole).append('.');
        if (frac < 1000) sb.append('0');
        if (frac < 100) sb.append('0');
        if (frac < 10) sb.append('0');
        sb.append(frac);
    }

    /**
     * Appends fixed-point 1-decimal float directly into StringBuilder without Formatter allocation.
     */
    public static void appendFmt1(StringBuilder sb, float v) {
        if (!Float.isFinite(v)) {
            sb.append("0.0");
            return;
        }
        long scaled = Math.round((double) v * 10.0);
        if (scaled < 0L) {
            sb.append('-');
            scaled = -scaled;
        }
        sb.append(scaled / 10L).append('.').append(scaled % 10L);
    }

    public static String fmt4(float v) {
        StringBuilder sb = new StringBuilder(12);
        appendFmt4(sb, v);
        return sb.toString();
    }

    public static String fmt1(float v) {
        StringBuilder sb = new StringBuilder(8);
        appendFmt1(sb, v);
        return sb.toString();
    }

    private static void appendJsonEscaped(StringBuilder sb, String s) {
        if (s == null) return;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append("\\u00").append(HEX[(c >> 4) & 0xF]).append(HEX[c & 0xF]);
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
    }

    private static void sendUdp(String json) {
        try {
            if (socket == null || socket.isClosed()) {
                socket = new DatagramSocket();
            }
            byte[] data = json.getBytes(StandardCharsets.UTF_8);
            if (data.length > MAX_UDP_BYTES) {
                long now = System.nanoTime();
                if (now - lastOversizeLogNs > 1_000_000_000L) {
                    lastOversizeLogNs = now;
                    System.err.println("[external-esp] Frame dropped: " + data.length
                        + " bytes exceeds the " + MAX_UDP_BYTES + " byte UDP budget");
                }
                return;
            }
            DatagramPacket packet = new DatagramPacket(data, data.length, LOOPBACK, PORT);
            socket.send(packet);
        } catch (IOException ignored) {
            // Overlay may be closed or unreachable; never disrupt Minecraft rendering.
        }
    }
}
