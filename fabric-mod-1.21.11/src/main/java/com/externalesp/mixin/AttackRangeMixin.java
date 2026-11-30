package com.externalesp.mixin;

import com.externalesp.EspConfig;
import com.externalesp.HitboxExpand;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.ToDoubleFunction;

@Mixin(AttackRange.class)
public abstract class AttackRangeMixin {
    @ModifyExpressionValue(
        method = "isInRange(Lnet/minecraft/world/entity/LivingEntity;Ljava/util/function/ToDoubleFunction;D)Z",
        at = @At(value = "FIELD", target = "Lnet/minecraft/world/item/component/AttackRange;hitboxMargin:F", opcode = Opcodes.GETFIELD)
    )
    private float externalEsp$expandAttackRangeMargin(float original, LivingEntity attacker, ToDoubleFunction<Vec3> distanceFunction, double extraBuffer) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !(attacker instanceof LocalPlayer) || attacker != mc.player || !attacker.level().isClientSide()) {
            return original;
        }
        EspConfig config = EspConfig.get();
        float expand = config.hitboxExpand();
        if (expand <= 0.0F) {
            return original;
        }
        if (mc.hitResult instanceof EntityHitResult ehr && !HitboxExpand.affects(ehr.getEntity(), attacker, config)) {
            return original;
        }
        return original + expand;
    }
}
