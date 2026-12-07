package dev.claude.testbridge;

import net.minecraft.client.Minecraft;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;

@Mod(value = "testbridge", dist = Dist.CLIENT)
public class TestBridgeMod {
	private final BridgeOps ops = new BridgeOps();

	public TestBridgeMod(IEventBus modBus) {
		if (Boolean.parseBoolean(System.getProperty("testbridge.disabled", "false")))
			return;
		modBus.addListener(FMLClientSetupEvent.class, e -> e.enqueueWork(this::start));
		BridgeHooks.ops = ops; // chat lines and action-bar text are recorded by ChatComponentMixin and GuiMixin
		NeoForge.EVENT_BUS.addListener(ClientTickEvent.Pre.class, e -> ops.onClientTickStart());
		NeoForge.EVENT_BUS.addListener(RenderFrameEvent.Post.class, e -> ops.onRenderFrame());
		// Never hold the user's mouse cursor (the tool turns the player with mc_look), unless the user is playing in it.
		NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, e -> releaseMouse());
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
