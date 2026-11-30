package com.externalesp;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlotGroup;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Automatically swaps to the best hotbar tool when mining blocks or attacking entities
 * (prioritizing Axes over Swords for combat and tool ties), factoring in Efficiency and
 * Silk Touch/Fortune, protecting swords from wasting durability on leaves/grass, respecting
 * manual hotbar switches or open GUIs, and restoring the original slot after mining.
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
        if (pos == null) {
            return;
        }
        lastMinedPos = pos.immutable();
        trySwapForBlock(mc, pos, syncCarriedItem);
    }

    public static void onContinueDestroyBlock(Minecraft mc, BlockPos pos, Runnable syncCarriedItem) {
        if (pos == null || pos.equals(lastMinedPos)) {
            return;
        }
        lastMinedPos = pos.immutable();
        trySwapForBlock(mc, pos, syncCarriedItem);
    }

    /**
     * Swaps to the best melee weapon (prioritizing Axes over Swords) right before attacking an entity.
     * Does not auto-restore after the click so the player stays ready for follow-up combat hits.
     */
    public static void onAttackEntity(Minecraft mc, Runnable syncCarriedItem) {
        AutoShield.onPlayerAttack(mc);
        if (!EspConfig.get().autoSwapTool()) {
            return;
        }
        if (mc == null || mc.player == null || mc.level == null || mc.player.isSpectator()) {
            return;
        }
        if (mc.gui != null && mc.gui.screen() != null) {
            return;
        }

        // Clear any pending mining restore so combat stays on the axe.
        previousSlot = -1;
        swappedToSlot = -1;
        lastMinedPos = null;

        Inventory inv = mc.player.getInventory();
        int currentSlot = inv.getSelectedSlot();
        int bestSlot = findBestWeaponSlot(inv, currentSlot);
        if (bestSlot == -1 || bestSlot == currentSlot) {
            return;
        }

        inv.setSelectedSlot(bestSlot);
        if (syncCarriedItem != null) {
            syncCarriedItem.run();
        }
    }

    private static void trySwapForBlock(Minecraft mc, BlockPos pos, Runnable syncCarriedItem) {
        if (!EspConfig.get().autoSwapTool()) {
            return;
        }
        if (mc == null || mc.player == null || mc.level == null || mc.player.isCreative()) {
            return;
        }

        Inventory inv = mc.player.getInventory();
        int currentSlot = inv.getSelectedSlot();

        if (previousSlot != -1 && ((mc.gui != null && mc.gui.screen() != null) || currentSlot != swappedToSlot)) {
            previousSlot = -1;
            swappedToSlot = -1;
        }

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
        if (mc == null || mc.player == null || mc.level == null) {
            previousSlot = -1;
            swappedToSlot = -1;
            lastMinedPos = null;
            return;
        }
        boolean attackDown = mc.options.keyAttack.isDown();
        if (!attackDown) {
            lastMinedPos = null;
        }
        if (previousSlot == -1) {
            return;
        }
        if ((mc.gui != null && mc.gui.screen() != null) || mc.player.getInventory().getSelectedSlot() != swappedToSlot) {
            previousSlot = -1;
            swappedToSlot = -1;
            return;
        }
        if (!attackDown) {
            int restore = previousSlot;
            previousSlot = -1;
            swappedToSlot = -1;
            if (restore >= 0 && restore <= 8) {
                mc.player.getInventory().setSelectedSlot(restore);
                if (mc.gameMode instanceof CarriedItemSync sync) {
                    sync.externalEsp$syncCarriedItem();
                }
            }
        }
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

    public static int findBestWeaponSlot(Inventory inv, int currentSlot) {
        ItemStack currentStack = inv.getItem(currentSlot);
        double currentScore = Math.max(0.0, scoreWeaponStack(currentStack));

        int bestSlot = currentSlot;
        double bestScore = currentScore;

        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = inv.getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }
            double score = scoreWeaponStack(stack);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = slot;
            }
        }

        return (bestSlot != currentSlot && bestScore > currentScore) ? bestSlot : -1;
    }

    private static double scoreWeaponStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return 0.0;
        }
        double attackDamage = 1.0;
        ItemAttributeModifiers mods = stack.get(DataComponents.ATTRIBUTE_MODIFIERS);
        if (mods != null) {
            for (ItemAttributeModifiers.Entry entry : mods.modifiers()) {
                if (entry.attribute().is(Attributes.ATTACK_DAMAGE)
                    && (entry.slot() == EquipmentSlotGroup.MAINHAND || entry.slot() == EquipmentSlotGroup.ANY)
                    && entry.modifier().operation() == AttributeModifier.Operation.ADD_VALUE) {
                    attackDamage += entry.modifier().amount();
                }
            }
        }
        return scoreWeapon(
            stack.is(ItemTags.AXES),
            stack.is(ItemTags.SWORDS),
            attackDamage,
            stack.isDamageableItem() ? stack.getMaxDamage() : 0,
            stack.isDamageableItem() ? stack.getDamageValue() : 0
        );
    }

    /**
     * Pure combat weapon scorer: prioritizes Axes (+10,000) over Swords (+5,000) and other items,
     * skips nearly broken tools (<= 1 durability remaining), and ranks by attack damage within each tier.
     */
    public static double scoreWeapon(
        boolean isAxe,
        boolean isSword,
        double attackDamage,
        int maxDamage,
        int damageValue
    ) {
        if (maxDamage > 0 && (maxDamage - damageValue) <= 1) {
            return -1.0;
        }
        if (isAxe) {
            return 10_000.0 + attackDamage;
        }
        if (isSword) {
            return 5_000.0 + attackDamage;
        }
        return attackDamage > 1.0 ? attackDamage : 0.0;
    }

    private static double scoreStack(ItemStack stack, BlockState state) {
        if (stack == null || stack.isEmpty()) {
            return 1.0;
        }
        int efficiencyLevel = 0;
        int bonusEnchant = 0;
        ItemEnchantments ench = stack.getEnchantments();
        if (ench != null && !ench.isEmpty()) {
            for (Object2IntMap.Entry<Holder<Enchantment>> entry : ench.entrySet()) {
                int lvl = entry.getIntValue();
                if (lvl <= 0) {
                    continue;
                }
                Holder<Enchantment> holder = entry.getKey();
                if (holder.is(Enchantments.EFFICIENCY)) {
                    efficiencyLevel = lvl;
                } else if (holder.is(Enchantments.FORTUNE) || holder.is(Enchantments.SILK_TOUCH)) {
                    bonusEnchant += lvl;
                }
            }
        }
        return scoreTool(
            stack.isCorrectToolForDrops(state),
            stack.getDestroySpeed(state),
            stack.isDamageableItem() ? stack.getMaxDamage() : 0,
            stack.isDamageableItem() ? stack.getDamageValue() : 0,
            stack.is(ItemTags.SWORDS),
            stack.is(ItemTags.AXES),
            efficiencyLevel,
            bonusEnchant
        );
    }

    public static double scoreTool(boolean correctForDrops, float destroySpeed, int maxDamage, int damageValue) {
        return scoreTool(correctForDrops, destroySpeed, maxDamage, damageValue, false, false, 0, 0);
    }

    public static double scoreTool(
        boolean correctForDrops,
        float destroySpeed,
        int maxDamage,
        int damageValue,
        boolean isSword
    ) {
        return scoreTool(correctForDrops, destroySpeed, maxDamage, damageValue, isSword, false, 0, 0);
    }

    public static double scoreTool(
        boolean correctForDrops,
        float destroySpeed,
        int maxDamage,
        int damageValue,
        boolean isSword,
        int efficiencyLevel,
        int bonusEnchantLevel
    ) {
        return scoreTool(correctForDrops, destroySpeed, maxDamage, damageValue, isSword, false, efficiencyLevel, bonusEnchantLevel);
    }

    /**
     * Pure tool scoring function for deterministic selection & unit testing.
     * Skips damageable tools with remaining durability <= 1, skips swords unless they are
     * the correct tool for drops or mine at >= 10.0f speed (e.g. cobweb / bamboo),
     * applies vanilla's Efficiency bonus (eff^2 + 1) when base speed > 1.0f, gives Axes a slight
     * preference over non-axes on ties, and breaks remaining ties with Silk Touch / Fortune.
     */
    public static double scoreTool(
        boolean correctForDrops,
        float destroySpeed,
        int maxDamage,
        int damageValue,
        boolean isSword,
        boolean isAxe,
        int efficiencyLevel,
        int bonusEnchantLevel
    ) {
        if (maxDamage > 0 && (maxDamage - damageValue) <= 1) {
            return -1.0;
        }
        if (isSword && !correctForDrops && destroySpeed < 10.0f) {
            return -1.0;
        }
        double effectiveSpeed = destroySpeed;
        if (destroySpeed > 1.0f && efficiencyLevel > 0) {
            effectiveSpeed += (double) efficiencyLevel * efficiencyLevel + 1.0;
        }
        double score = effectiveSpeed;
        if (isAxe) {
            score += 0.5;
        }
        if (correctForDrops) {
            score += 10_000.0 + Math.min(bonusEnchantLevel, 5) * 0.25;
        }
        return score;
    }
}
