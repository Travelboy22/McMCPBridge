package dev.claude.testbridge.mixin;

import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Lets the bridge drive the real mouse code paths (cursor position, button and wheel callbacks). */
@Mixin(MouseHandler.class)
public interface MouseHandlerAccessor {
	@Accessor("xpos")
	void testbridge$setXpos(double x);

	@Accessor("ypos")
	void testbridge$setYpos(double y);

	@Accessor("activeButton")
	MouseButtonInfo testbridge$getActiveButton();

	@Invoker("onButton")
	void testbridge$onButton(long window, MouseButtonInfo button, int action);

	@Invoker("onScroll")
	void testbridge$onScroll(long window, double xOffset, double yOffset);
}
