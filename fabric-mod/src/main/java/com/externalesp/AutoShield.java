package com.externalesp;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrowableItemProjectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.phys.Vec3;

/**
 * Automatically raises a shield from offhand or hotbar (main slots 0..8) when an incoming
 * projectile, swelling creeper, or close melee attack is detected, then lowers the shield
 * and restores the previous hotbar slot (e.g. torch) once the threat passes.
 */
public final class AutoShield {
    private static final int MIN_HOLD_TICKS = 12;
    private static final int REFRESH_HOLD_TICKS = 6;
    private static final double PROJECTILE_RANGE_SQ = 18.0 * 18.0;
    private static final double CREEPER_RANGE_SQ = 6.5 * 6.5;
    private static final double HOSTILE_MELEE_RANGE_SQ = 3.6 * 3.6;
    private static final double PLAYER_MELEE_RANGE_SQ = 4.2 * 4.2;

    private static boolean active;
    private static int previousSlot = -1;
    private static int shieldSlot = -1;
    private static int holdTicks;

    private AutoShield() {
    }

    public static boolean isActive() {
        return active;
    }

    public static void onPlayerAttack(Minecraft mc) {
        if (!active) {
            return;
        }
        releaseAndRestore(mc);
    }

    public static void onClientTick(Minecraft mc) {
        if (mc == null || mc.player == null || mc.level == null) {
            resetState();
            return;
        }
        LocalPlayer player = mc.player;
        if (!EspConfig.get().autoShield()
            || player.isCreative()
            || player.isSpectator()
            || (mc.gui != null && mc.gui.screen() != null)) {
            if (active) {
                releaseAndRestore(mc);
            }
            return;
        }

        Inventory inv = player.getInventory();
        if (active && shieldSlot != -1 && inv.getSelectedSlot() != shieldSlot) {
            // User manually switched slots: abort auto-restore cleanly.
            mc.options.keyUse.setDown(false);
            resetState();
            return;
        }

        // Don't interrupt an active manual right-click (e.g., eating, bow draw) when we aren't blocking.
        if (!active && (mc.options.keyUse.isDown() || player.isUsingItem() || mc.options.keyAttack.isDown())) {
            return;
        }

        InteractionHand hand = null;
        int targetSlot = -1;
        if (isUsableShield(player, player.getOffhandItem())) {
            hand = InteractionHand.OFF_HAND;
        } else {
            int found = findHotbarShieldSlot(player, inv);
            if (found >= 0) {
                hand = InteractionHand.MAIN_HAND;
                targetSlot = found;
            }
        }

        if (hand == null) {
            if (active) {
                releaseAndRestore(mc);
            }
            return;
        }

        boolean threat = !mc.options.keyAttack.isDown() && detectThreat(player, mc.level);
        if (threat) {
            if (!active) {
                int currentSlot = inv.getSelectedSlot();
                if (hand == InteractionHand.MAIN_HAND && targetSlot != currentSlot) {
                    previousSlot = currentSlot;
                    shieldSlot = targetSlot;
                    inv.setSelectedSlot(targetSlot);
                    if (mc.gameMode instanceof AutoSwapTool.CarriedItemSync sync) {
                        sync.externalEsp$syncCarriedItem();
                    }
                } else {
                    previousSlot = -1;
                    shieldSlot = -1;
                }
                active = true;
                holdTicks = MIN_HOLD_TICKS;
            } else {
                holdTicks = Math.max(holdTicks, REFRESH_HOLD_TICKS);
            }

            mc.options.keyUse.setDown(true);
            if (!player.isUsingItem() && mc.gameMode != null) {
                mc.gameMode.useItem(player, hand);
            }
            return;
        }

        if (active) {
            if (holdTicks > 0) {
                holdTicks--;
                mc.options.keyUse.setDown(true);
                if (!player.isUsingItem() && mc.gameMode != null) {
                    mc.gameMode.useItem(player, hand);
                }
            } else {
                releaseAndRestore(mc);
            }
        }
    }

