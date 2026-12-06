package dev.claude.testbridge.mixin;

import net.minecraft.client.MouseHandler;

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
	int testbridge$getActiveButton();

	@Invoker("onPress")
	void testbridge$onPress(long window, int button, int action, int mods);

	@Invoker("onScroll")
	void testbridge$onScroll(long window, double xOffset, double yOffset);
}
