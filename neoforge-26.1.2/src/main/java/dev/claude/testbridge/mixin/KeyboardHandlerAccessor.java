package dev.claude.testbridge.mixin;

import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.KeyEvent;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** 26.1 made KeyboardHandler.keyPress private: the bridge still drives the real key path through it. */
@Mixin(KeyboardHandler.class)
public interface KeyboardHandlerAccessor {
	@Invoker("keyPress")
	void testbridge$keyPress(long window, int action, KeyEvent event);
}
