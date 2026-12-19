package dev.claude.testbridge.mixin.voice;

import java.util.UUID;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.claude.testbridge.VoiceBridge;
import net.minecraft.world.phys.Vec3;

/** Notes all voice chat sound just before it is played (and makes it silent unless asked not to). */
@Pseudo
@Mixin(targets = "de.maxhenkel.voicechat.plugins.ClientPluginManager", remap = false)
public class VcClientPluginManagerMixin {
	@Inject(method = "onReceiveEntityClientSound", at = @At("RETURN"), cancellable = true, require = 0, remap = false)
	private void testbridge$entity(UUID id, UUID entity, short[] raw, boolean whispering, float distance, CallbackInfoReturnable<short[]> cir) {
		cir.setReturnValue(VoiceBridge.onReceive("entity", id, entity, cir.getReturnValue(), whispering, distance));
	}

	@Inject(method = "onReceiveLocationalClientSound", at = @At("RETURN"), cancellable = true, require = 0, remap = false)
	private void testbridge$location(UUID id, short[] raw, Vec3 pos, float distance, CallbackInfoReturnable<short[]> cir) {
		cir.setReturnValue(VoiceBridge.onReceive("location", id, null, cir.getReturnValue(), false, distance));
	}

	@Inject(method = "onReceiveStaticClientSound", at = @At("RETURN"), cancellable = true, require = 0, remap = false)
	private void testbridge$static(UUID id, short[] raw, CallbackInfoReturnable<short[]> cir) {
		cir.setReturnValue(VoiceBridge.onReceive("static", id, null, cir.getReturnValue(), false, -1));
	}
}
