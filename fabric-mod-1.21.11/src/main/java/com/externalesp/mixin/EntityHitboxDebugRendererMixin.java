package com.externalesp.mixin;

import com.externalesp.EspConfig;
import com.externalesp.HitboxExpand;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.debug.EntityHitboxDebugRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(EntityHitboxDebugRenderer.class)
public abstract class EntityHitboxDebugRendererMixin {
    @ModifyExpressionValue(
        method = "showHitboxes",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getBoundingBox()Lnet/minecraft/world/phys/AABB;", ordinal = 0)
    )
    private AABB externalEsp$expandDebugHitbox(AABB original, Entity entity, float partialTicks, boolean isServerEntity) {
        if (isServerEntity) {
            return original;
        }
        Minecraft mc = Minecraft.getInstance();
        EspConfig config = EspConfig.get();
        if (mc != null && HitboxExpand.affects(entity, mc.player, config)) {
            return original.inflate(config.hitboxExpand());
        }
        return original;
    }
}
