package dev.claude.testbridge.mixin.voice;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.claude.testbridge.VoiceBridge;

/**
 * Test mode: the voice chat acts as enabled (its own "disabled" switch and the unfinished setup are
 * ignored), without changing its saved settings. The tone also gets past "muted" in voice activation.
 */
@Pseudo
@Mixin(targets = "de.maxhenkel.voicechat.voice.client.ClientPlayerStateManager", remap = false)
public class VcStateMixin {
	@Inject(method = "isDisabled", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private void testbridge$disabled(CallbackInfoReturnable<Boolean> cir) {
		if (VoiceBridge.testMode)
			cir.setReturnValue(false);
	}

	@Inject(method = "isMuted", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private void testbridge$muted(CallbackInfoReturnable<Boolean> cir) {
		if (VoiceBridge.toneFrame)
			cir.setReturnValue(false);
	}
}
