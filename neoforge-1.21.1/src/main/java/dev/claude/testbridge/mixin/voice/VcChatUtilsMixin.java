package dev.claude.testbridge.mixin.voice;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.claude.testbridge.VoiceBridge;

/** Remembers the voice chat's last error message (microphone or speaker trouble). */
@Pseudo
@Mixin(targets = "de.maxhenkel.voicechat.voice.client.ChatUtils", remap = false)
public class VcChatUtilsMixin {
	@Inject(method = "sendModErrorMessage(Ljava/lang/String;Ljava/lang/Exception;)V", at = @At("HEAD"), require = 0, remap = false)
	private static void testbridge$err(String key, Exception e, CallbackInfo ci) {
		VoiceBridge.onModError(key, e == null ? null : e.getMessage());
	}

	@Inject(method = "sendModErrorMessage(Ljava/lang/String;Ljava/lang/String;)V", at = @At("HEAD"), require = 0, remap = false)
	private static void testbridge$errText(String key, String msg, CallbackInfo ci) {
		VoiceBridge.onModError(key, msg);
	}
}