    private static void releaseAndRestore(Minecraft mc) {
        if (mc != null) {
            mc.options.keyUse.setDown(false);
            if (mc.player != null && mc.gameMode != null && mc.player.isUsingItem()) {
                mc.gameMode.releaseUsingItem(mc.player);
            }
            if (mc.player != null && previousSlot >= 0 && previousSlot <= 8) {
                Inventory inv = mc.player.getInventory();
                if (shieldSlot == -1 || inv.getSelectedSlot() == shieldSlot) {
                    inv.setSelectedSlot(previousSlot);
                    if (mc.gameMode instanceof AutoSwapTool.CarriedItemSync sync) {
                        sync.externalEsp$syncCarriedItem();
                    }
                }
            }
        }
        resetState();
    }

    private static void resetState() {
        active = false;
        previousSlot = -1;
        shieldSlot = -1;
        holdTicks = 0;
    }

    private static boolean isUsableShield(LocalPlayer player, ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        boolean shieldLike = stack.getItem() instanceof ShieldItem || stack.has(DataComponents.BLOCKS_ATTACKS);
        return shieldLike && !player.getCooldowns().isOnCooldown(stack);
    }

    private static int findHotbarShieldSlot(LocalPlayer player, Inventory inv) {
        int current = inv.getSelectedSlot();
        if (current >= 0 && current <= 8 && isUsableShield(player, inv.getItem(current))) {
            return current;
        }
        for (int slot = 0; slot < 9; slot++) {
            if (isUsableShield(player, inv.getItem(slot))) {
                return slot;
            }
        }
        return -1;
    }

    private static boolean detectThreat(LocalPlayer player, ClientLevel level) {
        Vec3 playerCenter = player.getBoundingBox().getCenter();
        for (Entity e : level.entitiesForRendering()) {
            if (e == player || !e.isAlive()) {
                continue;
            }
            if (e instanceof AbstractArrow arrow) {
                if (arrow.getDeltaMovement().lengthSqr() > 0.02
                    && isProjectileThreat(arrow.position(), arrow.getDeltaMovement(), playerCenter)) {
                    return true;
                }
            } else if (e instanceof ThrowableItemProjectile || e instanceof AbstractHurtingProjectile) {
                if (e.getDeltaMovement().lengthSqr() > 0.02
                    && isProjectileThreat(e.position(), e.getDeltaMovement(), playerCenter)) {
                    return true;
                }
            } else if (e instanceof Creeper creeper) {
                if (creeper.distanceToSqr(player) <= CREEPER_RANGE_SQ
                    && (creeper.getSwelling(0.0f) > 0.35f || creeper.isIgnited())) {
                    return true;
                }
            } else if (e instanceof Monster || e instanceof Enemy) {
                if (e.distanceToSqr(player) <= HOSTILE_MELEE_RANGE_SQ) {
                    Vec3 toPlayer = playerCenter.subtract(e.getEyePosition());
                    double len = toPlayer.length();
                    if (len < 1e-4 || e.getLookAngle().dot(toPlayer.scale(1.0 / len)) > 0.25) {
                        return true;
                    }
                }
            } else if (e instanceof Player other && !other.isSpectator()) {
                if (other.isSwinging() && other.distanceToSqr(player) <= PLAYER_MELEE_RANGE_SQ) {
                    Vec3 toPlayer = playerCenter.subtract(other.getEyePosition());
                    double len = toPlayer.length();
                    if (len < 1e-4 || other.getLookAngle().dot(toPlayer.scale(1.0 / len)) > 0.35) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Pure geometric check: returns true if a projectile at {@code projPos} moving at {@code projVel}
     * is within 18 blocks, heading toward {@code targetCenter}, and passes within 1.8 blocks of it.
     */
    public static boolean isProjectileThreat(Vec3 projPos, Vec3 projVel, Vec3 targetCenter) {
        if (projPos == null || projVel == null || targetCenter == null) {
            return false;
        }
        double speedSq = projVel.lengthSqr();
        if (speedSq < 0.01) {
            return false;
        }
        Vec3 toTarget = targetCenter.subtract(projPos);
        double distSq = toTarget.lengthSqr();
        if (distSq > PROJECTILE_RANGE_SQ) {
            return false;
        }
        double forward = toTarget.dot(projVel);
        if (forward <= 0.0) {
            return false;
        }
        double t = forward / speedSq;
        if (t > 18.0) {
            return false;
        }
        Vec3 closest = projPos.add(projVel.scale(t));
        return closest.distanceToSqr(targetCenter) <= (1.8 * 1.8);
    }
}
