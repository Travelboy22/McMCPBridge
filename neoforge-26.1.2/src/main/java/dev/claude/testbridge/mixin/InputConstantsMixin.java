package dev.claude.testbridge.mixin;

import com.mojang.blaze3d.platform.InputConstants;

import dev.claude.testbridge.BridgeHooks;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Keys the bridge holds (mc_key raw mode) read as pressed, so F3 combos and mods that poll GLFW see them. */
@Mixin(InputConstants.class)
public abstract class InputConstantsMixin {
	@Inject(method = "isKeyDown", at = @At("HEAD"), cancellable = true)
	private static void testbridge$virtualKeys(com.mojang.blaze3d.platform.Window window, int key, CallbackInfoReturnable<Boolean> cir) {
		if (BridgeHooks.isVirtualKeyDown(key))
			cir.setReturnValue(true);
	}
}
