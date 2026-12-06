package dev.claude.testbridge;

import net.minecraft.client.GuiMessageTag;
import net.minecraft.network.chat.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Static entry points the mixins call into. Mixin classes can't hold this state themselves. */
public final class BridgeHooks {
	/** The running bridge, or null while the bridge is disabled. */
	static volatile BridgeOps ops;
	/** GLFW key codes the bridge is holding down; InputConstants.isKeyDown reports them as pressed. */
	public static final Set<Integer> VIRTUAL_KEYS = ConcurrentHashMap.newKeySet();

	private BridgeHooks() {
	}

	public static boolean isVirtualKeyDown(int key) {
		return !VIRTUAL_KEYS.isEmpty() && VIRTUAL_KEYS.contains(key);
	}

	public static void onChatLine(Component message, GuiMessageTag tag) {
		BridgeOps o = ops;
		if (o != null && message != null)
			o.recordChat(message, tag != null && (tag.equals(GuiMessageTag.system()) || tag.equals(GuiMessageTag.systemSinglePlayer())), false);
	}

	public static void onOverlay(Component message) {
		BridgeOps o = ops;
		if (o != null && message != null)
			o.recordChat(message, true, true);
	}
}
