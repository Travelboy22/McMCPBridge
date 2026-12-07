package dev.claude.testbridge.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;

import dev.claude.testbridge.BridgeHooks;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A bridge-driven test client must not capture the user's mouse cursor, unless the user clicks into the focused
 * window to play it themselves (or mc_grab asks for it). Alt-tabbing away hands the cursor back.
 */
@Mixin(MouseHandler.class)
public abstract class MouseHandlerMixin {
	@Inject(method = "grabMouse", at = @At("HEAD"), cancellable = true)
	private void testbridge$neverGrab(CallbackInfo ci) {
		if (!BridgeHooks.mayGrabMouse())
			ci.cancel();
	}

	@Inject(method = "onPress", at = @At("HEAD"))
	private void testbridge$userClick(long window, int button, int action, int mods, CallbackInfo ci) {
		Minecraft mc = Minecraft.getInstance();
		if (!BridgeHooks.synthetic && action == 1 && window == mc.getWindow().getWindow() && mc.screen == null && mc.getOverlay() == null && mc.level != null
				&& mc.isWindowActive())
			BridgeHooks.userPlaying = true; // a real click into the game: let it grab the mouse like normal
	}
}
