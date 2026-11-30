package com.externalesp;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Automatically swaps to the best hotbar tool when mining blocks (including continuous mining
 * across different block types) and restores the original slot once attack is released, while
 * respecting manual hotbar switches, open GUIs, and protecting swords from non-sword blocks.
 */
public final class AutoSwapTool {
    private static int previousSlot = -1;
    private static int swappedToSlot = -1;
    private static BlockPos lastMinedPos;

    private AutoSwapTool() {
    }

    public interface CarriedItemSync {
        void externalEsp$syncCarriedItem();
    }

    public static void onStartDestroyBlock(Minecraft mc, BlockPos pos, Runnable syncCarriedItem) {
        if (!EspConfig.get().autoSwapTool() || pos == null) {
            return;
        }
        swapForBlock(mc, pos, syncCarriedItem);
    }

    public static void onContinueDestroyBlock(Minecraft mc, BlockPos pos, Runnable syncCarriedItem) {
        if (!EspConfig.get().autoSwapTool() || pos == null || pos.equals(lastMinedPos)) {
            return;
        }
        swapForBlock(mc, pos, syncCarriedItem);
    }

    private static void swapForBlock(Minecraft mc, BlockPos pos, Runnable syncCarriedItem) {
        if (mc == null || mc.player == null || mc.level == null || mc.player.isCreative() || mc.screen != null) {
            return;
        }

        Inventory inv = mc.player.getInventory();
        int currentSlot = inv.getSelectedSlot();
        if (previousSlot != -1 && currentSlot != swappedToSlot) {
            previousSlot = -1;
            swappedToSlot = -1;
        }

        lastMinedPos = pos.immutable();

        BlockState state = mc.level.getBlockState(pos);
        if (state.isAir() || state.getDestroySpeed(mc.level, pos) < 0.0f) {
            return;
        }

        int bestSlot = findBestHotbarSlot(inv, state, currentSlot);
        if (bestSlot == -1 || bestSlot == currentSlot) {
            return;
        }

        if (previousSlot == -1) {
            previousSlot = currentSlot;
        }
        swappedToSlot = bestSlot;
        inv.setSelectedSlot(bestSlot);
        if (syncCarriedItem != null) {
            syncCarriedItem.run();
        }
    }

    public static void onClientTick(Minecraft mc) {
        if (previousSlot == -1) {
            lastMinedPos = null;
            return;
        }
        if (mc == null || mc.player == null || mc.level == null) {
            reset();
            return;
        }
        Inventory inv = mc.player.getInventory();
        if (mc.screen != null || inv.getSelectedSlot() != swappedToSlot) {
            reset();
            return;
        }
        if (!mc.options.keyAttack.isDown()) {
            int restore = previousSlot;
            reset();
            if (restore >= 0 && restore <= 8) {
                inv.setSelectedSlot(restore);
                if (mc.gameMode instanceof CarriedItemSync sync) {
                    sync.externalEsp$syncCarriedItem();
                }
            }
        }
    }

    private static void reset() {
        previousSlot = -1;
        swappedToSlot = -1;
        lastMinedPos = null;
    }

    public static int findBestHotbarSlot(Inventory inv, BlockState state, int currentSlot) {
        ItemStack currentStack = inv.getItem(currentSlot);
        double currentScore = Math.max(1.0, scoreStack(currentStack, state));

        int bestSlot = currentSlot;
        double bestScore = currentScore;

        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = inv.getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }
            double score = scoreStack(stack, state);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = slot;
            }
        }

        if (bestSlot != currentSlot && bestScore > currentScore && bestScore > 1.0) {
            return bestSlot;
        }
        return -1;
    }

    private static double scoreStack(ItemStack stack, BlockState state) {
        if (stack == null || stack.isEmpty()) {
            return 1.0;
        }
        return scoreTool(
            stack.isCorrectToolForDrops(state),
            stack.getDestroySpeed(state),
            stack.isDamageableItem() ? stack.getMaxDamage() : 0,
            stack.isDamageableItem() ? stack.getDamageValue() : 0,
            stack.is(ItemTags.SWORDS)
        );
    }

    public static double scoreTool(boolean correctForDrops, float destroySpeed, int maxDamage, int damageValue) {
        return scoreTool(correctForDrops, destroySpeed, maxDamage, damageValue, false);
    }

    /**
     * Pure tool scoring function for deterministic selection & unit testing.
     * Skips damageable tools with remaining durability <= 1, and rejects swords unless
     * they are the proper tool for drops or mine at >= 10.0f speed (e.g. cobweb/bamboo).
     */
    public static double scoreTool(
        boolean correctForDrops,
        float destroySpeed,
        int maxDamage,
        int damageValue,
        boolean isSword
    ) {
        if (maxDamage > 0 && (maxDamage - damageValue) <= 1) {
            return -1.0;
        }
        if (isSword && !correctForDrops && destroySpeed < 10.0f) {
            return -1.0;
        }
        double score = destroySpeed;
        if (correctForDrops) {
            score += 10_000.0;
        }
        return score;
    }
}
