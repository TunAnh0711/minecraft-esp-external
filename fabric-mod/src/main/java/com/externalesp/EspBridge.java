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
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class EspBridge {
    private static final long MIN_INTERVAL_NS = 1_000_000_000L / 240L;
    public static final int MAX_ITEMS = 200;
    private static final int MAX_UDP_BYTES = 60_000;
    public static final int MAX_TRAILS = 16;
    private static final int MAX_TRAIL_FLOATS = 512;
    public static final int PROTOCOL_VERSION = 2;
    private static final double STORAGE_RADIUS = 64.0;
    private static final double MAX_WAYPOINT_DIST = 10_000.0;
    private static final double MAX_WAYPOINT_DIST_SQ = MAX_WAYPOINT_DIST * MAX_WAYPOINT_DIST;
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    private static final long PID = ProcessHandle.current().pid();
    private static final int PORT = Integer.getInteger("externalEsp.port", 42069);
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private static final Matrix4f PROJ_MODEL_VIEW = new Matrix4f();
    private static final List<Item> BUFFER = new ArrayList<>(256);
    private static final List<Trail> TRAIL_BUFFER = new ArrayList<>(16);
    private static final BlockPos.MutableBlockPos SCRATCH_POS = new BlockPos.MutableBlockPos();
    private static final double[] SHAPE_BOUNDS_A = new double[6];
    private static final double[] SHAPE_BOUNDS_B = new double[6];

    private static final StringBuilder RENDER_JSON_SB = new StringBuilder(32_768);
    private static final byte[] UDP_SEND_BUF = new byte[MAX_UDP_BYTES];
    private static final ByteBuffer UDP_BYTE_BUF = ByteBuffer.wrap(UDP_SEND_BUF);
    private static final DatagramPacket UDP_PACKET = new DatagramPacket(UDP_SEND_BUF, 0, LOOPBACK, PORT);
    private static final CharsetEncoder UTF8_ENCODER = StandardCharsets.UTF_8.newEncoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE);

    public static final Comparator<Item> ITEM_PRIORITY_COMPARATOR =
        Comparator.comparingInt((Item i) -> priorityTier(i.kind()))
            .thenComparingDouble(Item::distSq);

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
            double distSq,
            int distM,
            float hp, float maxHp,
            float[] corners16,
            float[] clippedEdges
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
     * Priority tier for item budgeting before slicing to MAX_ITEMS:
     * 0 = waypoint & player, 1 = hostile, 2 = storage & block, 3 = mob & item, 4 = lava.
     */
    public static int priorityTier(String kind) {
        if (kind == null) {
            return 3;
        }
        return switch (kind) {
            case "waypoint", "player" -> 0;
            case "hostile" -> 1;
            case "storage", "block" -> 2;
            case "mob", "item" -> 3;
            case "lava" -> 4;
            default -> 3;
        };
    }

    public static void sortByPriority(List<Item> items) {
        if (items.size() > 1) {
            items.sort(ITEM_PRIORITY_COMPARATOR);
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
            serializeJsonInto(RENDER_JSON_SB, PID, nowMs, List.of(), 0, List.of(), PROTOCOL_VERSION, ++frameSeq);
            sendUdp(RENDER_JSON_SB);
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
            collectStorageBlocks(mc.level, mc.player.blockPosition(), config, camX, camY, camZ);
        }
        if (config.blockEsp() || config.lavaEsp()) {
            collectCustomBlocks(mc.level, mc.player.blockPosition(), config, camX, camY, camZ);
        }
        if (config.trajectories()) {
            collectTrajectories(mc, camX, camY, camZ, partialTicks);
        }

        sortByPriority(BUFFER);
        int count = Math.min(BUFFER.size(), MAX_ITEMS);

        serializeBoundedJsonInto(RENDER_JSON_SB, PID, nowMs, BUFFER, count, TRAIL_BUFFER, MAX_UDP_BYTES,
            PROTOCOL_VERSION, ++frameSeq);
        sendUdp(RENDER_JSON_SB);
    }

    private static void collectWaypoints(EspConfig config, double camX, double camY, double camZ) {
        List<EspConfig.Waypoint> waypoints = config.waypointsList();
        if (waypoints.isEmpty()) {
            return;
        }
        boolean box3d = config.box3d();
        for (EspConfig.Waypoint wp : waypoints) {
            double wx = wp.x();
            double wy = wp.y();
            double wz = wp.z();

            double dx = wx - camX;
            double dy = (wy + 0.9) - camY;
            double dz = wz - camZ;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > MAX_WAYPOINT_DIST_SQ) {
                continue;
            }

            addAabbItem(
                wx - 0.3, wy, wz - 0.3,
                wx + 0.3, wy + 1.8, wz + 0.3,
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
        boolean showHeldItem = config.showHeldItem();
        boolean hasFilter = config.hasEntityFilter();
        double maxDist = config.maxEspDistance();
        double maxDistSq = maxDist * maxDist;
        Entity localPlayer = mc.player;

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (entity == localPlayer && firstPerson) {
                continue;
            }

            String color;
            String kind;
            boolean isPlayer = false;
            if (entity instanceof Player) {
                if (!config.showPlayers()) continue;
                isPlayer = true;
                color = entity.isShiftKeyDown() ? "#00DDCC" : "#00FF88";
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

            double cx = (minX + maxX) * 0.5 - camX;
            double cy = (minY + maxY) * 0.5 - camY;
            double cz = (minZ + maxZ) * 0.5 - camZ;
            double distSq = cx * cx + cy * cy + cz * cz;
            if (distSq > maxDistSq) {
                continue;
            }

            // Frustum-cull via projection BEFORE resolving display names, registry keys, or held items.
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

            String baseName;
            int itemCount = 1;
            if (entity instanceof ItemEntity itemEntity) {
                ItemStack itemStack = itemEntity.getItem();
                baseName = itemStack.getHoverName().getString();
                itemCount = itemStack.getCount();
            } else {
                baseName = entity.getDisplayName().getString();
            }
            if (baseName == null || baseName.isEmpty()) {
                baseName = entity.getName().getString();
            }

            if (hasFilter) {
                String regPath = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).getPath();
                if (!config.matchesEntityFilter(regPath, baseName)) {
                    continue;
                }
            }

            String name;
            if (itemCount > 1) {
                name = baseName + " x" + itemCount;
            } else if (isPlayer && entity.isShiftKeyDown()) {
                name = baseName + " [S]";
            } else {
                name = baseName;
            }

            int distM = (int) Math.round(Math.sqrt(distSq));

            float hp = -1f;
            float maxHp = -1f;
            if (entity instanceof LivingEntity living) {
                hp = living.getHealth() + living.getAbsorptionAmount();
                maxHp = living.getMaxHealth();
            }

            String heldItem = null;
            if (showHeldItem && entity instanceof Player player) {
                heldItem = readPlayerHeldItem(player);
            }

            BUFFER.add(new Item(
                rect.x(), rect.y(), rect.w(), rect.h(),
                color, name, kind,
                distSq, distM, hp, maxHp,
                corners16, clippedEdges, heldItem
            ));
        }
    }

    private static String readPlayerHeldItem(Player player) {
        ItemStack main = player.getMainHandItem();
        ItemStack off = player.getOffhandItem();
        String mainName = main.isEmpty() ? "" : main.getHoverName().getString();
        String offName = off.isEmpty() ? "" : off.getHoverName().getString();
        return formatHeldItems(mainName, offName);
    }

    static String formatHeldItems(String rawMain, String rawOff) {
        String main = shortenItemName(rawMain);
        String off = shortenItemName(rawOff);
        if (main.isEmpty() && off.isEmpty()) {
            return "";
        }
        String combined;
        if (!main.isEmpty() && !off.isEmpty()) {
            combined = main + " | " + off;
        } else {
            combined = !main.isEmpty() ? main : off;
        }
        return combined.length() > 48 ? combined.substring(0, 48).trim() : combined;
    }

    private static String shortenItemName(String name) {
        if (name == null) {
            return "";
        }
        String s = name.trim();
        if (s.isEmpty()) {
            return "";
        }
        if ("Totem of Undying".equalsIgnoreCase(s)) {
            return "Totem";
        }
        return s.length() > 24 ? s.substring(0, 24).trim() : s;
    }

    private static void collectStorageBlocks(
        ClientLevel level,
        BlockPos playerPos,
        EspConfig config,
        double camX, double camY, double camZ
    ) {
        boolean box3d = config.box3d();
        double effectiveRadius = Math.min(STORAGE_RADIUS, config.maxEspDistance());
        double radiusSq = effectiveRadius * effectiveRadius;
        int chunkRadius = Math.max(1, Math.min(4, ((int) Math.ceil(effectiveRadius) + 15) >> 4));
        int pcx = playerPos.getX() >> 4;
        int pcz = playerPos.getZ() >> 4;
        ClientChunkCache chunkSource = level.getChunkSource();

        for (int cx = pcx - chunkRadius; cx <= pcx + chunkRadius; cx++) {
            for (int cz = pcz - chunkRadius; cz <= pcz + chunkRadius; cz++) {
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
                    double approxDx = (pos.getX() + 0.5) - camX;
                    double approxDy = (pos.getY() + 0.5) - camY;
                    double approxDz = (pos.getZ() + 0.5) - camZ;
                    double approxDistSq = approxDx * approxDx + approxDy * approxDy + approxDz * approxDz;
                    if (approxDistSq > radiusSq + 4.0) {
                        continue;
                    }

                    BlockState state = be.getBlockState();
                    if (be instanceof ChestBlockEntity && state.getBlock() instanceof ChestBlock) {
                        ChestType chestType = state.getValue(ChestBlock.TYPE);
                        if (chestType == ChestType.RIGHT) {
                            BlockPos otherPos = pos.relative(ChestBlock.getConnectedDirection(state));
                            int ocx = otherPos.getX() >> 4;
                            int ocz = otherPos.getZ() >> 4;
                            if (Math.abs(ocx - pcx) <= chunkRadius
                                && Math.abs(ocz - pcz) <= chunkRadius
                                && chunkSource.getChunkNow(ocx, ocz) != null
                                && level.getBlockState(otherPos).getBlock() == state.getBlock()) {
                                continue;
                            }
                        } else if (chestType == ChestType.LEFT) {
                            BlockPos otherPos = pos.relative(ChestBlock.getConnectedDirection(state));
                            if (chunkSource.getChunkNow(otherPos.getX() >> 4, otherPos.getZ() >> 4) != null) {
                                BlockState otherState = level.getBlockState(otherPos);
                                if (otherState.getBlock() == state.getBlock()) {
                                    writeWorldShapeBounds(level, pos, state, SHAPE_BOUNDS_A);
                                    writeWorldShapeBounds(level, otherPos, otherState, SHAPE_BOUNDS_B);
                                    double minX = Math.min(SHAPE_BOUNDS_A[0], SHAPE_BOUNDS_B[0]);
                                    double minY = Math.min(SHAPE_BOUNDS_A[1], SHAPE_BOUNDS_B[1]);
                                    double minZ = Math.min(SHAPE_BOUNDS_A[2], SHAPE_BOUNDS_B[2]);
                                    double maxX = Math.max(SHAPE_BOUNDS_A[3], SHAPE_BOUNDS_B[3]);
                                    double maxY = Math.max(SHAPE_BOUNDS_A[4], SHAPE_BOUNDS_B[4]);
                                    double maxZ = Math.max(SHAPE_BOUNDS_A[5], SHAPE_BOUNDS_B[5]);
                                    shortName = be instanceof TrappedChestBlockEntity ? "Double Trapped Chest" : "Double Chest";

                                    double dx = (minX + maxX) * 0.5 - camX;
                                    double dy = (minY + maxY) * 0.5 - camY;
                                    double dz = (minZ + maxZ) * 0.5 - camZ;
                                    double distSq = dx * dx + dy * dy + dz * dz;
                                    if (distSq <= radiusSq) {
                                        addAabbItem(minX, minY, minZ, maxX, maxY, maxZ, "#FFAA00", shortName, "storage", distSq, box3d, camX, camY, camZ);
                                    }
                                    continue;
                                }
                            }
                        }
                    }

                    writeWorldShapeBounds(level, pos, state, SHAPE_BOUNDS_A);
                    double dx = (SHAPE_BOUNDS_A[0] + SHAPE_BOUNDS_A[3]) * 0.5 - camX;
                    double dy = (SHAPE_BOUNDS_A[1] + SHAPE_BOUNDS_A[4]) * 0.5 - camY;
                    double dz = (SHAPE_BOUNDS_A[2] + SHAPE_BOUNDS_A[5]) * 0.5 - camZ;
                    double distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > radiusSq) {
                        continue;
                    }

                    addAabbItem(
                        SHAPE_BOUNDS_A[0], SHAPE_BOUNDS_A[1], SHAPE_BOUNDS_A[2],
                        SHAPE_BOUNDS_A[3], SHAPE_BOUNDS_A[4], SHAPE_BOUNDS_A[5],
                        "#FFAA00", shortName, "storage", distSq, box3d, camX, camY, camZ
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
        for (int i = 0, n = blocks.size(); i < n; i++) {
            BlockScanner.FoundBlock block = blocks.get(i);
            int bx = block.x();
            int by = block.y();
            int bz = block.z();

            double minX, minY, minZ, maxX, maxY, maxZ;
            if (block.fullCube()) {
                minX = bx;
                minY = by;
                minZ = bz;
                maxX = bx + 1.0;
                maxY = by + 1.0;
                maxZ = bz + 1.0;
            } else if (block.lava()) {
                SCRATCH_POS.set(bx, by, bz);
                double height = Math.max(0.125, Math.min(1.0, level.getFluidState(SCRATCH_POS).getHeight(level, SCRATCH_POS)));
                minX = bx;
                minY = by;
                minZ = bz;
                maxX = bx + 1.0;
                maxY = by + height;
                maxZ = bz + 1.0;
            } else {
                SCRATCH_POS.set(bx, by, bz);
                BlockState state = level.getBlockState(SCRATCH_POS);
                VoxelShape shape = state.getShape(level, SCRATCH_POS);
                if (!shape.isEmpty()) {
                    AABB b = shape.bounds();
                    minX = bx + b.minX;
                    minY = by + b.minY;
                    minZ = bz + b.minZ;
                    maxX = bx + b.maxX;
                    maxY = by + b.maxY;
                    maxZ = bz + b.maxZ;
                } else {
                    minX = bx;
                    minY = by;
                    minZ = bz;
                    maxX = bx + 1.0;
                    maxY = by + 1.0;
                    maxZ = bz + 1.0;
                }
            }

            double dx = (minX + maxX) * 0.5 - camX;
            double dy = (minY + maxY) * 0.5 - camY;
            double dz = (minZ + maxZ) * 0.5 - camZ;
            double distSq = dx * dx + dy * dy + dz * dz;

            addAabbItem(
                minX, minY, minZ, maxX, maxY, maxZ,
                block.color(),
                block.label(),
                block.lava() ? "lava" : "block",
                distSq, box3d, camX, camY, camZ
            );
        }
    }

    private static void writeWorldShapeBounds(ClientLevel level, BlockPos pos, BlockState state, double[] out6) {
        double bx = pos.getX();
        double by = pos.getY();
        double bz = pos.getZ();
        VoxelShape shape = state.getShape(level, pos);
        if (!shape.isEmpty()) {
            AABB b = shape.bounds();
            out6[0] = bx + b.minX;
            out6[1] = by + b.minY;
            out6[2] = bz + b.minZ;
            out6[3] = bx + b.maxX;
            out6[4] = by + b.maxY;
            out6[5] = bz + b.maxZ;
        } else {
            out6[0] = bx;
            out6[1] = by;
            out6[2] = bz;
            out6[3] = bx + 1.0;
            out6[4] = by + 1.0;
            out6[5] = bz + 1.0;
        }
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
            corners16, clippedEdges, null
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
        StringBuilder sb = new StringBuilder(1024);
        serializeBoundedJsonInto(sb, pid, ts, items, limit, trails, maxBytes, version, seq);
        return sb.toString();
    }

    private static void serializeBoundedJsonInto(
        StringBuilder sb,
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
        serializeJsonInto(sb, pid, ts, items, currentLimit, bounded, version, seq);
        while (currentLimit > 0 && utf8ByteLength(sb) > maxBytes) {
            currentLimit = Math.max(0, (currentLimit * 3) / 4);
            serializeJsonInto(sb, pid, ts, items, currentLimit, bounded, version, seq);
        }
        if (utf8ByteLength(sb) > maxBytes) {
            // Last resort: an items-only envelope always fits the datagram budget.
            serializeJsonInto(sb, pid, ts, items, currentLimit, List.of(), version, seq);
        }
        while (currentLimit > 0 && utf8ByteLength(sb) > maxBytes) {
            currentLimit = Math.max(0, (currentLimit * 3) / 4);
            serializeJsonInto(sb, pid, ts, items, currentLimit, List.of(), version, seq);
        }
    }

    /** Computes exact UTF-8 byte length of a CharSequence with zero heap allocation. */
    static int utf8ByteLength(CharSequence seq) {
        int bytes = 0;
        for (int i = 0, len = seq.length(); i < len; i++) {
            char c = seq.charAt(i);
            if (c < 0x80) {
                bytes++;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(seq.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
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
        serializeJsonInto(sb, pid, ts, items, limit, trails, version, seq);
        return sb.toString();
    }

    private static void serializeJsonInto(StringBuilder sb, long pid, long ts, List<Item> items, int limit,
                                          List<Trail> trails, int version, long seq) {
        sb.setLength(0);
        int n = Math.min(limit, items.size());
        int trailCount = trails == null ? 0 : trails.size();
        sb.ensureCapacity(96 + n * 192 + trailCount * 256);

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
            appendFixed4(sb, item.x());
            sb.append(",\"y\":");
            appendFixed4(sb, item.y());
            sb.append(",\"w\":");
            appendFixed4(sb, item.w());
            sb.append(",\"h\":");
            appendFixed4(sb, item.h());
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
                appendFixed1(sb, Math.max(0f, item.hp()));
                sb.append(",\"mhp\":");
                appendFixed1(sb, item.maxHp());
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
                appendFixed4(sb, trail.hit()[0]);
                sb.append(',');
                appendFixed4(sb, trail.hit()[1]);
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
    }

    private static void appendFloatArray(StringBuilder sb, float[] arr) {
        sb.append('[');
        if (arr != null) {
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) sb.append(',');
                appendFixed4(sb, arr[i]);
            }
        }
        sb.append(']');
    }

    static void appendFixed4(StringBuilder sb, float v) {
        if (!Float.isFinite(v)) {
            sb.append("0.0000");
            return;
        }
        long scaled = Math.round((double) v * 10000.0);
        if (scaled < 0L) {
            sb.append('-');
            scaled = -scaled;
        }
        long whole = scaled / 10000L;
        int frac = (int) (scaled % 10000L);
        sb.append(whole).append('.');
        if (frac < 1000) sb.append('0');
        if (frac < 100) sb.append('0');
        if (frac < 10) sb.append('0');
        sb.append(frac);
    }

    static void appendFixed1(StringBuilder sb, float v) {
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

    static String fmt4(float v) {
        StringBuilder sb = new StringBuilder(12);
        appendFixed4(sb, v);
        return sb.toString();
    }

    static String fmt1(float v) {
        StringBuilder sb = new StringBuilder(8);
        appendFixed1(sb, v);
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
                        sb.append("\\u00")
                            .append(HEX_DIGITS[(c >> 4) & 0xF])
                            .append(HEX_DIGITS[c & 0xF]);
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
    }

    private static void sendUdp(CharSequence json) {
        try {
            if (socket == null || socket.isClosed()) {
                socket = new DatagramSocket();
            }
            UTF8_ENCODER.reset();
            UDP_BYTE_BUF.clear();
            CharBuffer in = CharBuffer.wrap(json);
            CoderResult res = UTF8_ENCODER.encode(in, UDP_BYTE_BUF, true);
            if (!res.isUnderflow() || !UTF8_ENCODER.flush(UDP_BYTE_BUF).isUnderflow()) {
                long now = System.nanoTime();
                if (now - lastOversizeLogNs > 1_000_000_000L) {
                    lastOversizeLogNs = now;
                    System.err.println("[external-esp] Frame dropped: encoded payload exceeds the "
                        + MAX_UDP_BYTES + " byte UDP budget");
                }
                return;
            }
            int byteLen = UDP_BYTE_BUF.position();
            UDP_PACKET.setLength(byteLen);
            socket.send(UDP_PACKET);
        } catch (IOException ignored) {
            // Overlay may be closed or unreachable; never disrupt Minecraft rendering.
        }
    }
}
