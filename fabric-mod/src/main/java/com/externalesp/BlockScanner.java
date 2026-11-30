package com.externalesp;

import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Incremental, per-chunk cached Block ESP scanner using LevelChunkSection.hasOnlyAir() and
 * section.maybeHas(...) palette filtering. Scans at most {@link #MAX_CHUNKS_PER_FRAME} stale/new
 * chunks per render call (nearest chunks first) so large radii never cause frame-time spikes.
 * Interior lava blocks surrounded on all 6 cardinal sides by lava are culled.
 */
public final class BlockScanner {
    private static final long NEAR_REFRESH_NS = 500_000_000L;
    private static final long FAR_REFRESH_NS = 1_500_000_000L;
    private static final long AGGREGATE_INTERVAL_NS = 100_000_000L;
    private static final int MAX_CHUNKS_PER_FRAME = 6;
    private static final int MAX_CACHED_BLOCKS = 512;

    public static final String LAVA_COLOR = "#FF5500";
    public static final String LAVA_LABEL = "Lava";

    private static String lastTargetKey = "";
    private static Set<Block> targetBlocks = Collections.emptySet();
    private static Map<Block, BlockMeta> blockMeta = Collections.emptyMap();
    private static Predicate<BlockState> statePredicate = state -> false;

    private static ClientLevel lastLevel;
    private static int lastChunkX = Integer.MIN_VALUE;
    private static int lastChunkZ = Integer.MIN_VALUE;
    private static int lastRadius = -1;
    private static long lastAggregateNs;
    private static final Map<Long, ChunkEntry> chunkCache = new HashMap<>(256);
    private static final List<PendingChunk> pendingChunks = new ArrayList<>(196);
    private static final BlockPos.MutableBlockPos SCRATCH_NEIGHBOR = new BlockPos.MutableBlockPos();
    private static List<FoundBlock> cachedBlocks = List.of();

    private BlockScanner() {
    }

    public record FoundBlock(int x, int y, int z, String color, String label, boolean lava, boolean fullCube) {
        public FoundBlock(int x, int y, int z, String color, String label, boolean lava) {
            this(x, y, z, color, label, lava, !lava);
        }
    }

    private record BlockMeta(String color, String label) {
    }

    private static final class ChunkEntry {
        final int cx;
        final int cz;
        LevelChunk chunkRef;
        int scannedMinY;
        int scannedMaxY;
        long lastScanNs;
        List<FoundBlock> blocks;

        ChunkEntry(int cx, int cz, LevelChunk chunkRef, int scannedMinY, int scannedMaxY, long lastScanNs, List<FoundBlock> blocks) {
            this.cx = cx;
            this.cz = cz;
            this.chunkRef = chunkRef;
            this.scannedMinY = scannedMinY;
            this.scannedMaxY = scannedMaxY;
            this.lastScanNs = lastScanNs;
            this.blocks = blocks;
        }
    }

    private record PendingChunk(int cx, int cz, long key, LevelChunk chunk, int chunkDistSq) {
    }

    public static long packChunkKey(int cx, int cz) {
        return ((long) cx & 0xFFFFFFFFL) | (((long) cz & 0xFFFFFFFFL) << 32);
    }

    public static void resetCache() {
        chunkCache.clear();
        pendingChunks.clear();
        cachedBlocks = List.of();
        lastLevel = null;
        lastChunkX = Integer.MIN_VALUE;
        lastChunkZ = Integer.MIN_VALUE;
        lastRadius = -1;
        lastAggregateNs = 0L;
    }

    public static List<FoundBlock> getBlocks(ClientLevel level, BlockPos playerPos, EspConfig config) {
        if ((!config.blockEsp() && !config.lavaEsp()) || level == null || playerPos == null) {
            return List.of();
        }

        String key = targetKey(config);
        boolean keyChanged = !key.equals(lastTargetKey);
        if (keyChanged) {
            resolveTargetBlocks(config);
        }

        if (targetBlocks.isEmpty()) {
            if (!chunkCache.isEmpty()) {
                chunkCache.clear();
            }
            cachedBlocks = List.of();
            return cachedBlocks;
        }

        int radius = config.blockRadius();
        int px = playerPos.getX();
        int py = playerPos.getY();
        int pz = playerPos.getZ();
        int pcx = px >> 4;
        int pcz = pz >> 4;
        int chunkRadius = (radius + 15) >> 4;
        long nowNs = System.nanoTime();

        boolean fullReset = keyChanged || level != lastLevel;
        if (fullReset) {
            chunkCache.clear();
            cachedBlocks = List.of();
            lastLevel = level;
            lastAggregateNs = 0L;
        }

        boolean movedOrResized = fullReset || pcx != lastChunkX || pcz != lastChunkZ || radius != lastRadius;
        lastChunkX = pcx;
        lastChunkZ = pcz;
        lastRadius = radius;

        // Evict chunks outside chunkRadius + 1 when the player moves or radius shrinks.
        if (movedOrResized && !chunkCache.isEmpty()) {
            int keepRadius = chunkRadius + 1;
            Iterator<ChunkEntry> it = chunkCache.values().iterator();
            while (it.hasNext()) {
                ChunkEntry entry = it.next();
                if (Math.abs(entry.cx - pcx) > keepRadius || Math.abs(entry.cz - pcz) > keepRadius) {
                    it.remove();
                }
            }
        }

        ClientChunkCache chunkSource = level.getChunkSource();
        int minY = py - radius;
        int maxY = py + radius;

        pendingChunks.clear();
        for (int cx = pcx - chunkRadius; cx <= pcx + chunkRadius; cx++) {
            int dcx = cx - pcx;
            for (int cz = pcz - chunkRadius; cz <= pcz + chunkRadius; cz++) {
                int dcz = cz - pcz;
                int chunkDistSq = dcx * dcx + dcz * dcz;
                LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
                long packed = packChunkKey(cx, cz);
                if (chunk == null) {
                    chunkCache.remove(packed);
                    continue;
                }
                ChunkEntry entry = chunkCache.get(packed);
                long refreshNs = chunkDistSq <= 2 ? NEAR_REFRESH_NS : FAR_REFRESH_NS;
                boolean stale = entry == null
                    || entry.chunkRef != chunk
                    || minY < entry.scannedMinY
                    || maxY > entry.scannedMaxY
                    || (nowNs - entry.lastScanNs) >= refreshNs;
                if (stale) {
                    pendingChunks.add(new PendingChunk(cx, cz, packed, chunk, chunkDistSq));
                }
            }
        }

        boolean scannedAny = false;
        if (!pendingChunks.isEmpty()) {
            if (pendingChunks.size() > MAX_CHUNKS_PER_FRAME) {
                pendingChunks.sort(Comparator.comparingInt(PendingChunk::chunkDistSq));
            }
            int limit = Math.min(pendingChunks.size(), MAX_CHUNKS_PER_FRAME);
            // Expand Y scan window slightly (+/-16 blocks) so vertical movement doesn't immediately invalidate chunks.
            int scanMinY = minY - 16;
            int scanMaxY = maxY + 16;
            for (int i = 0; i < limit; i++) {
                PendingChunk p = pendingChunks.get(i);
                List<FoundBlock> chunkBlocks = scanChunk(level, p.chunk(), p.cx(), p.cz(), scanMinY, scanMaxY);
                chunkCache.put(p.key(), new ChunkEntry(
                    p.cx(), p.cz(), p.chunk(), scanMinY, scanMaxY, nowNs, chunkBlocks
                ));
                scannedAny = true;
            }
        }

        if (scannedAny || movedOrResized || (nowNs - lastAggregateNs) >= AGGREGATE_INTERVAL_NS) {
            lastAggregateNs = nowNs;
            cachedBlocks = aggregateBlocks(px, py, pz, radius);
        }

        return cachedBlocks;
    }

    private static List<FoundBlock> aggregateBlocks(int px, int py, int pz, int radius) {
        if (chunkCache.isEmpty()) {
            return List.of();
        }
        long radiusSq = (long) radius * (long) radius;
        List<FoundBlock> found = new ArrayList<>(Math.min(MAX_CACHED_BLOCKS, 128));
        for (ChunkEntry entry : chunkCache.values()) {
            List<FoundBlock> list = entry.blocks;
            for (int i = 0, n = list.size(); i < n; i++) {
                FoundBlock b = list.get(i);
                long dx = b.x() - px;
                long dy = b.y() - py;
                long dz = b.z() - pz;
                if (dx * dx + dy * dy + dz * dz <= radiusSq) {
                    found.add(b);
                }
            }
        }
        if (found.size() > MAX_CACHED_BLOCKS) {
            found.sort(Comparator.comparingInt((FoundBlock b) -> b.lava() ? 1 : 0).thenComparingLong(b -> {
                long dx = b.x() - px;
                long dy = b.y() - py;
                long dz = b.z() - pz;
                return dx * dx + dy * dy + dz * dz;
            }));
            return new ArrayList<>(found.subList(0, MAX_CACHED_BLOCKS));
        }
        return found;
    }

    private static String targetKey(EspConfig config) {
        return config.blockEsp() + "|" + config.lavaEsp() + "|" + config.blockIds();
    }

    private static void resolveTargetBlocks(EspConfig config) {
        String csv = config.blockIds();
        boolean includeCustom = config.blockEsp();
        boolean includeLava = config.lavaEsp();
        lastTargetKey = targetKey(config);

        Set<Block> resolved = new HashSet<>();
        Map<Block, BlockMeta> meta = new HashMap<>();

        if (includeCustom && csv != null && !csv.isBlank()) {
            String[] tokens = csv.split(",");
            for (String raw : tokens) {
                String token = raw.trim().toLowerCase(Locale.ROOT);
                if (token.isEmpty()) {
                    continue;
                }
                String fullId = token.indexOf(':') >= 0 ? token : "minecraft:" + token;
                Identifier id = Identifier.tryParse(fullId);
                if (id == null) {
                    continue;
                }
                BuiltInRegistries.BLOCK.getOptional(id).ifPresent(block -> {
                    if (block != Blocks.AIR && block != Blocks.CAVE_AIR && block != Blocks.VOID_AIR) {
                        resolved.add(block);
                        String path = id.getPath();
                        String label = cleanBlockLabel(block, path);
                        meta.put(block, new BlockMeta(colorForBlockPath(path), label));
                    }
                });
            }
        }

        if (includeLava) {
            resolved.add(Blocks.LAVA);
            meta.put(Blocks.LAVA, new BlockMeta(LAVA_COLOR, LAVA_LABEL));
        }

        targetBlocks = resolved;
        blockMeta = meta;
        final Set<Block> targets = resolved;
        statePredicate = state -> targets.contains(state.getBlock());
    }

    private static List<FoundBlock> scanChunk(
        ClientLevel level,
        LevelChunk chunk,
        int cx,
        int cz,
        int scanMinY,
        int scanMaxY
    ) {
        LevelChunkSection[] sections = chunk.getSections();
        int chunkMinY = chunk.getMinY();
        int baseX = cx << 4;
        int baseZ = cz << 4;
        List<FoundBlock> found = null;

        for (int s = 0; s < sections.length; s++) {
            LevelChunkSection section = sections[s];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            int baseY = chunkMinY + (s << 4);
            if (baseY + 15 < scanMinY || baseY > scanMaxY) {
                continue;
            }
            if (!section.maybeHas(statePredicate)) {
                continue;
            }

            for (int ly = 0; ly < 16; ly++) {
                int wy = baseY + ly;
                if (wy < scanMinY || wy > scanMaxY) {
                    continue;
                }
                for (int lz = 0; lz < 16; lz++) {
                    int wz = baseZ + lz;
                    for (int lx = 0; lx < 16; lx++) {
                        BlockState state = section.getBlockState(lx, ly, lz);
                        Block block = state.getBlock();
                        if (!targetBlocks.contains(block)) {
                            continue;
                        }
                        int wx = baseX + lx;
                        boolean isLava = block == Blocks.LAVA;
                        if (isLava && isEnclosedLava(level, section, SCRATCH_NEIGHBOR, lx, ly, lz, wx, wy, wz)) {
                            continue;
                        }
                        if (found == null) {
                            found = new ArrayList<>(16);
                        }
                        boolean fullCube = !isLava && state.isSolidRender();
                        BlockMeta meta = blockMeta.get(block);
                        found.add(new FoundBlock(
                            wx, wy, wz,
                            meta != null ? meta.color() : "#FF66FF",
                            meta != null ? meta.label() : "Block",
                            isLava,
                            fullCube
                        ));
                    }
                }
            }
        }

        return found == null ? List.of() : found;
    }

    private static boolean isEnclosedLava(
        ClientLevel level,
        LevelChunkSection section,
        BlockPos.MutableBlockPos mpos,
        int lx, int ly, int lz,
        int wx, int wy, int wz
    ) {
        // Check +Y first since lava lakes expose air on top, short-circuiting immediately.
        if (!(ly < 15 ? section.getBlockState(lx, ly + 1, lz).getBlock() == Blocks.LAVA : isLavaAt(level, mpos, wx, wy + 1, wz))) {
            return false;
        }
        if (!(ly > 0 ? section.getBlockState(lx, ly - 1, lz).getBlock() == Blocks.LAVA : isLavaAt(level, mpos, wx, wy - 1, wz))) {
            return false;
        }
        if (!(lx > 0 ? section.getBlockState(lx - 1, ly, lz).getBlock() == Blocks.LAVA : isLavaAt(level, mpos, wx - 1, wy, wz))) {
            return false;
        }
        if (!(lx < 15 ? section.getBlockState(lx + 1, ly, lz).getBlock() == Blocks.LAVA : isLavaAt(level, mpos, wx + 1, wy, wz))) {
            return false;
        }
        if (!(lz > 0 ? section.getBlockState(lx, ly, lz - 1).getBlock() == Blocks.LAVA : isLavaAt(level, mpos, wx, wy, wz - 1))) {
            return false;
        }
        return lz < 15 ? section.getBlockState(lx, ly, lz + 1).getBlock() == Blocks.LAVA : isLavaAt(level, mpos, wx, wy, wz + 1);
    }

    private static boolean isLavaAt(ClientLevel level, BlockPos.MutableBlockPos mpos, int x, int y, int z) {
        return level.getBlockState(mpos.set(x, y, z)).getBlock() == Blocks.LAVA;
    }

    public static String colorForBlockPath(String path) {
        if (path == null) {
            return "#FF66FF";
        }
        String p = path.toLowerCase(Locale.ROOT);
        if (p.equals("lava")) return LAVA_COLOR;
        if (p.equals("water")) return "#3388FF";
        if (p.contains("magma")) return "#FF3300";
        if (p.contains("diamond")) return "#00EEFF";
        if (p.contains("ancient_debris") || p.contains("netherite")) return "#FF6633";
        if (p.contains("emerald")) return "#33FF66";
        if (p.contains("gold")) return "#FFD700";
        if (p.contains("iron")) return "#D8AF93";
        if (p.contains("copper")) return "#E87C56";
        if (p.contains("lapis")) return "#3366FF";
        if (p.contains("redstone")) return "#FF2222";
        if (p.contains("coal")) return "#666677";
        if (p.contains("quartz")) return "#F0EAE1";
        if (p.contains("amethyst")) return "#B366FF";
        if (p.contains("trial_spawner")) return "#FF8844";
        if (p.contains("spawner")) return "#CC66FF";
        return "#FF66FF";
    }

    private static String cleanBlockLabel(Block block, String path) {
        String name = block.getName().getString();
        if (name != null && !name.isBlank() && !name.startsWith("block.")) {
            return name;
        }
        return titleCasePath(path);
    }

    public static String titleCasePath(String path) {
        if (path == null || path.isBlank()) {
            return "Block";
        }
        String[] parts = path.split("_");
        StringBuilder sb = new StringBuilder(path.length());
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(Character.toUpperCase(part.charAt(0)));
            if (part.length() > 1) sb.append(part.substring(1));
        }
        return sb.toString();
    }
}
