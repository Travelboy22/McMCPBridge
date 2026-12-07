package dev.claude.testbridge;

import net.minecraft.client.Minecraft;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

/** Everything client-side. Only loaded on a physical client, so a server can have the jar in its mods folder. */
final class ClientBridge {
	private final BridgeOps ops = new BridgeOps();

	ClientBridge() {
		FMLJavaModLoadingContext.get().getModEventBus().addListener((FMLClientSetupEvent e) -> e.enqueueWork(this::start));
		BridgeHooks.ops = ops; // chat lines and action-bar text are recorded by ChatComponentMixin and GuiMixin
		// Never hold the user's mouse cursor (the tool turns the player with mc_look), unless the user is playing in it.
		MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent e) -> {
			if (e.phase == TickEvent.Phase.START)
				ops.onClientTickStart();
			else
				releaseMouse();
		});
		MinecraftForge.EVENT_BUS.addListener((TickEvent.RenderTickEvent e) -> {
			if (e.phase == TickEvent.Phase.END)
				ops.onRenderFrame();
		});
	}

	private static void releaseMouse() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.mouseHandler.isMouseGrabbed() && !BridgeHooks.mayGrabMouse())
			mc.mouseHandler.releaseMouse();
	}

	private void start() {
		// The window is usually unfocused while a tool drives it; don't pause the game for that.
		Minecraft.getInstance().options.pauseOnLostFocus = false;
		try {
			new BridgeServer(ops).start();
		} catch (Exception e) {
			TestBridgeLog.error("Could not start test bridge", e);
		}
	}
}
