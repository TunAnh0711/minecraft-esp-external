package com.externalesp.mixin;

import com.externalesp.EspBridge;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    @Unique
    private static final boolean IRIS_LOADED = FabricLoader.getInstance().isModLoaded("iris");

    @Unique
    private static boolean irisResolved;

    @Unique
    private static Method irisGetInstance;

    @Unique
    private static Method irisIsShaderPackInUse;

    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    private Camera mainCamera;

    @Shadow
    @Final
    private GameRenderState gameRenderState;

    @Shadow
    protected abstract void bobView(final CameraRenderState cameraState, final PoseStack poseStack);

    @Shadow
    protected abstract void bobHurt(final CameraRenderState cameraState, final PoseStack poseStack);

    @Unique
    private final PoseStack externalEsp$bobPose = new PoseStack();

    @Unique
    private final Matrix4f externalEsp$inverseBob = new Matrix4f();

    @Unique
    private final Matrix4f externalEsp$correctedView = new Matrix4f();

    @Inject(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;render3dHud(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V"
        )
    )
    private void externalEsp$onRenderLevel(
        CallbackInfo ci,
        @Local(name = "projectionMatrix") Matrix4f projectionMatrix,
        @Local(name = "cameraState") CameraRenderState cameraState,
        @Local(name = "worldPartialTicks") float worldPartialTicks
    ) {
        Matrix4fc viewMatrix = cameraState.viewRotationMatrix;
        if (externalEsp$isIrisShaderPackInUse()) {
            CameraRenderState bobState = this.gameRenderState.levelRenderState.cameraRenderState;
            this.externalEsp$bobPose.pushPose();
            this.bobHurt(bobState, this.externalEsp$bobPose);
            if (this.minecraft.options.bobView().get()) {
                this.bobView(bobState, this.externalEsp$bobPose);
            }
            this.externalEsp$inverseBob.set(this.externalEsp$bobPose.last().pose()).invert();
            this.externalEsp$bobPose.popPose();
            viewMatrix = this.externalEsp$correctedView.set(viewMatrix).mul(this.externalEsp$inverseBob);
        }

        EspBridge.onRenderLevel(
            this.minecraft,
            projectionMatrix,
            viewMatrix,
            this.mainCamera.position(),
            worldPartialTicks
        );
    }

    @Unique
    private static boolean externalEsp$isIrisShaderPackInUse() {
        if (!IRIS_LOADED) {
            return false;
        }
        try {
            if (!irisResolved) {
                irisResolved = true;
                Class<?> irisApiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                irisGetInstance = irisApiClass.getMethod("getInstance");
                irisIsShaderPackInUse = irisApiClass.getMethod("isShaderPackInUse");
            }
            if (irisGetInstance == null || irisIsShaderPackInUse == null) {
                return false;
            }
            Object apiInstance = irisGetInstance.invoke(null);
            return apiInstance != null && Boolean.TRUE.equals(irisIsShaderPackInUse.invoke(apiInstance));
        } catch (Throwable ignored) {
            irisGetInstance = null;
            irisIsShaderPackInUse = null;
            return false;
        }
    }
}
