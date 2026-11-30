package com.externalesp.mixin;

import com.externalesp.AutoShield;
import com.externalesp.AutoSwapTool;
import com.externalesp.EspConfig;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "tick", at = @At("TAIL"))
    private void externalEsp$onTick(CallbackInfo ci) {
        EspConfig.tickPoll();
        Minecraft mc = (Minecraft) (Object) this;
        AutoSwapTool.onClientTick(mc);
        AutoShield.onClientTick(mc);
    }
}
