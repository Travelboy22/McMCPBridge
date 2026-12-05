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
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameRules;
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
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.storage.LevelSummary;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.FileUtil;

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
		return SharedConstants.getCurrentVersion().getName();
	}

	String loaderName() {
		return "neoforge";
	}

	String gameDir() {
		return FMLPaths.GAMEDIR.get().toAbsolutePath().toString();
	}

	// ---------------------------------------------------------------- chat log

	public synchronized void recordChat(Component message, boolean system) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("seq", ++chatSeq);
		m.put("system", system);
		m.put("text", message.getString());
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

	// ---------------------------------------------------------------- state / screen

	public Object state() throws Exception {
		return onRender(() -> {
			Minecraft mc = mc();
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("minecraft", minecraftVersion());
			m.put("loader", loaderName());
			Screen s = mc.screen;
			m.put("screen", s == null ? null : s.getClass().getName());
			m.put("screenTitle", s == null ? null : s.getTitle().getString());
			m.put("loading", mc.getOverlay() != null);
			m.put("inWorld", mc.level != null);
			m.put("paused", mc.isPaused());
			m.put("mouseGrabbed", mc.mouseHandler.isMouseGrabbed());
			m.put("windowFocused", mc.isWindowActive());
			if (mc.getSingleplayerServer() != null)
				m.put("world", mc.getSingleplayerServer().getWorldData().getLevelName());
			if (mc.player != null && mc.level != null) {
				Map<String, Object> p = new LinkedHashMap<>();
				p.put("x", round(mc.player.getX()));
				p.put("y", round(mc.player.getY()));
				p.put("z", round(mc.player.getZ()));
				p.put("yaw", round(mc.player.getYRot()));
				p.put("pitch", round(mc.player.getXRot()));
				p.put("dimension", mc.level.dimension().location().toString());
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
			Screen s = mc.screen;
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
			Screen s = mc().screen;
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
			boolean handled = s.mouseClicked(x, y, button);
			s.mouseReleased(x, y, button);
			return ok("clicked", target, "x", x, "y", y, "handled", handled);
		});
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
			case "shift": return InputConstants.KEY_LSHIFT;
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

	public Object key(JsonObject b) throws Exception {
		int code = keyCode(b.get("key").getAsString());
		int mods = b.has("modifiers") ? b.get("modifiers").getAsInt() : 0;
		return onRender(() -> {
			Minecraft mc = mc();
			Screen s = mc.screen;
			if (s != null) {
				boolean handled = s.keyPressed(code, 0, mods);
				s.keyReleased(code, 0, mods);
				return ok("key", code, "target", "screen", "handled", handled);
			}
			if (code == InputConstants.KEY_F1) { // F1 is handled by the keyboard handler, not a key mapping
				mc.options.hideGui = !mc.options.hideGui;
				return ok("key", code, "target", "hideGui", "hideGui", mc.options.hideGui);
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
			Screen s = mc().screen;
			if (s == null)
				throw new IllegalStateException("no screen open");
			for (char c : text.toCharArray())
				s.charTyped(c, 0);
			return ok("typed", text.length());
		});
	}

	public Object slot(JsonObject b) throws Exception {
		int slot = b.get("slot").getAsInt();
		int button = b.has("button") ? b.get("button").getAsInt() : 0;
		ClickType type = ClickType.valueOf(b.has("type") ? b.get("type").getAsString().toUpperCase(Locale.ROOT) : "PICKUP");
		return onRender(() -> {
			Minecraft mc = mc();
			if (!(mc.screen instanceof AbstractContainerScreen<?> acs) || mc.gameMode == null)
				throw new IllegalStateException("no container screen open");
			mc.gameMode.handleInventoryMouseClick(acs.getMenu().containerId, slot, button, type, mc.player);
			return ok("slot", slot, "type", type.name(), "carried", describe(acs.getMenu().getCarried()));
		});
	}

	public Object closeScreen() throws Exception {
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.screen == null)
				return ok("closed", false);
			if (mc.player != null)
				mc.player.closeContainer();
			else
				mc.screen.onClose();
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
			presetKey = ResourceKey.create(Registries.WORLD_PRESET, ResourceLocation.parse(presetArg));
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
			LevelSettings settings = new LevelSettings(name, mode, false, Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
			WorldOptions options = new WorldOptions(seed, false, false);
			mc.execute(() -> mc.createWorldOpenFlows().createFreshLevel(folder, settings, options,
					ra -> ra.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(preset).value().createWorldDimensions(), new TitleScreen()));
			return ok("folder", folder, "preset", preset.location().toString(), "presetSource", presetSource,
					"note", "World is loading; poll state until inWorld is true.");
		});
	}

	/** Opens the vanilla Create World screen (where mods apply their default world type), reads its preset, closes it. */
	private static ResourceKey<WorldPreset> defaultPresetFromCreateWorldScreen() throws Exception {
		onRender(() -> {
			Minecraft mc = mc();
			if (mc.level != null)
				throw new IllegalStateException("already in a world; leave it first");
			CreateWorldScreen.openFresh(mc, new TitleScreen());
			return null;
		});
		long deadline = System.currentTimeMillis() + 60_000;
		ResourceKey<WorldPreset> found = null;
		boolean opened = false;
		while (System.currentTimeMillis() < deadline) {
			Thread.sleep(250);
			Object[] r = onRender(() -> {
				if (mc().screen instanceof CreateWorldScreen cws) {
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
				if (mc().screen instanceof CreateWorldScreen cws)
					cws.onClose(); // also releases the screen's temporary data pack folder
				if (!(mc().screen instanceof TitleScreen))
					mc().setScreen(new TitleScreen());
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
			mc.execute(() -> mc.createWorldOpenFlows().openWorld(id, () -> mc.setScreen(new TitleScreen())));
			return ok("opening", id, "note", "Poll state until inWorld is true.");
		});
	}

	public Object leaveWorld() throws Exception {
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.level == null)
				return ok("left", false);
			boolean local = mc.isLocalServer();
			mc.level.disconnect();
			if (local)
				mc.disconnect(new GenericMessageScreen(Component.translatable("menu.savingLevel")));
			else
				mc.disconnect();
			mc.setScreen(new TitleScreen());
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
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.player == null || mc.gameMode == null)
				throw new IllegalStateException("not in a world");
			Vec3 hitVec = Vec3.atCenterOf(pos).add(f.getStepX() * 0.5, f.getStepY() * 0.5, f.getStepZ() * 0.5);
			lookAt(hitVec);
			double dist = mc.player.getEyePosition().distanceTo(hitVec);
			InteractionResult r = mc.gameMode.useItemOn(mc.player, hand, new BlockHitResult(hitVec, f, pos, false));
			if (r.shouldSwing())
				mc.player.swing(hand);
			return ok("result", r.name(), "distance", round(dist), "block", mc.level.getBlockState(pos).toString(),
					"note", dist > 4.5 ? "Player is far away; the server may reject the interaction. Teleport closer first." : "");
		});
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
			k.setDown(down);
			return ok("key", name, "down", down);
		});
	}

	/** Use the held item without targeting a block (right-click in the air). */
	public Object useItem(JsonObject b) throws Exception {
		InteractionHand hand = b.has("hand") && b.get("hand").getAsString().equalsIgnoreCase("off") ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
		return onRender(() -> {
			Minecraft mc = mc();
			if (mc.player == null || mc.gameMode == null)
				throw new IllegalStateException("not in a world");
			InteractionResult r = mc.gameMode.useItem(mc.player, hand);
			if (r.shouldSwing())
				mc.player.swing(hand);
			return ok("result", r.name(), "sneaking", mc.player.isShiftKeyDown());
		});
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

	// ---------------------------------------------------------------- screenshot

	public byte[] screenshotPng(int maxWidth) throws Exception {
		return onRender(() -> {
			try (NativeImage img = Screenshot.takeScreenshot(mc().getMainRenderTarget())) {
				int w = img.getWidth(), h = img.getHeight();
				if (maxWidth > 0 && w > maxWidth) {
					int nh = Math.max(1, h * maxWidth / w);
					try (NativeImage small = new NativeImage(maxWidth, nh, false)) {
						img.resizeSubRectTo(0, 0, w, h, small);
						return small.asByteArray();
					}
				}
				return img.asByteArray();
			} catch (java.io.IOException e) {
				throw new RuntimeException(e);
			}
		});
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
