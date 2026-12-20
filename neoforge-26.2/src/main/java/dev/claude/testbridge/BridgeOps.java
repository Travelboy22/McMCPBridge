package dev.claude.testbridge;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;

import net.minecraft.SharedConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import com.mojang.blaze3d.platform.Window;
import dev.claude.testbridge.mixin.MinecraftAccessor;
import dev.claude.testbridge.mixin.MultiPlayerGameModeAccessor;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import dev.claude.testbridge.mixin.MouseHandlerAccessor;
import org.lwjgl.glfw.GLFW;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import dev.claude.testbridge.mixin.KeyboardHandlerAccessor;
import net.minecraft.world.level.storage.LevelSummary;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.util.FileUtil;

import net.neoforged.fml.loading.FMLPaths;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** NeoForge 1.21.1 implementation of every bridge action. Everything touching the game runs on the render thread. */
public final class BridgeOps {
	private final Deque<Map<String, Object>> chat = new ArrayDeque<>();
	private long chatSeq = 0;

	private static Minecraft mc() {
		return Minecraft.getInstance();
	}

	private static <T> T onRender(Supplier<T> s) throws Exception {
		return mc().submit(s).get(30, TimeUnit.SECONDS);
	}

	private static Map<String, Object> ok(Object... kv) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("ok", true);
		for (int i = 0; i + 1 < kv.length; i += 2)
			m.put(String.valueOf(kv[i]), kv[i + 1]);
		return m;
	}

	String minecraftVersion() {
		return SharedConstants.getCurrentVersion().name();
	}

	String loaderName() {
		return "neoforge";
	}

	String gameDir() {
		return FMLPaths.GAMEDIR.get().toAbsolutePath().toString();
	}

	// ---------------------------------------------------------------- chat log

	private String lastOverlay;
	private long lastOverlayAt;

	/** Records a chat line, or (overlay=true) action-bar text. Repeats of the same action-bar text within 1 s are merged. */
	public synchronized void recordChat(Component message, boolean system, boolean overlay) {
		String text = message.getString();
		if (overlay) {
			long now = System.currentTimeMillis();
			if (text.equals(lastOverlay) && now - lastOverlayAt < 1000) {
				lastOverlayAt = now;
				return;
			}
			lastOverlay = text;
			lastOverlayAt = now;
			if (text.isEmpty())
				return;
		}
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("seq", ++chatSeq);
		m.put("system", system);
		m.put("text", text);
		if (overlay)
			m.put("overlay", true);
		chat.addLast(m);
		while (chat.size() > 200)
			chat.removeFirst();
	}

	public synchronized Object chat(Map<String, String> q) {
		long since = Long.parseLong(q.getOrDefault("since", "0"));
		List<Map<String, Object>> out = new ArrayList<>();
		for (Map<String, Object> m : chat)
			if ((long) m.get("seq") > since)
				out.add(m);
		return ok("lastSeq", chatSeq, "messages", out);
	}

	// ---------------------------------------------------------------- tick and frame clock

	private volatile long clientTicks;
	private volatile long frames;
	private long lastFrameNanos;
	private final long[] frameTimes = new long[60];
	private int frameTimeCount, frameTimePos;
	/** While > 0: keep the use key down until this client tick, then release it. */
	private volatile long useHoldUntil;
	private volatile boolean useHoldDone = true;
	private volatile boolean useHoldWasUsing;
	private volatile int useHoldTicksUsing;

	/** Called at the start of every client tick (before key bindings are handled). */
	public void onClientTickStart() {
		clientTicks++;
		BridgeHooks.attackStartedThisTick = false;
		Minecraft tmc = mc();
		if (!tmc.isWindowActive())
			BridgeHooks.userPlaying = false; // alt-tabbed away: the cursor goes back to the user
		if (tmc.mouseHandler.isMouseGrabbed() && !BridgeHooks.mayGrabMouse())
			tmc.mouseHandler.releaseMouse();
		if (attackActive)
			attackTick(tmc);
		boolean hasLevel = tmc.level != null;
		if (hadLevel && !hasLevel) {
			releaseAllRaw("left the world"); // never leave a key stuck down across a disconnect
			for (int code : holdVirtual)
				if (!rawHeld.contains(code))
					BridgeHooks.VIRTUAL_KEYS.remove(code);
			holdVirtual.clear();
			VoiceBridge.reset();
		}
		hadLevel = hasLevel;
		if (!useHoldDone) {
			Minecraft mc = mc();
			if (clientTicks < useHoldUntil && mc.player != null) {
				mc.options.keyUse.setDown(true);
			} else {
				if (mc.player != null) {
					useHoldWasUsing = mc.player.isUsingItem();
					useHoldTicksUsing = mc.player.getTicksUsingItem();
				}
				mc.options.keyUse.setDown(false); // the vanilla key handler releases the item this same tick
				useHoldDone = true;
			}
		}
	}

	// ---------------------------------------------------------------- attack / mine hold

	private volatile boolean attackActive;
	private volatile boolean attackDone = true;
	private int attackTicks, attackMaxTicks;
	private boolean attackUntilBroken, attackBroken;
	private Vec3 attackLook;
	private Entity attackEntity;
	private BlockPos attackPos;
	private BlockState attackBefore;
	private float attackMaxProgress;
	private int attackSwings;
	private final List<Map<String, Object>> attackHits = new ArrayList<>();

	/** Records an attacked entity (MultiPlayerGameModeMixin). */
	public void recordAttack(Entity e) {
		synchronized (attackHits) {
			if (attackHits.size() >= 50)
				return;
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("id", e.getId());
			m.put("type", String.valueOf(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType())));
			m.put("name", e.getName().getString());
			if (e instanceof LivingEntity le)
				m.put("healthBefore", le.getHealth());
			m.put("tick", attackTicks);
			attackHits.add(m);
		}
	}

	private void attackTick(Minecraft mc) {
		if (mc.player == null || mc.level == null || mc.gui.screen() != null) {
			stopAttack(mc);
			return;
		}
		if (attackEntity != null && attackEntity.isAlive())
			attackLook = attackEntity.getBoundingBox().getCenter();
		if (attackLook != null)
			lookAt(attackLook);
		if (mc.gameMode != null)
			attackMaxProgress = Math.max(attackMaxProgress, ((MultiPlayerGameModeAccessor) mc.gameMode).testbridge$getDestroyProgress());
		if (mc.player.swinging && mc.player.swingTime == 0)
			attackSwings++;
		if (attackPos != null && !mc.level.getBlockState(attackPos).equals(attackBefore)) {
			attackBroken = true;
			if (attackUntilBroken) {
				stopAttack(mc);
				return;
			}
		}
		if (attackTicks >= attackMaxTicks) {
			stopAttack(mc);
			return;
		}
		attackTicks++;
		mc.options.keyAttack.setDown(true);
		BridgeHooks.forceAttack = true;
	}

	private void stopAttack(Minecraft mc) {
		mc.options.keyAttack.setDown(false);
		BridgeHooks.forceAttack = false;
		attackActive = false;
		attackDone = true;
	}

	/**
	 * mc_mine / mc_attack: presses and holds the attack key with the vanilla attack and mining logic running, looking
	 * at a block (x,y,z), an entity (entity type id, nearest within 6 blocks) or whatever is under the crosshair.
	 */
	public Object attack(JsonObject b) throws Exception {
		int holdTicks = Math.max(1, b.has("holdTicks") ? b.get("holdTicks").getAsInt() : 1);
		boolean untilBroken = b.has("untilBroken") && b.get("untilBroken").getAsBoolean();
		if (!attackDone)
			throw new IllegalStateException("an attack is already running");
		Map<String, Object> start = onRender(() -> {
			Minecraft mc = mc();
			if (mc.player == null || mc.gameMode == null || mc.level == null)
				throw new IllegalStateException("not in a world");
			if (mc.gui.screen() != null)
				throw new IllegalStateException("a screen is open (" + mc.gui.screen().getClass().getSimpleName() + "); close it first");
			attackLook = null;
			attackEntity = null;
			attackPos = null;
			if (b.has("entity")) {
				String want = b.get("entity").getAsString();
				Entity best = null;
				double bestD = 36;
				for (Entity e : mc.level.getEntities(mc.player, new AABB(mc.player.blockPosition()).inflate(6))) {
					String id = String.valueOf(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()));
					if ((want.isEmpty() || id.equals(want) || id.endsWith(":" + want)) && e.isAlive()) {
						double d = e.distanceToSqr(mc.player);
						if (d < bestD) {
							bestD = d;
							best = e;
						}
					}
				}
				if (best == null)
					throw new IllegalArgumentException("no living '" + want + "' within 6 blocks");
				attackEntity = best;
				attackLook = best.getBoundingBox().getCenter();
			} else if (b.has("x") && b.has("y") && b.has("z")) {
				attackPos = new BlockPos(b.get("x").getAsInt(), b.get("y").getAsInt(), b.get("z").getAsInt());
				Direction face = Direction.byName(b.has("face") ? b.get("face").getAsString() : "");
				attackLook = face == null ? Vec3.atCenterOf(attackPos)
						: Vec3.atCenterOf(attackPos).add(face.getStepX() * 0.49, face.getStepY() * 0.49, face.getStepZ() * 0.49);
			}
			if (attackLook != null)
				lookAt(attackLook);
			((MinecraftAccessor) mc).testbridge$pick(1.0F); // refresh the crosshair target now rather than next frame
			if (attackPos == null && mc.hitResult instanceof BlockHitResult bhr && mc.hitResult.getType() == HitResult.Type.BLOCK)
				attackPos = bhr.getBlockPos();
			attackBefore = attackPos == null ? null : mc.level.getBlockState(attackPos);
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("crosshair", describeHit(mc));
			if (attackPos != null) {
				m.put("pos", posList(attackPos));
				m.put("blockBefore", attackBefore.toString());
				m.put("distance", round(mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(attackPos))));
			}
			if (attackEntity != null)
				m.put("target", attackEntity.getName().getString() + " #" + attackEntity.getId());
			m.put("mainHand", describe(mc.player.getMainHandItem()));
			synchronized (attackHits) {
				attackHits.clear();
			}
			attackTicks = 0;
			attackMaxTicks = holdTicks;
			attackUntilBroken = untilBroken;
			attackBroken = false;
			attackMaxProgress = 0;
			attackSwings = 0;
			((MinecraftAccessor) mc).testbridge$setMissTime(0);
			mc.options.keyAttack.setDown(true);
			KeyMapping.click(mc.options.keyAttack.getKey()); // the press: vanilla's startAttack (hit, or start mining)
			BridgeHooks.forceAttack = true;
			attackDone = false;
			attackActive = true;
			return m;
		});
		long deadline = System.currentTimeMillis() + holdTicks * 200L + 15_000;
		while (!attackDone && System.currentTimeMillis() < deadline)
			Thread.sleep(5);
		if (!attackDone)
			onRender(() -> {
				stopAttack(mc());
				return null;
			});
		awaitTicks(3); // let the server confirm or undo the break
		return onRender(() -> {
			Minecraft mc = mc();
			Map<String, Object> out = ok();
			out.putAll(start);
			out.put("ticksHeld", attackTicks);
			if (attackPos != null && mc.level != null) {
				BlockState after = mc.level.getBlockState(attackPos);
				out.put("blockAfter", after.toString());
				out.put("broken", !after.equals(attackBefore));
				out.put("maxDestroyProgress", round(attackMaxProgress));
			}
			out.put("swings", attackSwings);
			List<Map<String, Object>> hits;
			synchronized (attackHits) {
				hits = new ArrayList<>(attackHits);
			}
			for (Map<String, Object> h : hits) {
				Entity e = mc.level == null ? null : mc.level.getEntity((Integer) h.get("id"));
				h.put("alive", e != null && e.isAlive());
				if (e instanceof LivingEntity le)
					h.put("healthAfter", le.getHealth());
			}
			out.put("entitiesHit", hits);
			if (mc.player != null)
				out.put("mainHandAfter", describe(mc.player.getMainHandItem()));
			if (!BridgeHooks.attackHookActive)
				out.put("warning", "The held-attack hook never ran (another mod may have replaced it); only the first press was sent.");
			return out;
		});
	}

	private static Object describeHit(Minecraft mc) {
		HitResult hit = mc.hitResult;
		if (hit == null)
			return null;
		if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK)
			return "block " + posList(bhr.getBlockPos()) + " " + mc.level.getBlockState(bhr.getBlockPos());
		if (hit instanceof net.minecraft.world.phys.EntityHitResult ehr)
			return "entity " + ehr.getEntity().getName().getString() + " #" + ehr.getEntity().getId();
		return "miss";
	}

	/** mc_grab: let the game grab the mouse for a human player (grab=true), or hand it back (grab=false). */
	public Object grab(JsonObject b) throws Exception {
		boolean want = !b.has("grab") || b.get("grab").getAsBoolean();
		return onRender(() -> {
			Minecraft mc = mc();
			BridgeHooks.userPlaying = want;
			if (want && mc.gui.screen() == null && mc.level != null)
				mc.mouseHandler.grabMouse();
			if (!want && mc.mouseHandler.isMouseGrabbed())
				mc.mouseHandler.releaseMouse();
			return ok("userPlaying", BridgeHooks.userPlaying, "mouseGrabbed", mc.mouseHandler.isMouseGrabbed(), "windowFocused", mc.isWindowActive(),
					"note", want && !mc.mouseHandler.isMouseGrabbed()
							? "The game only grabs the mouse while its window has focus and no screen is open; it will grab when you click into it."
							: "");
		});
	}

	public long frameCount() {
		return frames;
	}

	/** /waitticks: returns after n client ticks (used between a raw key press and a screenshot). */
	public Object waitTicks(JsonObject b) throws Exception {
		int n = Math.max(0, b.has("ticks") ? b.get("ticks").getAsInt() : 1);
		awaitTicks(n);
		return ok("ticks", n);
	}

	// ---------------------------------------------------------------- raw keys held across calls

	/** Raw keys pressed with mc_key down=true and not released yet, in press order. */
	private final List<Integer> rawHeld = new java.util.concurrent.CopyOnWriteArrayList<>();
	private boolean hadLevel;
	/** Raw key codes of key bindings held with mc_hold, so they read as held for raw key polling too. */
	private final List<Integer> holdVirtual = new java.util.concurrent.CopyOnWriteArrayList<>();

	private void releaseAllRaw(String why) {
		if (rawHeld.isEmpty())
			return;
		List<Integer> keys = new ArrayList<>(rawHeld);
		for (int i = keys.size() - 1; i >= 0; i--) {
			int code = keys.get(i);
			sendKey(code, GLFW.GLFW_RELEASE, 0);
			BridgeHooks.VIRTUAL_KEYS.remove(code);
		}
		rawHeld.clear();
		TestBridgeLog.info("Released held keys " + keys + " (" + why + ")");
	}

	/** Called after every rendered frame. */
	public void onRenderFrame() {
		long now = System.nanoTime();
		if (lastFrameNanos != 0) {
			synchronized (frameTimes) {
				frameTimes[frameTimePos] = now - lastFrameNanos;
				frameTimePos = (frameTimePos + 1) % frameTimes.length;
				frameTimeCount = Math.min(frameTimeCount + 1, frameTimes.length);
			}
		}
		lastFrameNanos = now;
		frames++;
	}

	private double averageFrameMs() {
		synchronized (frameTimes) {
			if (frameTimeCount == 0)
				return 0;
			long sum = 0;
			for (int i = 0; i < frameTimeCount; i++)
				sum += frameTimes[i];
			return round(sum / (double) frameTimeCount / 1_000_000.0);
		}
	}

	/** Waits for n more client ticks (gives up after a generous timeout). */
	private void awaitTicks(long n) throws InterruptedException {
		long target = clientTicks + n;
		long deadline = System.currentTimeMillis() + n * 200 + 10_000;
		while (clientTicks < target && System.currentTimeMillis() < deadline)
			Thread.sleep(5);
	}

	/** Waits for n more rendered frames; carries on after 1.5 s if the window isn't rendering (minimized). */
	private void awaitFrames(long n) throws InterruptedException {
		long target = frames + n;
		long deadline = System.currentTimeMillis() + 1500;
		while (frames < target && System.currentTimeMillis() < deadline)
			Thread.sleep(2);
	}

	/** Holds the use key for holdTicks client ticks, with the vanilla use-item logic running, then releases it. */
	private Map<String, Object> holdUse(int holdTicks) throws Exception {
		if (holdTicks <= 0)
			return null;
		onRender(() -> {
			Minecraft mc = mc();
			((MinecraftAccessor) mc).testbridge$setRightClickDelay(4); // as after a real right-click
			mc.options.keyUse.setDown(true);
			useHoldWasUsing = false;
			useHoldTicksUsing = 0;
			useHoldUntil = clientTicks + holdTicks;
			useHoldDone = false;
			return null;
		});
		long deadline = System.currentTimeMillis() + holdTicks * 200L + 15_000;
		while (!useHoldDone && System.currentTimeMillis() < deadline)
			Thread.sleep(5);
		if (!useHoldDone) {
			onRender(() -> {
				mc().options.keyUse.setDown(false);
				useHoldDone = true;
				return null;
			});
		}
		awaitTicks(2); // let the release reach the server
		return onRender(() -> {
			Minecraft mc = mc();
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("heldTicks", holdTicks);
			m.put("wasUsingItemAtRelease", useHoldWasUsing);
			m.put("ticksUsingItemAtRelease", useHoldTicksUsing);
			if (mc.player != null) {
				m.put("mainHandAfter", describe(mc.player.getMainHandItem()));
				m.put("offHandAfter", describe(mc.player.getOffhandItem()));
			}
			return m;
		});
	}

	// ---------------------------------------------------------------- state / screen

	public Object state() throws Exception {
		return onRender(() -> {
			Minecraft mc = mc();
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("minecraft", minecraftVersion());
			m.put("loader", loaderName());
			m.put("playerName", mc.getUser().getName());
			if (mc.getCurrentServer() != null && !mc.isLocalServer())
				m.put("server", mc.getCurrentServer().ip);
			Screen s = mc.gui.screen();
			m.put("screen", s == null ? null : s.getClass().getName());
			m.put("screenTitle", s == null ? null : s.getTitle().getString());
			m.put("loading", mc.gui.overlay() != null);
			m.put("inWorld", mc.level != null);
			m.put("paused", mc.isPaused());
			m.put("mouseGrabbed", mc.mouseHandler.isMouseGrabbed());
			m.put("userPlaying", BridgeHooks.userPlaying);
			m.put("rawKeysHeld", new ArrayList<>(rawHeld));
			m.put("windowFocused", mc.isWindowActive());
			m.put("fps", mc.getFps());
			m.put("frameTimeMs", averageFrameMs());
			m.put("lastFrameTimeMs", round(mc.getFrameTimeNs() / 1_000_000.0));
			m.put("window", windowInfo());
			if (mc.getSingleplayerServer() != null)
				m.put("world", mc.getSingleplayerServer().getWorldData().getLevelName());
			if (mc.player != null && mc.level != null) {
				Map<String, Object> p = new LinkedHashMap<>();
				p.put("x", round(mc.player.getX()));
				p.put("y", round(mc.player.getY()));
				p.put("z", round(mc.player.getZ()));
				p.put("yaw", round(mc.player.getYRot()));
				p.put("pitch", round(mc.player.getXRot()));
				p.put("dimension", mc.level.dimension().identifier().toString());
				p.put("gameMode", mc.gameMode != null ? mc.gameMode.getPlayerMode().getName() : null);
				p.put("health", mc.player.getHealth());
				p.put("mainHand", describe(mc.player.getMainHandItem()));
				m.put("player", p);
				HitResult hit = mc.hitResult;
				if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
					Map<String, Object> t = new LinkedHashMap<>();
					t.put("pos", posList(bhr.getBlockPos()));
					t.put("face", bhr.getDirection().getName());
					t.put("block", mc.level.getBlockState(bhr.getBlockPos()).toString());
					m.put("lookingAt", t);
				}
			}
			return m;
		});
	}

	public Object screen() throws Exception {
		return onRender(() -> {
			Minecraft mc = mc();
			Screen s = mc.gui.screen();
			Map<String, Object> m = new LinkedHashMap<>();
			if (s == null) {
				m.put("screen", null);
				m.put("note", "No screen open (in-game view or loading).");
				return m;
			}
			m.put("screen", s.getClass().getName());
			m.put("title", s.getTitle().getString());
			m.put("guiWidth", s.width);
			m.put("guiHeight", s.height);
			m.put("guiScale", mc.getWindow().getGuiScale());
			List<Map<String, Object>> widgets = new ArrayList<>();
			collectWidgets(s.children(), widgets, 0);
			m.put("widgets", widgets);
			if (s instanceof AbstractContainerScreen<?> acs) {
				m.put("containerId", acs.getMenu().containerId);
				m.put("guiLeft", acs.getGuiLeft());
				m.put("guiTop", acs.getGuiTop());
				List<Map<String, Object>> slots = new ArrayList<>();
				int emptyPlayerSlots = 0;
				for (Slot slot : acs.getMenu().slots) {
					if (slot.container instanceof Inventory && !slot.hasItem()) {
						emptyPlayerSlots++;
						continue;
					}
					Map<String, Object> sm = new LinkedHashMap<>();
					sm.put("index", slot.index);
					sm.put("x", acs.getGuiLeft() + slot.x);
					sm.put("y", acs.getGuiTop() + slot.y);
					sm.put("playerInventory", slot.container instanceof Inventory);
					ItemStack st = slot.getItem();
					if (!st.isEmpty())
						sm.put("item", describe(st));
					slots.add(sm);
				}
				m.put("slots", slots);
				m.put("emptyPlayerSlotsOmitted", emptyPlayerSlots);
				m.put("carried", describe(acs.getMenu().getCarried()));
			}
			return m;
		});
	}

	private static void collectWidgets(List<? extends GuiEventListener> children, List<Map<String, Object>> out, int depth) {
		if (depth > 6)
			return;
		for (GuiEventListener l : children) {
			if (l instanceof AbstractWidget w) {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("index", out.size());
				m.put("type", w.getClass().getSimpleName().isEmpty() ? w.getClass().getName() : w.getClass().getSimpleName());
				m.put("text", w.getMessage().getString());
				if (w instanceof EditBox eb)
					m.put("value", eb.getValue());
				m.put("x", w.getX());
				m.put("y", w.getY());
				m.put("w", w.getWidth());
				m.put("h", w.getHeight());
				m.put("active", w.active);
				m.put("visible", w.visible);
				out.add(m);
			}
			if (l instanceof ContainerEventHandler c)
				collectWidgets(c.children(), out, depth + 1);
		}
	}

	private static List<AbstractWidget> flatWidgets(Screen s) {
		List<AbstractWidget> out = new ArrayList<>();
		flat(s.children(), out, 0);
		return out;
	}

	private static void flat(List<? extends GuiEventListener> children, List<AbstractWidget> out, int depth) {
		if (depth > 6)
			return;
		for (GuiEventListener l : children) {
			if (l instanceof AbstractWidget w)
				out.add(w);
			if (l instanceof ContainerEventHandler c)
				flat(c.children(), out, depth + 1);
		}
	}

	// ---------------------------------------------------------------- input

	public Object click(JsonObject b) throws Exception {
		return onRender(() -> {
			Screen s = mc().gui.screen();
			if (s == null)
				throw new IllegalStateException("no screen open");
			int button = b.has("button") ? b.get("button").getAsInt() : 0;
			double x, y;
			String target;
			if (b.has("x") && b.has("y")) {
				x = b.get("x").getAsDouble();
				y = b.get("y").getAsDouble();
				target = "point";
			} else {
				List<AbstractWidget> ws = flatWidgets(s);
				AbstractWidget w = null;
				if (b.has("index")) {
					int i = b.get("index").getAsInt();
					if (i < 0 || i >= ws.size())
						throw new IllegalArgumentException("widget index out of range (0.." + (ws.size() - 1) + ")");
					w = ws.get(i);
				} else if (b.has("text")) {
					String want = b.get("text").getAsString().toLowerCase(Locale.ROOT);
					for (AbstractWidget c : ws)
						if (c.visible && c.getMessage().getString().toLowerCase(Locale.ROOT).equals(want)) {
							w = c;
							break;
						}
					if (w == null)
						for (AbstractWidget c : ws)
							if (c.visible && c.getMessage().getString().toLowerCase(Locale.ROOT).contains(want)) {
								w = c;
								break;
							}
					if (w == null)
						throw new IllegalArgumentException("no visible widget with text '" + b.get("text").getAsString() + "'");
				} else {
					throw new IllegalArgumentException("give text, index, or x+y");
				}
				x = w.getX() + w.getWidth() / 2.0;
				y = w.getY() + w.getHeight() / 2.0;
				target = w.getMessage().getString();
			}
			boolean real = b.has("real") ? b.get("real").getAsBoolean() : target.equals("point");
			if (real)
				return new Object[] { target, x, y };
			MouseButtonEvent ev = new MouseButtonEvent(x, y, new MouseButtonInfo(button, 0));
			boolean handled = s.mouseClicked(ev, false);
			s.mouseReleased(ev);
			return ok("clicked", target, "x", x, "y", y, "handled", handled, "mode", "direct");
		});
	}

	/** mc_click entry point: widget/direct clicks as before, real mouse events for points (or real=true). */
	public Object clickAny(JsonObject b) throws Exception {
		Object r = click(b);
		if (!(r instanceof Object[] a))
			return r;
		int button = b.has("button") ? b.get("button").getAsInt() : 0;
		int mods = b.has("modifiers") ? b.get("modifiers").getAsInt() : 0;
		double x = (Double) a[1], y = (Double) a[2];
		Map<String, Object> before = onRender(BridgeOps::mouseSnapshot);
		List<Integer> held = modifierKeys(mods);
		BridgeHooks.VIRTUAL_KEYS.addAll(held);
		try {
			moveMouse(x, y);
			awaitFrames(2);
			press(button, mods, true);
			awaitFrames(1);
			press(button, mods, false);
			awaitFrames(2);
		} finally {
			BridgeHooks.VIRTUAL_KEYS.removeAll(held);
		}
		Map<String, Object> out = ok("clicked", a[0], "x", x, "y", y, "button", button, "mode", "real");
		out.put("before", before);
		out.put("after", onRender(BridgeOps::mouseSnapshot));
		return out;
	}

	/** Screen and carried item, to show what a click changed. */
	private static Map<String, Object> mouseSnapshot() {
		Minecraft mc = mc();
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("screen", mc.gui.screen() == null ? null : mc.gui.screen().getClass().getName());
		m.put("title", mc.gui.screen() == null ? null : mc.gui.screen().getTitle().getString());
		if (mc.gui.screen() instanceof AbstractContainerScreen<?> acs)
			m.put("carried", describe(acs.getMenu().getCarried()));
		return m;
	}

	/** Moves the game's cursor to GUI point x,y and sends the screen mouseMoved (and mouseDragged while a button is down). */
	private void moveMouse(double gx, double gy) throws Exception {
		onRender(() -> {
			Minecraft mc = mc();
			Window w = mc.getWindow();
			double sx = (double) w.getScreenWidth() / w.getGuiScaledWidth();
			double sy = (double) w.getScreenHeight() / w.getGuiScaledHeight();
			double oldGx = mc.mouseHandler.xpos() / sx, oldGy = mc.mouseHandler.ypos() / sy;
			MouseHandlerAccessor acc = (MouseHandlerAccessor) mc.mouseHandler;
			acc.testbridge$setXpos(gx * sx);
			acc.testbridge$setYpos(gy * sy);
			Screen s = mc.gui.screen();
			if (s != null && mc.gui.overlay() == null) {
				// The game only forwards cursor moves while its window is focused; a driven window usually isn't.
				s.mouseMoved(gx, gy);
				MouseButtonInfo active = acc.testbridge$getActiveButton();
				if (active != null)
					s.mouseDragged(new MouseButtonEvent(gx, gy, active), gx - oldGx, gy - oldGy);
			}
			return null;
		});
	}

	/** GLFW modifier bits (1 shift, 2 ctrl, 4 alt) as held keys, so Screen.hasShiftDown() and friends see them. */
	private static List<Integer> modifierKeys(int mods) {
		List<Integer> keys = new ArrayList<>();
		if ((mods & GLFW.GLFW_MOD_SHIFT) != 0)
			keys.add(GLFW.GLFW_KEY_LEFT_SHIFT);
		if ((mods & GLFW.GLFW_MOD_CONTROL) != 0)
			keys.add(GLFW.GLFW_KEY_LEFT_CONTROL);
		if ((mods & GLFW.GLFW_MOD_ALT) != 0)
			keys.add(GLFW.GLFW_KEY_LEFT_ALT);
		return keys;
	}

	/** A mouse button press or release through the game's own GLFW mouse-button callback. */
	private void press(int button, int mods, boolean down) throws Exception {
		onRender(() -> {
			Minecraft mc = mc();
			BridgeHooks.synthetic = true;
			try {
				((MouseHandlerAccessor) mc.mouseHandler).testbridge$onButton(mc.getWindow().handle(), new MouseButtonInfo(button, mods), down ? GLFW.GLFW_PRESS : GLFW.GLFW_RELEASE);
			} finally {
				BridgeHooks.synthetic = false;
			}
			return null;
		});
	}

	/** mc_hover: moves the cursor to x,y (or a slot's centre), lets frames render, and returns the tooltip drawn there as text. */
	public Object hover(JsonObject b) throws Exception {
		int waitFrames = Math.max(1, b.has("waitFrames") ? b.get("waitFrames").getAsInt() : 3);
		double[] pt = onRender(() -> {
			Minecraft mc = mc();
			if (mc.gui.screen() == null)
				throw new IllegalStateException("no screen open (tooltips only show on screens; open the inventory or a container first)");
			if (b.has("slot")) {
				if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> acs))
					throw new IllegalStateException("slot needs a container screen");
				int idx = b.get("slot").getAsInt();
				for (Slot sl : acs.getMenu().slots)
					if (sl.index == idx)
						return new double[] { acs.getGuiLeft() + sl.x + 8, acs.getGuiTop() + sl.y + 8 };
				throw new IllegalArgumentException("no slot " + idx);
			}
			if (!b.has("x") || !b.has("y"))
				throw new IllegalArgumentException("give slot, or x and y");
			return new double[] { b.get("x").getAsDouble(), b.get("y").getAsDouble() };
		});
		moveMouse(pt[0], pt[1]);
		awaitFrames(1);
		long since = frames;
		awaitFrames(waitFrames);
		return onRender(() -> {
			Minecraft mc = mc();
			boolean fresh = BridgeHooks.lastTooltipFrame >= since;
			Map<String, Object> out = ok("x", pt[0], "y", pt[1], "tooltip", fresh ? BridgeHooks.lastTooltip : List.of());
			if (mc.gui.screen() instanceof AbstractContainerScreen<?> acs) {
				Slot hs = null;
				for (Slot sl : acs.getMenu().slots)
					if (pt[0] >= acs.getGuiLeft() + sl.x - 1 && pt[0] < acs.getGuiLeft() + sl.x + 17 && pt[1] >= acs.getGuiTop() + sl.y - 1
							&& pt[1] < acs.getGuiTop() + sl.y + 17)
						hs = sl;
				if (hs != null) {
					out.put("slot", hs.index);
					out.put("item", describe(hs.getItem()));
				}
			}
			out.put("rawKeysHeld", new ArrayList<>(rawHeld));
			if (!fresh)
				out.put("note", "No tooltip was drawn there.");
			return out;
		});
	}

	/** mc_drag: press at the first point, move through the rest, release at the last. */
	public Object drag(JsonObject b) throws Exception {
		List<double[]> pts = new ArrayList<>();
		if (b.has("points")) {
			for (var e : b.getAsJsonArray("points")) {
				var arr = e.getAsJsonArray();
				pts.add(new double[] { arr.get(0).getAsDouble(), arr.get(1).getAsDouble() });
			}
		} else {
			double x1 = b.get("x1").getAsDouble(), y1 = b.get("y1").getAsDouble();
			double x2 = b.get("x2").getAsDouble(), y2 = b.get("y2").getAsDouble();
			int steps = Math.max(1, b.has("steps") ? b.get("steps").getAsInt() : 8);
			for (int i = 0; i <= steps; i++)
				pts.add(new double[] { x1 + (x2 - x1) * i / steps, y1 + (y2 - y1) * i / steps });
		}
		if (pts.size() < 2)
			throw new IllegalArgumentException("give x1,y1,x2,y2 or at least two points");
		int button = b.has("button") ? b.get("button").getAsInt() : 0;
		int mods = b.has("modifiers") ? b.get("modifiers").getAsInt() : 0;
		if (onRender(() -> mc().gui.screen() == null))
			throw new IllegalStateException("no screen open");
		Map<String, Object> before = onRender(BridgeOps::mouseSnapshot);
		List<Integer> held = modifierKeys(mods);
		BridgeHooks.VIRTUAL_KEYS.addAll(held);
		try {
			moveMouse(pts.get(0)[0], pts.get(0)[1]);
			awaitFrames(2);
			press(button, mods, true);
			awaitFrames(1);
			moveMouse(pts.get(0)[0], pts.get(0)[1]); // a drag event over the start point too, as a real hand gives
			awaitFrames(1);
			for (int i = 1; i < pts.size(); i++) {
				moveMouse(pts.get(i)[0], pts.get(i)[1]);
				awaitFrames(1);
			}
			press(button, mods, false);
			awaitFrames(2);
		} finally {
			BridgeHooks.VIRTUAL_KEYS.removeAll(held);
		}
		double[] last = pts.get(pts.size() - 1);
		Map<String, Object> out = ok("from", List.of(pts.get(0)[0], pts.get(0)[1]), "to", List.of(last[0], last[1]), "moves", pts.size() - 1, "button", button);
		out.put("before", before);
		out.put("after", onRender(BridgeOps::mouseSnapshot));
		return out;
	}

	/** mc_scroll: moves the cursor to x,y and turns the wheel through the game's GLFW scroll callback. */
	public Object scroll(JsonObject b) throws Exception {
		double amount = b.has("amount") ? b.get("amount").getAsDouble() : 1;
		double amountX = b.has("amountX") ? b.get("amountX").getAsDouble() : 0;
		boolean hasPoint = b.has("x") && b.has("y");
		List<Integer> held = modifierKeys(b.has("modifiers") ? b.get("modifiers").getAsInt() : 0);
		BridgeHooks.VIRTUAL_KEYS.addAll(held);
		String screen;
		try {
			if (hasPoint)
				moveMouse(b.get("x").getAsDouble(), b.get("y").getAsDouble());
			awaitFrames(hasPoint ? 2 : 0);
			screen = onRender(() -> {
				Minecraft mc = mc();
				((MouseHandlerAccessor) mc.mouseHandler).testbridge$onScroll(mc.getWindow().handle(), amountX, amount);
				return mc.gui.screen() == null ? null : mc.gui.screen().getClass().getName();
			});
			awaitFrames(2);
		} finally {
			BridgeHooks.VIRTUAL_KEYS.removeAll(held);
		}
		return ok("amount", amount, "amountX", amountX, "screen", screen, "note", screen == null ? "No screen open: the wheel went to the hotbar." : "");
	}

	private static int keyCode(String name) {
		String n = name.toLowerCase(Locale.ROOT);
		switch (n) {
			case "escape": case "esc": return InputConstants.KEY_ESCAPE;
			case "enter": case "return": return InputConstants.KEY_RETURN;
			case "tab": return InputConstants.KEY_TAB;
			case "backspace": return InputConstants.KEY_BACKSPACE;
			case "delete": return InputConstants.KEY_DELETE;
			case "space": return InputConstants.KEY_SPACE;
			case "up": return InputConstants.KEY_UP;
			case "down": return InputConstants.KEY_DOWN;
			case "left": return InputConstants.KEY_LEFT;
			case "right": return InputConstants.KEY_RIGHT;
			case "shift": case "lshift": return InputConstants.KEY_LSHIFT;
			case "rshift": return InputConstants.KEY_RSHIFT;
			case "ctrl": case "control": case "lctrl": return InputConstants.KEY_LCONTROL;
			case "rctrl": return InputConstants.KEY_RCONTROL;
			case "alt": case "lalt": return InputConstants.KEY_LALT;
			case "ralt": return InputConstants.KEY_RALT;
			case "home": return InputConstants.KEY_HOME;
			case "end": return InputConstants.KEY_END;
			case "pageup": return InputConstants.KEY_PAGEUP;
			case "pagedown": return InputConstants.KEY_PAGEDOWN;
			case "insert": return InputConstants.KEY_INSERT;
			default:
				if (n.matches("f[0-9]{1,2}"))
					return InputConstants.KEY_F1 + Integer.parseInt(n.substring(1)) - 1;
				if (n.length() == 1) {
					char c = Character.toUpperCase(n.charAt(0));
					if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))
						return c;
				}
				return Integer.parseInt(n);
		}
	}

	/** mc_key raw=true: press (in order) and release (in reverse) through the game's GLFW key callback. */
	public Object keyRaw(JsonObject b) throws Exception {
		String spec = b.get("key").getAsString().trim();
		List<Integer> codes = new ArrayList<>();
		boolean all = spec.equalsIgnoreCase("all");
		if (!all)
			for (String part : spec.length() > 1 ? spec.split("\\+") : new String[] { spec })
				if (!part.isBlank())
					codes.add(keyCode(part.trim()));
		if (codes.isEmpty() && !(all && b.has("down") && !b.get("down").getAsBoolean()))
			throw new IllegalArgumentException("no key given ('all' only works with down=false)");
		int extraMods = b.has("modifiers") ? b.get("modifiers").getAsInt() : 0;
		int holdTicks = b.has("holdTicks") ? b.get("holdTicks").getAsInt() : 0;
		if (b.has("down"))
			return keyRawHold(codes, b.get("down").getAsBoolean(), extraMods);
		String screenBefore = onRender(() -> mc().gui.screen() == null ? null : mc().gui.screen().getClass().getName());
		int mods = extraMods;
		try {
			for (int code : codes) {
				int m = mods;
				onRender(() -> {
					BridgeHooks.VIRTUAL_KEYS.add(code);
					sendKey(code, GLFW.GLFW_PRESS, m);
					return null;
				});
				mods |= modBit(code);
				awaitFrames(1);
			}
			if (holdTicks > 0)
				awaitTicks(holdTicks);
			else
				awaitFrames(1);
		} finally {
			for (int i = codes.size() - 1; i >= 0; i--) {
				int code = codes.get(i);
				mods &= ~modBit(code);
				int m = mods;
				onRender(() -> {
					sendKey(code, GLFW.GLFW_RELEASE, m);
					BridgeHooks.VIRTUAL_KEYS.remove(code);
					return null;
				});
				awaitFrames(1);
			}
		}
		awaitFrames(1);
		String screenAfter = onRender(() -> mc().gui.screen() == null ? null : mc().gui.screen().getClass().getName());
		return ok("keys", codes, "mode", "raw", "screenBefore", screenBefore, "screenAfter", screenAfter);
	}

	/** down=true presses the keys and returns at once (they stay held); down=false releases them ("all": every held key). */
	private Object keyRawHold(List<Integer> codes, boolean down, int extraMods) throws Exception {
		List<Integer> changed = new ArrayList<>();
		onRender(() -> {
			if (down) {
				int mods = extraMods;
				for (int k : rawHeld)
					mods |= modBit(k);
				for (int code : codes) {
					if (rawHeld.contains(code))
						continue;
					BridgeHooks.VIRTUAL_KEYS.add(code);
					sendKey(code, GLFW.GLFW_PRESS, mods);
					mods |= modBit(code);
					rawHeld.add(code);
					changed.add(code);
				}
			} else {
				List<Integer> release = codes.isEmpty() ? new ArrayList<>(rawHeld) : codes;
				for (int i = release.size() - 1; i >= 0; i--) {
					int code = release.get(i);
					if (!rawHeld.contains(code))
						continue;
					rawHeld.remove((Integer) code);
					int mods = extraMods;
					for (int k : rawHeld)
						mods |= modBit(k);
					sendKey(code, GLFW.GLFW_RELEASE, mods);
					BridgeHooks.VIRTUAL_KEYS.remove(code);
					changed.add(code);
				}
			}
			return null;
		});
		awaitFrames(2);
		String screen = onRender(() -> mc().gui.screen() == null ? null : mc().gui.screen().getClass().getName());
		return ok("mode", "raw", "down", down, "changed", changed, "rawKeysHeld", new ArrayList<>(rawHeld), "screen", screen);
	}

	private static void sendKey(int code, int action, int mods) {
		Minecraft mc = mc();
		int scancode = GLFW.glfwGetKeyScancode(code);
		((KeyboardHandlerAccessor) mc.keyboardHandler).testbridge$keyPress(mc.getWindow().handle(), action, new KeyEvent(code, Math.max(scancode, 0), mods));
	}

	private static int modBit(int code) {
		return switch (code) {
			case GLFW.GLFW_KEY_LEFT_SHIFT, GLFW.GLFW_KEY_RIGHT_SHIFT -> GLFW.GLFW_MOD_SHIFT;
			case GLFW.GLFW_KEY_LEFT_CONTROL, GLFW.GLFW_KEY_RIGHT_CONTROL -> GLFW.GLFW_MOD_CONTROL;
			case GLFW.GLFW_KEY_LEFT_ALT, GLFW.GLFW_KEY_RIGHT_ALT -> GLFW.GLFW_MOD_ALT;
			default -> 0;
		};
	}

	public Object key(JsonObject b) throws Exception {
		if (b.has("raw") && b.get("raw").getAsBoolean())
			return keyRaw(b);
		int code = keyCode(b.get("key").getAsString());
		int mods = b.has("modifiers") ? b.get("modifiers").getAsInt() : 0;
		return onRender(() -> {
			Minecraft mc = mc();
			Screen s = mc.gui.screen();
			if (s != null) {
				KeyEvent ke = new KeyEvent(code, 0, mods);
				boolean handled = s.keyPressed(ke);
				s.keyReleased(ke);
				return ok("key", code, "target", "screen", "handled", handled);
			}
			if (code == InputConstants.KEY_F1) { // F1 is handled by the keyboard handler, not a key mapping
				mc.gui.hud.toggle();
				return ok("key", code, "target", "hideGui", "hideGui", mc.gui.hud.isHidden());
			}
			if (code == InputConstants.KEY_ESCAPE && mc.level != null) {
				mc.pauseGame(false);
				return ok("key", code, "target", "pause");
			}
			KeyMapping.click(InputConstants.Type.KEYSYM.getOrCreate(code));
			return ok("key", code, "target", "keybind");
		});
	}

	public Object type(JsonObject b) throws Exception {
		String text = b.get("text").getAsString();
		return onRender(() -> {
			Screen s = mc().gui.screen();
			if (s == null)
				throw new IllegalStateException("no screen open");
			for (char c : text.toCharArray())
				s.charTyped(new CharacterEvent(c));
			return ok("typed", text.length());
		});
	}

	public Object slot(JsonObject b) throws Exception {
		int slot = b.get("slot").getAsInt();
		int button = b.has("button") ? b.get("button").getAsInt() : 0;
		ContainerInput type = ContainerInput.valueOf(b.has("type") ? b.get("type").getAsString().toUpperCase(Locale.ROOT) : "PICKUP");
		return onRender(() -> {
			Minecraft mc = mc();
			if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> acs) || mc.gameMode == null)
				throw new IllegalStateException("no container screen open");
			mc.gameMode.handleContainerInput(acs.getMenu().containerId, slot, button, type, mc.player);
			return ok("slot", slot, "type", type.name(), "carried", describe(acs.getMenu().getCarried()));
		});
	}

	public Object closeScreen() throws Exception {
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.gui.screen() == null)
				return ok("closed", false);
			if (mc.player != null)
				mc.player.closeContainer();
			else
				mc.gui.screen().onClose();
			return ok("closed", true);
		});
	}

	// ---------------------------------------------------------------- worlds

	public Object worlds() throws Exception {
		var source = mc().getLevelSource();
		List<LevelSummary> list = source.loadLevelSummaries(source.findLevelCandidates()).get(30, TimeUnit.SECONDS);
		List<Map<String, Object>> out = new ArrayList<>();
		for (LevelSummary s : list) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("id", s.getLevelId());
			m.put("name", s.getLevelName());
			m.put("lastPlayed", s.getLastPlayed());
			m.put("gameMode", s.getGameMode().getName());
			out.add(m);
		}
		return ok("worlds", out);
	}

	public Object createWorld(JsonObject b) throws Exception {
		String name = b.has("name") ? b.get("name").getAsString() : "Bridge Test";
		boolean flat = !b.has("flat") || b.get("flat").getAsBoolean();
		GameType mode = GameType.byName(b.has("gameMode") ? b.get("gameMode").getAsString() : "creative", GameType.CREATIVE);
		long seed = b.has("seed") ? b.get("seed").getAsLong() : WorldOptions.randomSeed();
		// World type: an explicit "preset" (e.g. "tfc:overworld"), else flat, else whatever the Create World screen
		// would pick. Mods such as TFC only set their default preset inside that screen, so ask the screen.
		String presetArg = b.has("preset") ? b.get("preset").getAsString() : "";
		ResourceKey<WorldPreset> presetKey;
		String presetSource;
		if (!presetArg.isEmpty() && !presetArg.equals("default")) {
			presetKey = ResourceKey.create(Registries.WORLD_PRESET, Identifier.parse(presetArg));
			presetSource = "argument";
		} else if (flat && presetArg.isEmpty()) {
			presetKey = WorldPresets.FLAT;
			presetSource = "flat";
		} else {
			ResourceKey<WorldPreset> fromScreen = defaultPresetFromCreateWorldScreen();
			presetKey = fromScreen != null ? fromScreen : WorldPresets.NORMAL;
			presetSource = fromScreen != null ? "create-world screen default" : "vanilla default (screen gave none)";
		}
		final ResourceKey<WorldPreset> preset = presetKey;
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.level != null)
				throw new IllegalStateException("already in a world; leave it first");
			String folder;
			try {
				folder = FileUtil.findAvailableName(mc.getLevelSource().getBaseDir(), name.replaceAll("[^A-Za-z0-9 _-]", "_"), "");
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
			LevelSettings settings = new LevelSettings(name, mode, new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false), true, WorldDataConfiguration.DEFAULT);
			WorldOptions options = new WorldOptions(seed, false, false);
			mc.execute(() -> mc.createWorldOpenFlows().createFreshLevel(folder, settings, options,
					ra -> ra.lookupOrThrow(Registries.WORLD_PRESET).getOrThrow(preset).value().createWorldDimensions(), new TitleScreen()));
			return ok("folder", folder, "preset", preset.identifier().toString(), "presetSource", presetSource,
					"note", "World is loading; poll state until inWorld is true.");
		});
	}

	/** Opens the vanilla Create World screen (where mods apply their default world type), reads its preset, closes it. */
	private static ResourceKey<WorldPreset> defaultPresetFromCreateWorldScreen() throws Exception {
		onRender(() -> {
			Minecraft mc = mc();
			if (mc.level != null)
				throw new IllegalStateException("already in a world; leave it first");
			CreateWorldScreen.openFresh(mc, () -> mc.gui.setScreen(new TitleScreen()));
			return null;
		});
		long deadline = System.currentTimeMillis() + 60_000;
		ResourceKey<WorldPreset> found = null;
		boolean opened = false;
		while (System.currentTimeMillis() < deadline) {
			Thread.sleep(250);
			Object[] r = onRender(() -> {
				if (mc().gui.screen() instanceof CreateWorldScreen cws) {
					var type = cws.getUiState().getWorldType();
					var holder = type == null ? null : type.preset();
					return new Object[] { Boolean.TRUE, holder == null ? null : holder.unwrapKey().orElse(null) };
				}
				return new Object[] { Boolean.FALSE, null };
			});
			if ((Boolean) r[0]) {
				opened = true;
				@SuppressWarnings("unchecked")
				ResourceKey<WorldPreset> k = (ResourceKey<WorldPreset>) r[1];
				found = k;
				break;
			}
		}
		if (opened) {
			onRender(() -> {
				if (mc().gui.screen() instanceof CreateWorldScreen cws)
					cws.onClose(); // also releases the screen's temporary data pack folder
				if (!(mc().gui.screen() instanceof TitleScreen))
					mc().gui.setScreen(new TitleScreen());
				return null;
			});
			Thread.sleep(500);
		}
		return found;
	}

	public Object openWorld(JsonObject b) throws Exception {
		String id = b.get("id").getAsString();
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.level != null)
				throw new IllegalStateException("already in a world; leave it first");
			mc.execute(() -> mc.createWorldOpenFlows().openWorld(id, () -> mc.gui.setScreen(new TitleScreen())));
			return ok("opening", id, "note", "Poll state until inWorld is true.");
		});
	}

	/** mc_connect: join a multiplayer server (from the title screen; leave any world first). */
	public Object connect(JsonObject b) throws Exception {
		String host = b.has("host") ? b.get("host").getAsString() : "127.0.0.1";
		int port = b.has("port") ? b.get("port").getAsInt() : 25565;
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.level != null)
				throw new IllegalStateException("already in a world; leave it first (mc_disconnect / mc_leave_world)");
			var addr = new net.minecraft.client.multiplayer.resolver.ServerAddress(host, port);
			var data = new net.minecraft.client.multiplayer.ServerData("Bridge test server", host + ":" + port, net.minecraft.client.multiplayer.ServerData.Type.OTHER);
			net.minecraft.client.gui.screens.ConnectScreen.startConnecting(new TitleScreen(), mc, addr, data, false, null);
			return ok("connecting", host + ":" + port, "player", mc.getUser().getName(), "note", "Poll state until inWorld is true.");
		});
	}

	public Object leaveWorld() throws Exception {
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.level == null)
				return ok("left", false);
			boolean local = mc.isLocalServer();
			mc.disconnectFromWorld(net.minecraft.client.multiplayer.ClientLevel.DEFAULT_QUIT_MESSAGE);
			return ok("left", true);
		});
	}

	// ---------------------------------------------------------------- world actions

	public Object command(JsonObject b) throws Exception {
		String cmd = b.get("command").getAsString().trim();
		if (cmd.startsWith("/"))
			cmd = cmd.substring(1);
		String c = cmd;
		long before;
		synchronized (this) {
			before = chatSeq;
		}
		onRender(() -> {
			if (mc().player == null)
				throw new IllegalStateException("not in a world");
			mc().player.connection.sendCommand(c);
			return null;
		});
		Thread.sleep(b.has("waitMs") ? b.get("waitMs").getAsLong() : 400);
		Map<String, String> q = new LinkedHashMap<>();
		q.put("since", Long.toString(before));
		return ok("command", c, "output", chat(q));
	}

	public Object useOnBlock(JsonObject b) throws Exception {
		BlockPos pos = new BlockPos(b.get("x").getAsInt(), b.get("y").getAsInt(), b.get("z").getAsInt());
		Direction face = Direction.byName(b.has("face") ? b.get("face").getAsString() : "up");
		if (face == null)
			face = Direction.UP;
		Direction f = face;
		InteractionHand hand = b.has("hand") && b.get("hand").getAsString().equalsIgnoreCase("off") ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
		int holdTicks = b.has("holdTicks") ? b.get("holdTicks").getAsInt() : 0;
		Map<String, Object> res = onRender(() -> {
			Minecraft mc = mc();
			if (mc.player == null || mc.gameMode == null)
				throw new IllegalStateException("not in a world");
			Vec3 hitVec = Vec3.atCenterOf(pos).add(f.getStepX() * 0.5, f.getStepY() * 0.5, f.getStepZ() * 0.5);
			lookAt(hitVec);
			double dist = mc.player.getEyePosition().distanceTo(hitVec);
			InteractionResult r = mc.gameMode.useItemOn(mc.player, hand, new BlockHitResult(hitVec, f, pos, false));
			if (r instanceof InteractionResult.Success s0 && s0.swingSource() == InteractionResult.SwingSource.CLIENT)
				mc.player.swing(hand);
			Map<String, Object> out = ok("result", resultName(r), "distance", round(dist), "block", mc.level.getBlockState(pos).toString(),
					"note", dist > 4.5 ? "Player is far away; the server may reject the interaction. Teleport closer first." : "");
			// Holding: like a real right-click, a block that doesn't take the click passes it on to the held item.
			if (holdTicks > 0 && !r.consumesAction() && r != InteractionResult.FAIL && !mc.player.getItemInHand(hand).isEmpty()) {
				InteractionResult r2 = mc.gameMode.useItem(mc.player, hand);
				if (r2 instanceof InteractionResult.Success s1 && s1.swingSource() == InteractionResult.SwingSource.CLIENT)
					mc.player.swing(hand);
				out.put("itemResult", resultName(r2));
			}
			return out;
		});
		Map<String, Object> hold = holdUse(holdTicks);
		if (hold != null)
			res.put("hold", hold);
		return res;
	}

	/** Hold or release a movement/action key (sneak, sprint, jump, forward, back, left, right, use, attack). */
	public Object hold(JsonObject b) throws Exception {
		String name = b.get("key").getAsString().toLowerCase(java.util.Locale.ROOT);
		boolean down = !b.has("down") || b.get("down").getAsBoolean();
		return onRender(() -> {
			var o = mc().options;
			KeyMapping k = switch (name) {
				case "sneak", "shift" -> o.keyShift;
				case "sprint" -> o.keySprint;
				case "jump" -> o.keyJump;
				case "forward", "w" -> o.keyUp;
				case "back", "s" -> o.keyDown;
				case "left", "a" -> o.keyLeft;
				case "right", "d" -> o.keyRight;
				case "use" -> o.keyUse;
				case "attack" -> o.keyAttack;
				default -> throw new IllegalArgumentException("unknown key " + name);
			};
			if (b.has("tap") && b.get("tap").getAsBoolean()) {
				// One click: the binding's next handling sees a single press, nothing stays held.
				if (k == o.keyAttack || k == o.keyUse)
					((MinecraftAccessor) mc()).testbridge$setMissTime(0);
				KeyMapping.click(k.getKey());
				return ok("key", name, "tap", true);
			}
			k.setDown(down);
			// Mods that poll the raw key state (Create train controls, for one) only see keys that read as held.
			InputConstants.Key bound = k.getKey();
			if (bound.getType() == InputConstants.Type.KEYSYM && bound.getValue() > 0) {
				if (down) {
					holdVirtual.add(bound.getValue());
					BridgeHooks.VIRTUAL_KEYS.add(bound.getValue());
				} else if (holdVirtual.remove((Integer) bound.getValue()) && !rawHeld.contains(bound.getValue())) {
					BridgeHooks.VIRTUAL_KEYS.remove(bound.getValue());
				}
			}
			if (k == o.keyAttack && !attackActive) {
				BridgeHooks.forceAttack = down; // keep mining while held, though the mouse isn't grabbed
				if (down && mc().gui.screen() == null) {
					((MinecraftAccessor) mc()).testbridge$setMissTime(0);
					KeyMapping.click(k.getKey()); // the press itself (hit or start mining)
				}
			}
			return ok("key", name, "down", down);
		});
	}

	/** Use the held item without targeting a block (right-click in the air). */
	public Object useItem(JsonObject b) throws Exception {
		InteractionHand hand = b.has("hand") && b.get("hand").getAsString().equalsIgnoreCase("off") ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
		int holdTicks = b.has("holdTicks") ? b.get("holdTicks").getAsInt() : 0;
		Map<String, Object> res = onRender(() -> {
			Minecraft mc = mc();
			if (mc.player == null || mc.gameMode == null)
				throw new IllegalStateException("not in a world");
			InteractionResult r = mc.gameMode.useItem(mc.player, hand);
			if (r instanceof InteractionResult.Success s0 && s0.swingSource() == InteractionResult.SwingSource.CLIENT)
				mc.player.swing(hand);
			return ok("result", resultName(r), "sneaking", mc.player.isShiftKeyDown(), "usingItem", mc.player.isUsingItem());
		});
		Map<String, Object> hold = holdUse(holdTicks);
		if (hold != null)
			res.put("hold", hold);
		return res;
	}

	public Object look(JsonObject b) throws Exception {
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.player == null)
				throw new IllegalStateException("not in a world");
			if (b.has("x"))
				lookAt(new Vec3(b.get("x").getAsDouble(), b.get("y").getAsDouble(), b.get("z").getAsDouble()));
			else {
				mc.player.setYRot(b.get("yaw").getAsFloat());
				mc.player.setXRot(Mth.clamp(b.get("pitch").getAsFloat(), -90f, 90f));
			}
			return ok("yaw", round(mc.player.getYRot()), "pitch", round(mc.player.getXRot()));
		});
	}

	private static void lookAt(Vec3 target) {
		var p = mc().player;
		Vec3 eye = p.getEyePosition();
		double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
		double h = Math.sqrt(dx * dx + dz * dz);
		p.setYRot((float) (Mth.atan2(dz, dx) * (180 / Math.PI)) - 90f);
		p.setXRot((float) -(Mth.atan2(dy, h) * (180 / Math.PI)));
		p.setYHeadRot(p.getYRot());
	}

	public Object block(JsonObject b) throws Exception {
		BlockPos pos = new BlockPos(b.get("x").getAsInt(), b.get("y").getAsInt(), b.get("z").getAsInt());
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.level == null)
				throw new IllegalStateException("not in a world");
			BlockState st = mc.level.getBlockState(pos);
			BlockEntity be = mc.level.getBlockEntity(pos);
			return ok("pos", posList(pos), "block", st.toString(), "blockEntity", be == null ? null : String.valueOf(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType())),
					"blockEntityData", be == null ? null : be.saveWithFullMetadata(mc.level.registryAccess()).toString());
		});
	}

	// ---------------------------------------------------------------- window

	private static Map<String, Object> windowInfo() {
		Minecraft mc = mc();
		Window w = mc.getWindow();
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("width", w.getScreenWidth());
		m.put("height", w.getScreenHeight());
		m.put("framebufferWidth", w.getWidth());
		m.put("framebufferHeight", w.getHeight());
		m.put("guiScale", w.getGuiScale());
		m.put("guiWidth", w.getGuiScaledWidth());
		m.put("guiHeight", w.getGuiScaledHeight());
		m.put("fullscreen", w.isFullscreen());
		m.put("minimized", GLFW.glfwGetWindowAttrib(w.handle(), GLFW.GLFW_ICONIFIED) != 0);
		m.put("maximized", GLFW.glfwGetWindowAttrib(w.handle(), GLFW.GLFW_MAXIMIZED) != 0);
		return m;
	}

	/** mc_window: resize the game window and/or switch fullscreen; restores a minimized or maximized window first. */
	public Object window(JsonObject b) throws Exception {
		Map<String, Object> before = onRender(BridgeOps::windowInfo);
		onRender(() -> {
			Window w = mc().getWindow();
			long h = w.handle();
			boolean restore = !b.has("restore") || b.get("restore").getAsBoolean();
			if (restore && (GLFW.glfwGetWindowAttrib(h, GLFW.GLFW_ICONIFIED) != 0 || (b.has("width") && GLFW.glfwGetWindowAttrib(h, GLFW.GLFW_MAXIMIZED) != 0)))
				GLFW.glfwRestoreWindow(h);
			if (b.has("fullscreen") && b.get("fullscreen").getAsBoolean() != w.isFullscreen())
				w.toggleFullScreen(); // applied on the next frame, like F11 (options.txt is left alone)
			return null;
		});
		awaitFrames(3);
		if (b.has("width") || b.has("height")) {
			onRender(() -> {
				Window w = mc().getWindow();
				if (w.isFullscreen() && !(b.has("fullscreen") && !b.get("fullscreen").getAsBoolean()))
					return null; // a size only applies to windowed mode
				int nw = b.has("width") ? b.get("width").getAsInt() : w.getScreenWidth();
				int nh = b.has("height") ? b.get("height").getAsInt() : w.getScreenHeight();
				w.setWindowed(Math.max(64, nw), Math.max(64, nh));
				return null;
			});
			awaitFrames(3);
		}
		Thread.sleep(150);
		awaitFrames(2);
		return ok("before", before, "after", onRender(BridgeOps::windowInfo));
	}

	// ---------------------------------------------------------------- screenshot

	public byte[] screenshotPng(int maxWidth) throws Exception {
		return screenshotPng(maxWidth, 0);
	}

	/** width > 0 scales to exactly that width (up or down); otherwise maxWidth only shrinks. */
	public byte[] screenshotPng(int maxWidth, int width) throws Exception {
		// 26.1 reads the frame back from the GPU asynchronously: ask on the render thread, wait here.
		java.util.concurrent.CompletableFuture<NativeImage> shot = new java.util.concurrent.CompletableFuture<>();
		onRender(() -> {
			Screenshot.takeScreenshot(mc().gameRenderer.mainRenderTarget(), shot::complete);
			return null;
		});
		try (NativeImage img = shot.get(20, TimeUnit.SECONDS)) {
			int w = img.getWidth(), h = img.getHeight();
			int target = width > 0 ? width : (maxWidth > 0 && w > maxWidth ? maxWidth : 0);
			if (target > 0 && target != w) {
				int nh = Math.max(1, h * target / w);
				try (NativeImage small = new NativeImage(target, nh, false)) {
					img.resizeSubRectTo(0, 0, w, h, small);
					return png(small);
				}
			}
			return png(img);
		}
	}

	private static byte[] png(NativeImage img) throws java.io.IOException {
		java.nio.file.Path tmp = java.nio.file.Files.createTempFile("testbridge-shot", ".png");
		try {
			img.writeToFile(tmp);
			return java.nio.file.Files.readAllBytes(tmp);
		} finally {
			java.nio.file.Files.deleteIfExists(tmp);
		}
	}

	private static String resultName(InteractionResult r) {
		if (r instanceof InteractionResult.Success s)
			return s.swingSource() == InteractionResult.SwingSource.CLIENT ? "SUCCESS" : s.swingSource() == InteractionResult.SwingSource.SERVER ? "SUCCESS_SERVER" : "CONSUME";
		return r.getClass().getSimpleName().toUpperCase(Locale.ROOT);
	}

	// ---------------------------------------------------------------- helpers

	private static Object describe(ItemStack st) {
		if (st == null || st.isEmpty())
			return null;
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("id", BuiltInRegistries.ITEM.getKey(st.getItem()).toString());
		m.put("count", st.getCount());
		m.put("name", st.getHoverName().getString());
		return m;
	}

	private static List<Integer> posList(BlockPos p) {
		return List.of(p.getX(), p.getY(), p.getZ());
	}

	private static double round(double d) {
		return Math.round(d * 100.0) / 100.0;
	}
}
