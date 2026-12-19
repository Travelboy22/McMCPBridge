package dev.claude.testbridge;

import net.minecraft.client.multiplayer.chat.GuiMessageTag;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTextTooltip;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;

import dev.claude.testbridge.mixin.ClientTextTooltipAccessor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Static entry points the mixins call into. Mixin classes can't hold this state themselves. */
public final class BridgeHooks {
	/** The running bridge, or null while the bridge is disabled. */
	static volatile BridgeOps ops;
	/** GLFW key codes the bridge is holding down; InputConstants.isKeyDown reports them as pressed. */
	public static final Set<Integer> VIRTUAL_KEYS = ConcurrentHashMap.newKeySet();

	/** While true, the held attack key keeps mining even though the mouse isn't grabbed (see MinecraftMixin). */
	public static volatile boolean forceAttack;
	/** startAttack ran this tick (vanilla then skips continueAttack for that tick). Cleared at each tick start. */
	public static volatile boolean attackStartedThisTick;
	/** The held-attack hook ran at least once (false if another mod's mixin displaced it). */
	public static volatile boolean attackHookActive;
	/** True while the bridge itself feeds mouse buttons into MouseHandler, so they don't count as the user's. */
	public static volatile boolean synthetic;
	/** The user clicked into the focused window to play: the game may grab the mouse until the window loses focus. */
	public static volatile boolean userPlaying;

	private BridgeHooks() {
	}

	/** The last tooltip drawn, as text lines (non-text parts as [ClassName]), and the frame it was drawn in. */
	public static volatile List<String> lastTooltip = List.of();
	public static volatile long lastTooltipFrame = -1;

	public static void onTooltip(List<ClientTooltipComponent> components) {
		BridgeOps o = ops;
		if (o == null || components == null)
			return;
		List<String> lines = new ArrayList<>();
		for (ClientTooltipComponent c : components) {
			if (c instanceof ClientTextTooltip t) {
				StringBuilder sb = new StringBuilder();
				((ClientTextTooltipAccessor) t).testbridge$getText().accept((index, style, codePoint) -> {
					sb.appendCodePoint(codePoint);
					return true;
				});
				lines.add(sb.toString());
			} else {
				lines.add("[" + c.getClass().getSimpleName() + "]");
			}
		}
		lastTooltip = lines;
		lastTooltipFrame = o.frameCount();
	}

	public static boolean mayGrabMouse() {
		return Boolean.getBoolean("testbridge.allowMouseGrab") || (userPlaying && Minecraft.getInstance().isWindowActive());
	}

	public static void onAttackEntity(Entity target) {
		BridgeOps o = ops;
		if (o != null && target != null)
			o.recordAttack(target);
	}

	public static boolean isVirtualKeyDown(int key) {
		return !VIRTUAL_KEYS.isEmpty() && VIRTUAL_KEYS.contains(key);
	}

	public static void onChatLine(Component message, GuiMessageTag tag, boolean systemSource) {
		BridgeOps o = ops;
		if (o != null && message != null)
			o.recordChat(message, systemSource || (tag != null && (tag.equals(GuiMessageTag.system()) || tag.equals(GuiMessageTag.systemSinglePlayer()))), false);
	}

	public static void onOverlay(Component message) {
		BridgeOps o = ops;
		if (o != null && message != null)
			o.recordChat(message, true, true);
	}

	/** Times an offline account's failed Mojang session check was ignored on joining (see ClientHandshakeMixin). */
	public static volatile int sessionCheckSkipped;

	/** Offline / dev accounts carry a placeholder token; real Microsoft tokens are long JWTs. */
	public static boolean offlineAccount(String token) {
		return token == null || token.length() < 40 || !token.contains(".");
	}
}
