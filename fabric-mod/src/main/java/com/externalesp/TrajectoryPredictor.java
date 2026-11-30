package com.externalesp;

import com.externalesp.mixin.AbstractArrowAccessor;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.arrow.ThrownTrident;
import net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.AbstractWindCharge;
import net.minecraft.world.entity.projectile.throwableitemprojectile.AbstractThrownPotion;
import net.minecraft.world.entity.projectile.throwableitemprojectile.Snowball;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEgg;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownExperienceBottle;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.EggItem;
import net.minecraft.world.item.EnderpearlItem;
import net.minecraft.world.item.ExperienceBottleItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SnowballItem;
import net.minecraft.world.item.ThrowablePotionItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.WindChargeItem;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Predicts projectile trajectories for held throwable/ranged items (bow, crossbow incl. multishot,
 * ender pearl, wind charge, trident, potions, XP bottle, snowball, egg) and in-flight projectiles.
 */
public final class TrajectoryPredictor {
    public static final int MAX_TICKS = 140;
    private static final int MAX_IN_FLIGHT = 10;
    public static final float MULTISHOT_SPREAD_DEG = 10.0f;
    private static final ThreadLocal<Boolean> SIMULATING = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final BlockPos.MutableBlockPos FLUID_POS = new BlockPos.MutableBlockPos();

    private TrajectoryPredictor() {
    }

    public record PredictedTrail(String color, List<Vec3> worldPoints, Vec3 hitPos, String hitLabel) {
    }

    public record MotionSpec(
        double speed,
        double gravity,
        double airDrag,
        double waterDrag,
        float pitchOffsetDeg,
        boolean multishot,
        String color,
        String label
    ) {
        public MotionSpec(double speed, double gravity, double airDrag, double waterDrag, String color, String label) {
            this(speed, gravity, airDrag, waterDrag, 0.0f, false, color, label);
        }
    }

    public record FreeArcResult(List<Vec3> points, Vec3 hitPos, int ticks) {
    }

    /**
     * Returns true while trajectory raycasting is running so client-side hitbox expansion does not
     * distort server-side projectile hit predictions.
     */
    public static boolean isSimulating() {
        return SIMULATING.get();
    }

    static <T> T runIsolatedSimulation(Supplier<T> action) {
        SIMULATING.set(Boolean.TRUE);
        try {
            return action.get();
        } finally {
            SIMULATING.set(Boolean.FALSE);
        }
    }

    public static float bowPowerForTicks(int useTicks) {
        float t = useTicks / 20.0f;
        float p = (t * t + t * 2.0f) / 3.0f;
        return Math.min(1.0f, Math.max(0.0f, p));
    }

    public static Vec3 launchVelocity(float yawDeg, float pitchDeg, double speed) {
        return launchVelocity(yawDeg, pitchDeg, 0.0f, speed);
    }

    /**
     * Computes launch velocity from yaw/pitch with an optional pitch offset (e.g. -20 deg for potions/XP bottles).
     */
    public static Vec3 launchVelocity(float yawDeg, float pitchDeg, float pitchOffsetDeg, double speed) {
        double yawRad = Math.toRadians(yawDeg);
        double pitchRad = Math.toRadians(pitchDeg + pitchOffsetDeg);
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

        List<PredictedTrail> trails = new ArrayList<>(6);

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
            float baseYaw = player.getYRot(partialTicks);
            float basePitch = player.getXRot(partialTicks);

            if (heldSpec.multishot()) {
                float[] yawOffsets = {-MULTISHOT_SPREAD_DEG, 0.0f, MULTISHOT_SPREAD_DEG};
                for (float yawOff : yawOffsets) {
                    Vec3 vel = launchVelocity(baseYaw + yawOff, basePitch, heldSpec.pitchOffsetDeg(), heldSpec.speed());
                    PredictedTrail trail = simulateInWorld(
                        level, player, player, startPos, vel,
                        heldSpec.gravity(), heldSpec.airDrag(), heldSpec.waterDrag(),
                        heldSpec.color(), yawOff == 0.0f ? heldSpec.label() : "", true
                    );
                    if (trail != null) {
                        trails.add(trail);
                    }
                }
            } else {
                Vec3 startVel = launchVelocity(baseYaw, basePitch, heldSpec.pitchOffsetDeg(), heldSpec.speed());
                PredictedTrail heldTrail = simulateInWorld(
                    level, player, player, startPos, startVel,
                    heldSpec.gravity(), heldSpec.airDrag(), heldSpec.waterDrag(),
                    heldSpec.color(), heldSpec.label(), true
                );
                if (heldTrail != null) {
                    trails.add(heldTrail);
                }
            }
        }

