package dev.claude.testbridge.mixin;

import net.minecraft.client.multiplayer.MultiPlayerGameMode;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(MultiPlayerGameMode.class)
public interface MultiPlayerGameModeAccessor {
	@Accessor("destroyProgress")
	float testbridge$getDestroyProgress();

	@Accessor("isDestroying")
	boolean testbridge$isDestroying();
}
