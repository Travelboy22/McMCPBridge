package dev.claude.testbridge.mixin.voice;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.claude.testbridge.VoiceBridge;

/** Test mode: the voice chat's setup screens count as done (nothing is saved). */
@Pseudo
@Mixin(targets = "de.maxhenkel.voicechat.gui.onboarding.OnboardingManager", remap = false)
public class VcOnboardingMixin {
	@Inject(method = "isOnboarding", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private static void testbridge$onboarding(CallbackInfoReturnable<Boolean> cir) {
		if (VoiceBridge.testMode)
			cir.setReturnValue(false);
	}
}
