package org.vivecraft.mixin.client_vr.blaze3d.audio;

import com.mojang.blaze3d.audio.Library;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.vivecraft.client_vr.ClientDataHolderVR;
import org.vivecraft.client_vr.VRState;
import org.vivecraft.client_vr.provider.macstream.MacStreamAudio;
import org.vivecraft.client_vr.settings.VRSettings;

import java.nio.IntBuffer;

@Mixin(Library.class)
public class LibraryVRMixin {

    @Shadow
    private long currentDevice;

    @ModifyVariable(method = "init", at = @At("HEAD"), argsOnly = true)
    private boolean vivecraft$shouldDoHRTF(boolean vanillaHRTF) {
        if (VRState.VR_RUNNING) {
            // don't force HRTF in nonvr
            VRSettings.LOGGER.info("Vivecraft: enabling HRTF: {}",
                ClientDataHolderVR.getInstance().vrSettings.hrtfSelection >= 0);
            return ClientDataHolderVR.getInstance().vrSettings.hrtfSelection >= 0;
        }
        return vanillaHRTF;
    }

    @Inject(method = "openDeviceOrFallback", at = @At("HEAD"), cancellable = true)
    private static void vivecraft$macStreamLoopback(CallbackInfoReturnable<Long> cir) {
        long device = MacStreamAudio.openDevice();
        if (device != 0) {
            cir.setReturnValue(device);
        }
    }

    @ModifyArg(method = "init", at = @At(value = "INVOKE", target = "Lorg/lwjgl/openal/ALC10;alcCreateContext(JLjava/nio/IntBuffer;)J"), index = 1)
    private IntBuffer vivecraft$macStreamFormat(IntBuffer attributes) {
        return MacStreamAudio.contextAttributes(this.currentDevice, attributes);
    }

    @Inject(method = "init", at = @At("TAIL"))
    private void vivecraft$macStreamStart(CallbackInfo ci) {
        MacStreamAudio.deviceReady(this.currentDevice);
    }

    @Inject(method = "cleanup", at = @At("HEAD"))
    private void vivecraft$macStreamStop(CallbackInfo ci) {
        MacStreamAudio.deviceClosing(this.currentDevice);
    }
}
