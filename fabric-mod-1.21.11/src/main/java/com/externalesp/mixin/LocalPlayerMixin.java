package com.externalesp.mixin;

import com.externalesp.HitboxExpand;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LocalPlayer.class)
public abstract class LocalPlayerMixin {
    @Inject(method = "raycastHitResult", at = @At("RETURN"), cancellable = true)
    private void externalEsp$expandHitbox(float partialTick, Entity camera, CallbackInfoReturnable<HitResult> cir) {
        HitResult original = cir.getReturnValue();
        HitResult expanded = HitboxExpand.apply((LocalPlayer) (Object) this, camera, partialTick, original);
        if (expanded != original) {
            cir.setReturnValue(expanded);
        }
    }
}
