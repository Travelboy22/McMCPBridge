package dev.claude.testbridge.mixin;

import net.minecraft.client.Minecraft;

import dev.claude.testbridge.BridgeHooks;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Vanilla only keeps mining (continueAttack) while the mouse is grabbed. A bridge-driven window never grabs it,
 * so while the bridge holds the attack key the held-attack logic runs anyway.
 */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
	@ModifyArg(method = "handleKeybinds", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;continueAttack(Z)V"), index = 0, require = 0)
	private boolean testbridge$heldAttack(boolean leftClick) {
		BridgeHooks.attackHookActive = true;
		Minecraft mc = (Minecraft) (Object) this;
		if (!leftClick && BridgeHooks.forceAttack && !BridgeHooks.attackStartedThisTick && mc.gui.screen() == null && mc.options.keyAttack.isDown())
			return true;
		return leftClick;
	}

	@Inject(method = "startAttack", at = @At("HEAD"), require = 0)
	private void testbridge$startAttack(CallbackInfoReturnable<Boolean> cir) {
		BridgeHooks.attackStartedThisTick = true;
	}
}
