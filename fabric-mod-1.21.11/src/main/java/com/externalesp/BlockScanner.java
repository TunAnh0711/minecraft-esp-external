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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Fast, cached custom Block & Lava ESP scanner using LevelChunkSection.hasOnlyAir() and
 * section.maybeHas(...) palette filtering so irrelevant 16x16x16 sections are skipped in O(1).
 * Interior lava blocks enclosed on all 6 cardinal sides by lava are culled during scanning.
 */
public final class BlockScanner {
    private static final long SCAN_INTERVAL_NS = 500_000_000L;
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
    private static long lastScanNs;
    private static List<FoundBlock> cachedBlocks = List.of();

    private BlockScanner() {
    }

    public record FoundBlock(int x, int y, int z, String color, String label, boolean lava) {
    }

    private record BlockMeta(String color, String label) {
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
            cachedBlocks = List.of();
            return cachedBlocks;
        }

        int radius = config.blockRadius();
        int pcx = playerPos.getX() >> 4;
        int pcz = playerPos.getZ() >> 4;
        long nowNs = System.nanoTime();

        boolean needsScan = keyChanged
            || level != lastLevel
            || radius != lastRadius
            || pcx != lastChunkX
            || pcz != lastChunkZ
            || (nowNs - lastScanNs) >= SCAN_INTERVAL_NS;

        if (needsScan) {
            lastLevel = level;
            lastRadius = radius;
            lastChunkX = pcx;
            lastChunkZ = pcz;
            lastScanNs = nowNs;
            cachedBlocks = scan(level, playerPos, radius);
        }

        return cachedBlocks;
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

    private static List<FoundBlock> scan(ClientLevel level, BlockPos playerPos, int radius) {
        int px = playerPos.getX();
        int py = playerPos.getY();
        int pz = playerPos.getZ();
        int pcx = px >> 4;
        int pcz = pz >> 4;
        int chunkRadius = (radius + 15) >> 4;
        long radiusSq = (long) radius * (long) radius;

        ClientChunkCache chunkSource = level.getChunkSource();
        List<FoundBlock> found = new ArrayList<>(64);
        BlockPos.MutableBlockPos neighborPos = new BlockPos.MutableBlockPos();

        for (int cx = pcx - chunkRadius; cx <= pcx + chunkRadius; cx++) {
            for (int cz = pcz - chunkRadius; cz <= pcz + chunkRadius; cz++) {
                LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
                if (chunk == null) {
                    continue;
                }

                LevelChunkSection[] sections = chunk.getSections();
                int minY = chunk.getMinY();
                int baseX = cx << 4;
                int baseZ = cz << 4;

                for (int s = 0; s < sections.length; s++) {
                    LevelChunkSection section = sections[s];
                    if (section == null || section.hasOnlyAir()) {
                        continue;
                    }
                    int baseY = minY + (s << 4);
                    if (baseY + 15 < py - radius || baseY > py + radius) {
                        continue;
                    }
                    if (!section.maybeHas(statePredicate)) {
                        continue;
                    }

                    for (int ly = 0; ly < 16; ly++) {
                        int wy = baseY + ly;
                        long dy = wy - py;
                        long dySq = dy * dy;
                        if (dySq > radiusSq) {
                            continue;
                        }
                        for (int lz = 0; lz < 16; lz++) {
                            int wz = baseZ + lz;
                            long dz = wz - pz;
                            long dyzSq = dySq + dz * dz;
                            if (dyzSq > radiusSq) {
                                continue;
                            }
                            for (int lx = 0; lx < 16; lx++) {
                                BlockState state = section.getBlockState(lx, ly, lz);
                                Block block = state.getBlock();
                                if (!targetBlocks.contains(block)) {
                                    continue;
                                }
                                int wx = baseX + lx;
                                long dx = wx - px;
                                if (dyzSq + dx * dx > radiusSq) {
                                    continue;
                                }
                                boolean isLava = block == Blocks.LAVA;
                                if (isLava && isEnclosedLava(level, sections, s, section, lx, ly, lz, wx, wy, wz, neighborPos)) {
                                    continue;
                                }
                                BlockMeta meta = blockMeta.get(block);
                                found.add(new FoundBlock(
                                    wx, wy, wz,
                                    meta != null ? meta.color() : "#FF66FF",
                                    meta != null ? meta.label() : "Block",
                                    isLava
                                ));
                            }
                        }
                    }
                }
            }
        }

        if (found.size() > MAX_CACHED_BLOCKS) {
            found.sort(Comparator
                .comparingInt((FoundBlock b) -> b.lava() ? 1 : 0)
                .thenComparingLong(b -> {
                    long dx = b.x() - px;
                    long dy = b.y() - py;
                    long dz = b.z() - pz;
                    return dx * dx + dy * dy + dz * dz;
                }));
            return new ArrayList<>(found.subList(0, MAX_CACHED_BLOCKS));
        }

        return found;
    }

    /**
     * Checks all 6 cardinal neighbors (+Y first since surface lava has air above it).
     * Uses O(1) section palette reads within 0..15 and across Y sections in the same chunk,
     * falling back to level.getBlockState only on X/Z chunk borders.
     */
    private static boolean isEnclosedLava(
        ClientLevel level,
        LevelChunkSection[] sections,
        int s,
        LevelChunkSection section,
        int lx, int ly, int lz,
        int wx, int wy, int wz,
        BlockPos.MutableBlockPos neighborPos
    ) {
        // +Y
        if (ly < 15) {
            if (!section.getBlockState(lx, ly + 1, lz).is(Blocks.LAVA)) return false;
        } else {
            if (s + 1 >= sections.length) return false;
            LevelChunkSection above = sections[s + 1];
            if (above == null || above.hasOnlyAir() || !above.getBlockState(lx, 0, lz).is(Blocks.LAVA)) return false;
        }

        // -Y
        if (ly > 0) {
            if (!section.getBlockState(lx, ly - 1, lz).is(Blocks.LAVA)) return false;
        } else {
            if (s <= 0) return false;
            LevelChunkSection below = sections[s - 1];
            if (below == null || below.hasOnlyAir() || !below.getBlockState(lx, 15, lz).is(Blocks.LAVA)) return false;
        }

        // -X
        if (lx > 0) {
            if (!section.getBlockState(lx - 1, ly, lz).is(Blocks.LAVA)) return false;
        } else if (!level.getBlockState(neighborPos.set(wx - 1, wy, wz)).is(Blocks.LAVA)) {
            return false;
        }

        // +X
        if (lx < 15) {
            if (!section.getBlockState(lx + 1, ly, lz).is(Blocks.LAVA)) return false;
        } else if (!level.getBlockState(neighborPos.set(wx + 1, wy, wz)).is(Blocks.LAVA)) {
            return false;
        }

        // -Z
        if (lz > 0) {
            if (!section.getBlockState(lx, ly, lz - 1).is(Blocks.LAVA)) return false;
        } else if (!level.getBlockState(neighborPos.set(wx, wy, wz - 1)).is(Blocks.LAVA)) {
            return false;
        }

        // +Z
        if (lz < 15) {
            return section.getBlockState(lx, ly, lz + 1).is(Blocks.LAVA);
        }
        return level.getBlockState(neighborPos.set(wx, wy, wz + 1)).is(Blocks.LAVA);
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
