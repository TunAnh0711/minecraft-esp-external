package com.externalesp;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Client-side hitbox expansion applied to crosshair raycasting ({@code LocalPlayer#raycastHitResult}),
 * {@code AttackRange} weapon range checks, and {@code F3+B} debug hitboxes.
 *
 * <p>Hooking {@code raycastHitResult} directly avoids vanilla's broad-phase {@code searchBox} cap and
 * works uniformly for bare hands, standard tools, and weapons with {@code DataComponents.ATTACK_RANGE}.
 */
public final class HitboxExpand {
    private HitboxExpand() {
    }

    public static boolean affects(Entity entity, Entity localPlayer, EspConfig config) {
        if (config == null || !(config.hitboxExpand() > 0.0F) || entity == null || entity == localPlayer) {
            return false;
        }
        if (!entity.isPickable() || entity.isSpectator()) {
            return false;
        }
        return !config.hitboxPlayersOnly() || entity instanceof Player;
    }

    public static HitResult apply(LocalPlayer player, Entity camera, float partialTick, HitResult original) {
        EspConfig config = EspConfig.get();
        float expand = config.hitboxExpand();
        if (!(expand > 0.0F) || player == null || camera == null || player.isSpectator()) {
            return original;
        }
        if (original instanceof EntityHitResult) {
            return original;
        }

        AttackRange attackRange = player.getActiveItem().get(DataComponents.ATTACK_RANGE);
        double range = player.entityInteractionRange();
        double baseMargin = 0.0;
        if (attackRange != null) {
            range = Math.max(range, attackRange.effectiveMaxRange(player));
            baseMargin = attackRange.hitboxMargin();
        }
        if (range <= 0.0) {
            return original;
        }

        Vec3 eye = camera.getEyePosition(partialTick);
        Vec3 view = camera.getViewVector(partialTick);
        Vec3 end = eye.add(view.scale(range));
        double maxSq = range * range;
        double blockLimitSq = Double.POSITIVE_INFINITY;
        if (original != null && original.getType() == HitResult.Type.BLOCK) {
            blockLimitSq = original.getLocation().distanceToSqr(eye);
            maxSq = Math.min(maxSq, blockLimitSq);
        }

        Entity best = null;
        Vec3 bestHit = null;
        double bestSq = maxSq;
        double bestCenterSq = Double.POSITIVE_INFINITY;
        AABB search = new AABB(eye, end).inflate(expand + baseMargin + 1.0);
        for (Entity e : player.level().getEntities(camera, search, EntitySelector.CAN_BE_PICKED)) {
            if (!affects(e, player, config) || e.getRootVehicle() == camera.getRootVehicle()) {
                continue;
            }
            AABB box = e.getBoundingBox();
            boolean allowInside = e.canBePickedFromInside()
                && canPickInside(box, eye, view, blockLimitSq);
            Vec3 hit = clipExpanded(
                box,
                e.getPickRadius() + baseMargin + expand,
                eye,
                end,
                allowInside
            );
            if (hit == null) {
                continue;
            }
            double sq = eye.distanceToSqr(hit);
            double centerSq = eye.distanceToSqr(box.getCenter());
            if (sq < bestSq - 1e-9 || (sq <= bestSq + 1e-9 && centerSq < bestCenterSq)) {
                bestSq = sq;
                bestCenterSq = centerSq;
                best = e;
                bestHit = hit;
            }
        }
        return best == null ? original : new EntityHitResult(best, bestHit);
    }

    /** Prevents expanded hitboxes of entities behind walls or behind the camera from hijacking clicks. */
    public static boolean canPickInside(AABB vanillaBox, Vec3 eye, Vec3 viewDir, double blockLimitSq) {
        if (vanillaBox.contains(eye)) {
            return true;
        }
        if (viewDir.dot(vanillaBox.getCenter().subtract(eye)) <= 0.0) {
            return false;
        }
        return vanillaBox.distanceToSqr(eye) <= blockLimitSq;
    }

    /** Hit point of segment from-&gt;to on {@code box} inflated by {@code margin}; {@code from} if inside and allowed. */
    public static Vec3 clipExpanded(AABB box, double margin, Vec3 from, Vec3 to, boolean allowInside) {
        AABB inflated = box.inflate(margin);
        if (inflated.contains(from)) {
            return allowInside ? from : null;
        }
        return inflated.clip(from, to).orElse(null);
    }
}
