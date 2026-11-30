package com.externalesp;

import com.externalesp.mixin.AbstractArrowAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.arrow.ThrownTrident;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.EggItem;
import net.minecraft.world.item.EnderpearlItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SnowballItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Predicts projectile trajectories for held throwable/ranged items and in-flight arrows/pearls.
 */
public final class TrajectoryPredictor {
    public static final int MAX_TICKS = 140;
    private static final int MAX_IN_FLIGHT = 8;
    private static volatile Thread simulatingThread;

    private TrajectoryPredictor() {
    }

    public static boolean isSimulating() {
        return Thread.currentThread() == simulatingThread;
    }

    public record PredictedTrail(String color, List<Vec3> worldPoints, Vec3 hitPos, String hitLabel) {
    }

    public record MotionSpec(double speed, double gravity, double airDrag, double waterDrag, String color, String label) {
    }

    public record FreeArcResult(List<Vec3> points, Vec3 hitPos, int ticks) {
    }

    public static float bowPowerForTicks(int useTicks) {
        float t = useTicks / 20.0f;
        float p = (t * t + t * 2.0f) / 3.0f;
        return Math.min(1.0f, Math.max(0.0f, p));
    }

    public static Vec3 launchVelocity(float yawDeg, float pitchDeg, double speed) {
        double yawRad = Math.toRadians(yawDeg);
        double pitchRad = Math.toRadians(pitchDeg);
        double cosPitch = Math.cos(pitchRad);
        double dx = -Math.sin(yawRad) * cosPitch;
        double dy = -Math.sin(pitchRad);
        double dz = Math.cos(yawRad) * cosPitch;
        return new Vec3(dx, dy, dz).normalize().scale(speed);
    }

    /**
     * Pure physics simulation against a flat ground plane (y <= groundY) for unit testing.
     */
    public static FreeArcResult simulateFreeArc(
        Vec3 startPos,
        Vec3 startVel,
        double gravity,
        double drag,
        int maxTicks,
        double groundY
    ) {
        List<Vec3> pts = new ArrayList<>(Math.min(maxTicks + 1, 160));
        Vec3 pos = startPos;
        Vec3 vel = startVel;
        pts.add(pos);

        for (int tick = 1; tick <= maxTicks; tick++) {
            Vec3 nextPos = pos.add(vel);
            if (nextPos.y <= groundY) {
                double denom = pos.y - nextPos.y;
                double frac = denom > 1e-9 ? (pos.y - groundY) / denom : 1.0;
                frac = Math.max(0.0, Math.min(1.0, frac));
                Vec3 hit = new Vec3(
                    pos.x + (nextPos.x - pos.x) * frac,
                    groundY,
                    pos.z + (nextPos.z - pos.z) * frac
                );
                pts.add(hit);
                return new FreeArcResult(pts, hit, tick);
            }
            pts.add(nextPos);
            pos = nextPos;
            vel = vel.scale(drag).add(0.0, -gravity, 0.0);
        }

        return new FreeArcResult(pts, pos, maxTicks);
    }

    public static List<PredictedTrail> predictAll(Minecraft mc, float partialTicks) {
        ClientLevel level = mc.level;
        LocalPlayer player = mc.player;
        if (level == null || player == null) {
            return List.of();
        }

        List<PredictedTrail> trails = new ArrayList<>(4);

        // 1. Held projectile item (mainhand first, then offhand)
        MotionSpec heldSpec = resolveHeldSpec(player, player.getMainHandItem());
        if (heldSpec == null) {
            heldSpec = resolveHeldSpec(player, player.getOffhandItem());
        }
        if (heldSpec != null) {
            double px = Mth.lerp(partialTicks, player.xOld, player.getX());
            double py = Mth.lerp(partialTicks, player.yOld, player.getY()) + player.getEyeHeight() - 0.1;
            double pz = Mth.lerp(partialTicks, player.zOld, player.getZ());
            Vec3 startPos = new Vec3(px, py, pz);
            Vec3 startVel = launchVelocity(player.getYRot(partialTicks), player.getXRot(partialTicks), heldSpec.speed());

            PredictedTrail heldTrail = simulateInWorld(
                level, player, player, startPos, startVel,
                heldSpec.gravity(), heldSpec.airDrag(), heldSpec.waterDrag(),
                heldSpec.color(), heldSpec.label(), true
            );
            if (heldTrail != null) {
                trails.add(heldTrail);
            }
        }

        // 2. In-flight arrows and ender pearls
        int inFlightCount = 0;
        for (Entity entity : level.entitiesForRendering()) {
            if (inFlightCount >= MAX_IN_FLIGHT) {
                break;
            }
            if (entity instanceof AbstractArrow arrow) {
                if (((AbstractArrowAccessor) arrow).externalEsp$isInGround()) {
                    continue;
                }
                if (arrow instanceof ThrownTrident trident && trident.noPhysics) {
                    continue;
                }
                Vec3 vel = arrow.getDeltaMovement();
                if (vel.lengthSqr() < 1e-4) {
                    continue;
                }
                Vec3 pos = new Vec3(
                    Mth.lerp(partialTicks, arrow.xOld, arrow.getX()),
                    Mth.lerp(partialTicks, arrow.yOld, arrow.getY()),
                    Mth.lerp(partialTicks, arrow.zOld, arrow.getZ())
                );
                double gravity = arrow.isNoGravity() ? 0.0 : 0.05;
                double waterDrag = arrow instanceof ThrownTrident ? 0.99 : 0.6;
                String label = arrow instanceof ThrownTrident ? "Trident" : "Arrow";
                PredictedTrail trail = simulateInWorld(
                    level, arrow, arrow, pos, vel, gravity, 0.99, waterDrag, "#FF66CC", label, false
                );
                if (trail != null) {
                    trails.add(trail);
                    inFlightCount++;
                }
            } else if (entity instanceof ThrownEnderpearl pearl) {
                Vec3 vel = pearl.getDeltaMovement();
                if (vel.lengthSqr() < 1e-4) {
                    continue;
                }
                Vec3 pos = new Vec3(
                    Mth.lerp(partialTicks, pearl.xOld, pearl.getX()),
                    Mth.lerp(partialTicks, pearl.yOld, pearl.getY()),
                    Mth.lerp(partialTicks, pearl.zOld, pearl.getZ())
                );
                double gravity = pearl.isNoGravity() ? 0.0 : 0.03;
                PredictedTrail trail = simulateInWorld(
                    level, pearl, pearl, pos, vel, gravity, 0.99, 0.8, "#FF66CC", "Pearl", false
                );
                if (trail != null) {
                    trails.add(trail);
                    inFlightCount++;
                }
            }
        }

        return trails;
    }

