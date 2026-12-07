package dev.claude.testbridge.mixin;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Minecraft.class)
public interface MinecraftAccessor {
	@Accessor("rightClickDelay")
	void testbridge$setRightClickDelay(int ticks);

	@Accessor("missTime")
	void testbridge$setMissTime(int ticks);
}
