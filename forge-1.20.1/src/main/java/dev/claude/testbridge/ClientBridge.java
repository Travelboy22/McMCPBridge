package dev.claude.testbridge;

import net.minecraft.client.Minecraft;
import net.minecraftforge.client.event.ClientChatReceivedEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

/** Everything client-side. Only loaded on a physical client, so a server can have the jar in its mods folder. */
final class ClientBridge {
	private final BridgeOps ops = new BridgeOps();

	ClientBridge() {
		FMLJavaModLoadingContext.get().getModEventBus().addListener((FMLClientSetupEvent e) -> e.enqueueWork(this::start));
		MinecraftForge.EVENT_BUS.addListener((ClientChatReceivedEvent e) -> ops.recordChat(e.getMessage(), e.isSystem()));
		// Never hold the user's mouse cursor: the tool turns the player with mc_look instead.
		MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent e) -> {
			if (e.phase == TickEvent.Phase.END)
				releaseMouse();
		});
	}

	private static void releaseMouse() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.mouseHandler.isMouseGrabbed())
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
