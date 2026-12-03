package dev.claude.testbridge;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;

/** Client-only tool. On a dedicated server it loads and does nothing. */
@Mod("testbridge")
public class TestBridgeMod {
	public TestBridgeMod() {
		if (FMLEnvironment.dist != Dist.CLIENT || Boolean.parseBoolean(System.getProperty("testbridge.disabled", "false")))
			return;
		new ClientBridge();
	}
}
