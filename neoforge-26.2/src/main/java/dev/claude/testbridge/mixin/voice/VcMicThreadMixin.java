package dev.claude.testbridge.mixin.voice;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.claude.testbridge.VoiceBridge;

/** Counts the sound packets this client sends. */
@Pseudo
@Mixin(targets = "de.maxhenkel.voicechat.voice.client.MicThread", remap = false)
public class VcMicThreadMixin {
	@Inject(method = "sendAudioPacket", at = @At("HEAD"), require = 0, remap = false)
	private void testbridge$count(short[] audio, boolean whispering, CallbackInfo ci) {
		VoiceBridge.onSendAudioPacket();
	}
}
