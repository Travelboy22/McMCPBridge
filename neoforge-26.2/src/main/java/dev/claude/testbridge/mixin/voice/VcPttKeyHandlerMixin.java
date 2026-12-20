package dev.claude.testbridge.mixin.voice;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.claude.testbridge.VoiceBridge;

/** While the test tone plays, the push-to-talk (and, for a whisper, the whisper) key counts as held. */
@Pseudo
@Mixin(targets = "de.maxhenkel.voicechat.voice.client.PTTKeyHandler", remap = false)
public class VcPttKeyHandlerMixin {
	@Inject(method = "isPTTDown", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private void testbridge$ptt(CallbackInfoReturnable<Boolean> cir) {
		if (VoiceBridge.toneFrame)
			cir.setReturnValue(true);
	}

	@Inject(method = "isAnyDown", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private void testbridge$any(CallbackInfoReturnable<Boolean> cir) {
		if (VoiceBridge.toneFrame)
			cir.setReturnValue(true);
	}

	@Inject(method = "isWhisperDown", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private void testbridge$whisper(CallbackInfoReturnable<Boolean> cir) {
		if (VoiceBridge.toneFrame)
			cir.setReturnValue(VoiceBridge.sayWhisper);
	}
}
