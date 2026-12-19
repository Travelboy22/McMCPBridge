package dev.claude.testbridge.mixin.voice;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.claude.testbridge.VoiceBridge;

/**
 * Voice chat 2.6+: the test tone always counts as speech (also with voice activation or when muted) and
 * skips noise suppression and gain control, so the listener gets the tone as it was made.
 */
@Pseudo
@Mixin(targets = "de.maxhenkel.voicechat.voice.client.MicrophoneProcessor", remap = false)
public class VcMicrophoneProcessorMixin {
	@Inject(method = "shouldTransmitAudio", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private void testbridge$transmit(CallbackInfoReturnable<Boolean> cir) {
		if (VoiceBridge.toneFrame)
			cir.setReturnValue(true);
	}

	@Inject(method = "isWhispering", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private void testbridge$whisper(CallbackInfoReturnable<Boolean> cir) {
		if (VoiceBridge.toneFrame)
			cir.setReturnValue(VoiceBridge.sayWhisper);
	}

	@Inject(method = "preprocess", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private void testbridge$raw(short[] audio, CallbackInfo ci) {
		if (VoiceBridge.toneFrame)
			ci.cancel();
	}
}
