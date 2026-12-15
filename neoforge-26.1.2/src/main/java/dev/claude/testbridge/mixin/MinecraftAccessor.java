package dev.claude.testbridge.mixin;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Minecraft.class)
public interface MinecraftAccessor {
	@Accessor("rightClickDelay")
	void testbridge$setRightClickDelay(int ticks);

	@Accessor("missTime")
	void testbridge$setMissTime(int ticks);

	@Invoker("pick")
	void testbridge$pick(float partialTicks);
}
