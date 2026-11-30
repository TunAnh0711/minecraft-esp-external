package com.externalesp.mixin;

import com.externalesp.EspConfig;
import com.externalesp.HitboxExpand;
import com.externalesp.TrajectoryPredictor;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.datafixers.util.Either;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;
import java.util.function.Predicate;

/**
 * Extends client-side hitbox expansion to Minecraft 26.3 piercing weapons (spears) via
 * {@link ProjectileUtil#getHitEntitiesAlong} while respecting {@code hitboxPlayersOnly}.
 */
@Mixin(ProjectileUtil.class)
public abstract class ProjectileUtilMixin {
    @Unique
    private static final ThreadLocal<Float> externalEsp$piercingExpand = ThreadLocal.withInitial(() -> 0.0F);

    @ModifyExpressionValue(
        method = "getHitEntitiesAlong(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/item/component/AttackRange;Ljava/util/function/Predicate;Lnet/minecraft/world/level/ClipContext$Block;)Lcom/mojang/datafixers/util/Either;",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/component/AttackRange;hitboxMargin()F")
    )
    private static float externalEsp$expandPiercingMargin(
        float original,
        Entity source,
        AttackRange attackRange,
        Predicate<Entity> predicate,
        ClipContext.Block clipBlock
    ) {
        externalEsp$piercingExpand.set(0.0F);
        if (TrajectoryPredictor.isSimulating()) {
            return original;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !(source instanceof LocalPlayer) || source != mc.player || !source.level().isClientSide()) {
            return original;
        }
        float expand = EspConfig.get().hitboxExpand();
        if (expand <= 0.0F) {
            return original;
        }
        externalEsp$piercingExpand.set(expand);
        return original + expand;
    }

    @Inject(
        method = "getHitEntitiesAlong(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/item/component/AttackRange;Ljava/util/function/Predicate;Lnet/minecraft/world/level/ClipContext$Block;)Lcom/mojang/datafixers/util/Either;",
        at = @At("RETURN")
    )
    private static void externalEsp$clearPiercingExpand(
        Entity source,
        AttackRange attackRange,
        Predicate<Entity> predicate,
        ClipContext.Block clipBlock,
        CallbackInfoReturnable<Either<BlockHitResult, Collection<EntityHitResult>>> cir
    ) {
        externalEsp$piercingExpand.set(0.0F);
    }

    @WrapOperation(
        method = "getManyEntityHitResult(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;FLnet/minecraft/world/level/ClipContext$Block;ZZ)Ljava/util/Collection;",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/phys/AABB;inflate(D)Lnet/minecraft/world/phys/AABB;")
    )
    private static AABB externalEsp$filterPiercingTargetMargin(
        AABB instance,
        double margin,
        Operation<AABB> original,
        @Local(argsOnly = true) Entity source,
        @Local(ordinal = 1) Entity candidate
    ) {
        float extra = externalEsp$piercingExpand.get();
        if (extra > 0.0F && !HitboxExpand.affects(candidate, source, EspConfig.get())) {
            return original.call(instance, Math.max(0.0, margin - extra));
        }
        return original.call(instance, margin);
    }
}