        // 2. In-flight arrows, pearls, wind charges, potions, XP bottles, snowballs, eggs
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
                Vec3 pos = lerpedPos(arrow, partialTicks);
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
                Vec3 pos = lerpedPos(pearl, partialTicks);
                double gravity = pearl.isNoGravity() ? 0.0 : 0.03;
                PredictedTrail trail = simulateInWorld(
                    level, pearl, pearl, pos, vel, gravity, 0.99, 0.8, "#FF66CC", "Pearl", false
                );
                if (trail != null) {
                    trails.add(trail);
                    inFlightCount++;
                }
            } else if (entity instanceof AbstractWindCharge charge) {
                Vec3 vel = charge.getDeltaMovement();
                if (vel.lengthSqr() < 1e-4) {
                    continue;
                }
                Vec3 pos = lerpedPos(charge, partialTicks);
                PredictedTrail trail = simulateInWorld(
                    level, charge, charge, pos, vel, 0.0, 1.0, 1.0, "#AAFFFF", "Wind Charge", false
                );
                if (trail != null) {
                    trails.add(trail);
                    inFlightCount++;
                }
            } else if (entity instanceof AbstractThrownPotion potion) {
                Vec3 vel = potion.getDeltaMovement();
                if (vel.lengthSqr() < 1e-4) {
                    continue;
                }
                Vec3 pos = lerpedPos(potion, partialTicks);
                double gravity = potion.isNoGravity() ? 0.0 : 0.05;
                PredictedTrail trail = simulateInWorld(
                    level, potion, potion, pos, vel, gravity, 0.99, 0.8, "#CC88FF", "Potion", false
                );
                if (trail != null) {
                    trails.add(trail);
                    inFlightCount++;
                }
            } else if (entity instanceof ThrownExperienceBottle bottle) {
                Vec3 vel = bottle.getDeltaMovement();
                if (vel.lengthSqr() < 1e-4) {
                    continue;
                }
                Vec3 pos = lerpedPos(bottle, partialTicks);
                double gravity = bottle.isNoGravity() ? 0.0 : 0.07;
                PredictedTrail trail = simulateInWorld(
                    level, bottle, bottle, pos, vel, gravity, 0.99, 0.8, "#99FF66", "XP", false
                );
                if (trail != null) {
                    trails.add(trail);
                    inFlightCount++;
                }
            } else if (entity instanceof Snowball || entity instanceof ThrownEgg) {
                Vec3 vel = entity.getDeltaMovement();
                if (vel.lengthSqr() < 1e-4) {
                    continue;
                }
                Vec3 pos = lerpedPos(entity, partialTicks);
                double gravity = entity.isNoGravity() ? 0.0 : 0.03;
                String label = entity instanceof Snowball ? "Snowball" : "Egg";
                PredictedTrail trail = simulateInWorld(
                    level, entity, entity, pos, vel, gravity, 0.99, 0.8, "#AADDFF", label, false
                );
                if (trail != null) {
                    trails.add(trail);
                    inFlightCount++;
                }
            }
        }

        return trails;
    }

    private static Vec3 lerpedPos(Entity e, float partialTicks) {
        return new Vec3(
            Mth.lerp(partialTicks, e.xOld, e.getX()),
            Mth.lerp(partialTicks, e.yOld, e.getY()),
            Mth.lerp(partialTicks, e.zOld, e.getZ())
        );
    }

    private static boolean hasMultishot(ItemStack stack) {
        ItemEnchantments ench = stack.getEnchantments();
        if (ench == null || ench.isEmpty()) {
            return false;
        }
        for (Object2IntMap.Entry<Holder<Enchantment>> entry : ench.entrySet()) {
            if (entry.getIntValue() > 0 && entry.getKey().is(Enchantments.MULTISHOT)) {
                return true;
            }
        }
        return false;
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
            return new MotionSpec(vel, 0.05, 0.99, 0.6, 0.0f, false, "#FFDD44", "Bow");
        }
        if (item instanceof CrossbowItem) {
            ChargedProjectiles charged = stack.get(DataComponents.CHARGED_PROJECTILES);
            if (charged == null || charged.isEmpty()) {
                return null;
            }
            boolean rocket = charged.contains(Items.FIREWORK_ROCKET);
            double vel = rocket ? 1.6 : 3.15;
            double gravity = rocket ? 0.0 : 0.05;
            double drag = rocket ? 1.0 : 0.99;
            return new MotionSpec(vel, gravity, drag, 0.6, 0.0f, hasMultishot(stack), "#FFDD44", "Crossbow");
        }
        if (item instanceof EnderpearlItem) {
            return new MotionSpec(1.5, 0.03, 0.99, 0.8, 0.0f, false, "#00FFFF", "Pearl");
        }
        if (item instanceof WindChargeItem) {
            return new MotionSpec(1.5, 0.0, 1.0, 1.0, 0.0f, false, "#AAFFFF", "Wind Charge");
        }
        if (item instanceof ThrowablePotionItem) {
            return new MotionSpec(0.5, 0.05, 0.99, 0.8, -20.0f, false, "#CC88FF", "Potion");
        }
        if (item instanceof ExperienceBottleItem) {
            return new MotionSpec(0.7, 0.07, 0.99, 0.8, -20.0f, false, "#99FF66", "XP");
        }
        if (item instanceof SnowballItem) {
            return new MotionSpec(1.5, 0.03, 0.99, 0.8, 0.0f, false, "#AADDFF", "Snowball");
        }
        if (item instanceof EggItem) {
            return new MotionSpec(1.5, 0.03, 0.99, 0.8, 0.0f, false, "#AADDFF", "Egg");
        }
        if (item instanceof TridentItem) {
            return new MotionSpec(2.5, 0.05, 0.99, 0.99, 0.0f, false, "#44EEFF", "Trident");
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
        SIMULATING.set(Boolean.TRUE);
        try {
            List<Vec3> pts = new ArrayList<>(48);
            Vec3 pos = startPos;
            Vec3 vel = startVel;
            Vec3 hitPos = null;
            String hitTargetName = null;
            Predicate<Entity> entityPredicate = e -> e != ignoreEntity && !e.isSpectator() && e.isAlive() && e.isPickable();

            if (!skipFirstPointForHeld) {
                pts.add(pos);
            }

            int minY = level.getMinY();
            int maxY = level.getMaxY() + 64;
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
                    entityPredicate,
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
                if (pos.y < minY || pos.y > maxY) {
                    hitPos = pos;
                    break;
                }

                FLUID_POS.set(Mth.floor(pos.x), Mth.floor(pos.y), Mth.floor(pos.z));
                boolean inWater = waterDrag != airDrag && level.getFluidState(FLUID_POS).is(FluidTags.WATER);
                double drag = inWater ? waterDrag : airDrag;
                vel = (drag == 1.0 && gravity == 0.0) ? vel : vel.scale(drag).add(0.0, -gravity, 0.0);
            }

            if (pts.size() < 2) {
                return null;
            }
            if (hitPos == null) {
                hitPos = pts.get(pts.size() - 1);
            }
            String hitLabel = "";
            if (label != null && !label.isEmpty()) {
                int distM = (int) Math.round(startPos.distanceTo(hitPos));
                hitLabel = hitTargetName != null
                    ? label + " -> " + hitTargetName + " " + distM + "m"
                    : label + " " + distM + "m";
            }
            return new PredictedTrail(color, pts, hitPos, hitLabel);
        } finally {
            SIMULATING.set(Boolean.FALSE);
        }
    }
}
