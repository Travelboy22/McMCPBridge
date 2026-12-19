package dev.claude.testbridge.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.claude.testbridge.BridgeHooks;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.network.chat.Component;

/**
 * Offline test accounts fail the client's own Mojang session call ("Invalid session") before the key
 * exchange, so they could not join a world opened to LAN. For offline accounts only, the failure is
 * ignored; the server still decides (an integrated server lets unverified players in, an online-mode
 * server refuses them).
 */
@Mixin(ClientHandshakePacketListenerImpl.class)
public class ClientHandshakeMixin {
	@Inject(method = "authenticateServer", at = @At("RETURN"), cancellable = true, require = 0)
	private void testbridge$offline(String serverHash, CallbackInfoReturnable<Component> cir) {
		if (cir.getReturnValue() != null && BridgeHooks.offlineAccount(Minecraft.getInstance().getUser().getAccessToken())) {
			BridgeHooks.sessionCheckSkipped++;
			cir.setReturnValue(null);
		}
	}
}
