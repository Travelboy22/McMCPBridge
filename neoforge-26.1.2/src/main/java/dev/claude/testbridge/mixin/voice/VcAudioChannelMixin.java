package dev.claude.testbridge.mixin.voice;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.claude.testbridge.VoiceBridge;
import net.minecraft.world.phys.Vec3;

/**
 * Counts, per speaker channel, the sound packets that arrive at this client and the ones that really
 * reach the speaker (the voice chat drops some silently: speaker not found in the level, or too far
 * from the main camera).
 */
@Pseudo
@Mixin(targets = "de.maxhenkel.voicechat.voice.client.AudioChannel", remap = false)
public class VcAudioChannelMixin {
	@Inject(method = "addToQueue", at = @At("HEAD"), require = 0, remap = false)
	private void testbridge$arrived(@Coerce Object packet, CallbackInfo ci) {
		VoiceBridge.onArrive(this, packet);
	}

	@ModifyArg(method = "writeToSpeaker", at = @At(value = "INVOKE",
			target = "Lde/maxhenkel/voicechat/voice/client/speaker/Speaker;play([SFLnet/minecraft/world/phys/Vec3;Ljava/lang/String;F)V"),
			index = 2, require = 0, remap = false)
	private Vec3 testbridge$playedAt(Vec3 pos) {
		VoiceBridge.onPlayed(this, pos);
		return pos;
	}

	@ModifyArg(method = "writeToSpeaker", at = @At(value = "INVOKE",
			target = "Lde/maxhenkel/voicechat/voice/client/speaker/Speaker;play([SFLjava/lang/String;)V"),
			index = 1, require = 0, remap = false)
	private float testbridge$played(float volume) {
		VoiceBridge.onPlayed(this, null);
		return volume;
	}
}
