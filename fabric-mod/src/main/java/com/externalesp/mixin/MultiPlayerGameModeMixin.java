package com.externalesp.mixin;

import com.externalesp.AutoSwapTool;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MultiPlayerGameMode.class)
public abstract class MultiPlayerGameModeMixin implements AutoSwapTool.CarriedItemSync {
    @Shadow
    protected abstract void ensureHasSentCarriedItem();

    @Inject(method = "attack", at = @At("HEAD"))
    private void externalEsp$onAttackEntity(Player player, Entity target, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && player == mc.player) {
            AutoSwapTool.onAttackEntity(mc, this::ensureHasSentCarriedItem);
        }
    }

    @Inject(method = "startDestroyBlock", at = @At("HEAD"))
    private void externalEsp$onStartDestroyBlock(BlockPos pos, Direction direction, CallbackInfoReturnable<Boolean> cir) {
        AutoSwapTool.onStartDestroyBlock(Minecraft.getInstance(), pos, this::ensureHasSentCarriedItem);
    }

    @Inject(method = "continueDestroyBlock", at = @At("HEAD"))
    private void externalEsp$onContinueDestroyBlock(BlockPos pos, Direction direction, CallbackInfoReturnable<Boolean> cir) {
        AutoSwapTool.onContinueDestroyBlock(Minecraft.getInstance(), pos, this::ensureHasSentCarriedItem);
    }

    @Override
    public void externalEsp$syncCarriedItem() {
        ensureHasSentCarriedItem();
    }
}
