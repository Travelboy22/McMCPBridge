package dev.claude.testbridge.mixin.voice;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.claude.testbridge.VoiceBridge;

/** The voice chat never opens a real microphone while the bridge is loaded. */
@Pseudo
@Mixin(targets = "de.maxhenkel.voicechat.voice.client.microphone.MicrophoneManager", remap = false)
public class VcMicrophoneManagerMixin {
	@Inject(method = "createMicrophone", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private static void testbridge$fakeMic(CallbackInfoReturnable<Object> cir) {
		Object mic = VoiceBridge.createFakeMic();
		if (mic != null)
			cir.setReturnValue(mic);
	}
}
