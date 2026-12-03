package dev.claude.testbridge.mixin;

import net.minecraft.client.MouseHandler;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A bridge-driven test client must never capture the user's mouse cursor. */
@Mixin(MouseHandler.class)
public abstract class MouseHandlerMixin {
	@Inject(method = "grabMouse", at = @At("HEAD"), cancellable = true)
	private void testbridge$neverGrab(CallbackInfo ci) {
		if (!Boolean.getBoolean("testbridge.allowMouseGrab"))
			ci.cancel();
	}
}