    private static MotionSpec resolveHeldSpec(LocalPlayer player, ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        Item item = stack.getItem();
        if (item instanceof BowItem) {
            double vel;
            if (player.isUsingItem() && player.getUseItem() == stack) {
                float power = bowPowerForTicks(player.getTicksUsingItem());
                vel = Math.max(0.1f, power) * 3.0;
            } else {
                vel = 3.0;
            }
            return new MotionSpec(vel, 0.05, 0.99, 0.6, "#FFDD44", "Bow");
        }
        if (item instanceof CrossbowItem) {
            ChargedProjectiles charged = stack.get(DataComponents.CHARGED_PROJECTILES);
            if (charged == null || charged.isEmpty()) {
                return null;
            }
            double vel = charged.contains(Items.FIREWORK_ROCKET) ? 1.6 : 3.15;
            return new MotionSpec(vel, 0.05, 0.99, 0.6, "#FFDD44", "Crossbow");
        }
        if (item instanceof EnderpearlItem) {
            return new MotionSpec(1.5, 0.03, 0.99, 0.8, "#00FFFF", "Pearl");
        }
        if (item instanceof SnowballItem) {
            return new MotionSpec(1.5, 0.03, 0.99, 0.8, "#AADDFF", "Snowball");
        }
        if (item instanceof EggItem) {
            return new MotionSpec(1.5, 0.03, 0.99, 0.8, "#AADDFF", "Egg");
        }
        if (item instanceof TridentItem) {
            return new MotionSpec(2.5, 0.05, 0.99, 0.99, "#44EEFF", "Trident");
        }
        return null;
    }

    private static PredictedTrail simulateInWorld(
        ClientLevel level,
        Entity clipContextEntity,
        Entity ignoreEntity,
        Vec3 startPos,
        Vec3 startVel,
        double gravity,
        double airDrag,
        double waterDrag,
        String color,
        String label,
        boolean skipFirstPointForHeld
    ) {
        List<Vec3> pts = new ArrayList<>(48);
        Vec3 pos = startPos;
        Vec3 vel = startVel;
        Vec3 hitPos = null;
        String hitTargetName = null;

        if (!skipFirstPointForHeld) {
            pts.add(pos);
        }

        int minY = level.getMinY();
        Thread prevSimThread = simulatingThread;
        simulatingThread = Thread.currentThread();
        try {
            for (int tick = 0; tick < MAX_TICKS; tick++) {
                Vec3 nextPos = pos.add(vel);

                BlockHitResult blockHit = level.clip(new ClipContext(
                    pos, nextPos, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, clipContextEntity
                ));
                Vec3 segmentEnd = blockHit.getType() != HitResult.Type.MISS ? blockHit.getLocation() : nextPos;

                AABB searchBox = new AABB(pos, segmentEnd).inflate(0.5);
                EntityHitResult entityHit = ProjectileUtil.getEntityHitResult(
                    level,
                    clipContextEntity,
                    pos,
                    segmentEnd,
                    searchBox,
                    e -> e != ignoreEntity && !e.isSpectator() && e.isAlive() && e.isPickable(),
                    0.3f
                );

                if (entityHit != null) {
                    hitPos = entityHit.getLocation();
                    pts.add(hitPos);
                    Entity target = entityHit.getEntity();
                    String tn = target.getDisplayName().getString();
                    if (tn != null && !tn.isBlank()) {
                        hitTargetName = tn;
                    }
                    break;
                }

                if (blockHit.getType() != HitResult.Type.MISS) {
                    hitPos = blockHit.getLocation();
                    pts.add(hitPos);
                    break;
                }

                if (!skipFirstPointForHeld || tick >= 1) {
                    pts.add(nextPos);
                }

                pos = nextPos;
                if (pos.y < minY) {
                    hitPos = pos;
                    break;
                }

                boolean inWater = level.getFluidState(BlockPos.containing(pos)).is(FluidTags.WATER);
                double drag = inWater ? waterDrag : airDrag;
                vel = vel.scale(drag).add(0.0, -gravity, 0.0);
            }
        } finally {
            simulatingThread = prevSimThread;
        }

        if (pts.size() < 2) {
            return null;
        }
        if (hitPos == null) {
            hitPos = pts.get(pts.size() - 1);
        }
        int distM = (int) Math.round(startPos.distanceTo(hitPos));
        String hitLabel = hitTargetName != null
            ? label + " -> " + hitTargetName + " " + distM + "m"
            : label + " " + distM + "m";
        return new PredictedTrail(color, pts, hitPos, hitLabel);
    }
}
