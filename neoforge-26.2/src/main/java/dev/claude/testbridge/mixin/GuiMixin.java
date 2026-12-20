package dev.claude.testbridge.mixin;

import net.minecraft.client.gui.Hud;
import net.minecraft.network.chat.Component;

import dev.claude.testbridge.BridgeHooks;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Records action-bar text, whether it came from the server or from client-side code. */
@Mixin(Hud.class) // 26.2 moved setOverlayMessage from Gui to Hud
public abstract class GuiMixin {
	@Inject(method = "setOverlayMessage", at = @At("HEAD"))
	private void testbridge$record(Component message, boolean animate, CallbackInfo ci) {
		BridgeHooks.onOverlay(message);
	}
}
