package dev.claude.testbridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/**
 * Simple Voice Chat test support. Everything here works through reflection and @Pseudo mixins, so the
 * bridge has no dependency on the voice chat mod: without it every call reports present=false.
 *
 * - The voice chat never opens a real microphone while the bridge is loaded: MicrophoneManager hands out
 *   a stand-in microphone that gives silence, or a test tone while mc_voice_say runs.
 * - Test mode (on by default) makes the voice chat act as set up and enabled without touching its saved
 *   settings, so nobody has to click through its setup screen.
 * - Silent (on by default): voice chat sound is noted, then replaced with silence before it is played.
 */
public final class VoiceBridge {
	private VoiceBridge() {}

	public static final int RATE = 48000;
	public static final int FRAME = 960; // 20 ms at 48 kHz

	public static volatile boolean testMode = true;
	public static volatile boolean silent = true;
	public static volatile String lastError;
	public static volatile long lastErrorMs;
	static final AtomicInteger fakeMicsCreated = new AtomicInteger();

	// ---- say state (written by the HTTP thread, read by the voice chat's microphone thread)
	private static volatile int sayFramesLeft;
	private static volatile double sayFreq = 440, sayAmp = 0.5, sayPhase;
	public static volatile boolean sayWhisper;
	/** True while the frame the microphone thread is working on is part of the test tone. */
	public static volatile boolean toneFrame;
	static final AtomicInteger packetsSent = new AtomicInteger();
	static final AtomicInteger tonePacketsSent = new AtomicInteger();

	// ---- hear state
	private static volatile boolean capturing;
	private static volatile long captureStartMs, captureStopMs;
	private static volatile boolean captureKeepWav;
	private static volatile Boolean silentBeforeCapture;
	private static final Map<UUID, Capture> captures = new ConcurrentHashMap<>();

	// ------------------------------------------------------------------ presence and reflection

	private static Boolean present;

	public static boolean present() {
		if (present == null) {
			try {
				Class.forName("de.maxhenkel.voicechat.voice.client.ClientManager", false, VoiceBridge.class.getClassLoader());
				present = true;
			} catch (Throwable t) {
				present = false;
			}
		}
		return present;
	}

	private static Class<?> cls(String name) throws ClassNotFoundException {
		return Class.forName(name, true, VoiceBridge.class.getClassLoader());
	}

	private static Object stat(String cls, String method) {
		try {
			Method m = cls(cls).getMethod(method);
			return m.invoke(null);
		} catch (Throwable t) {
			return null;
		}
	}

	private static Object call(Object o, String method, Object... args) {
		if (o == null)
			return null;
		try {
			for (Method m : o.getClass().getMethods()) {
				if (m.getName().equals(method) && m.getParameterCount() == args.length)
					return m.invoke(o, args);
			}
		} catch (Throwable t) {
			return null;
		}
		return null;
	}

	private static Object field(Object o, String name) {
		if (o == null)
			return null;
		Class<?> c = o.getClass();
		while (c != null) {
			try {
				Field f = c.getDeclaredField(name);
				f.setAccessible(true);
				return f.get(o);
			} catch (NoSuchFieldException e) {
				c = c.getSuperclass();
			} catch (Throwable t) {
				return null;
			}
		}
		return null;
	}

	private static Object configValue(String entry) {
		try {
			Object cfg = cls("de.maxhenkel.voicechat.VoicechatClient").getField("CLIENT_CONFIG").get(null);
			Object e = cfg.getClass().getField(entry).get(cfg);
			Object v = call(e, "get");
			return v instanceof Enum<?> en ? en.name() : v;
		} catch (Throwable t) {
			return null;
		}
	}

	private static Object client() {
		return stat("de.maxhenkel.voicechat.voice.client.ClientManager", "getClient");
	}

	private static Object stateManager() {
		return stat("de.maxhenkel.voicechat.voice.client.ClientManager", "getPlayerStateManager");
	}

	/** Tell the voice server our (test mode) state, on the game thread. */
	public static void syncOwnState() {
		Object psm = stateManager();
		if (psm != null)
			Minecraft.getInstance().execute(() -> call(psm, "syncOwnState"));
	}

	// ------------------------------------------------------------------ stand-in microphone

	/** Called by the MicrophoneManager mixin instead of opening a real microphone. */
	public static Object createFakeMic() {
		try {
			Class<?> iface = cls("de.maxhenkel.voicechat.voice.client.microphone.Microphone");
			FakeMic h = new FakeMic();
			Object mic = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] { iface }, h);
			fakeMicsCreated.incrementAndGet();
			TestBridgeLog.info("Voice chat: using the test bridge's stand-in microphone (no real microphone is opened)");
			return mic;
		} catch (Throwable t) {
			lastError = "stand-in microphone failed: " + t;
			lastErrorMs = System.currentTimeMillis();
			TestBridgeLog.error("Voice chat stand-in microphone failed", t);
			return null;
		}
	}

	private static final class FakeMic implements InvocationHandler {
		boolean open, started;
		long epochNanos;
		long served;

		@Override
		public Object invoke(Object proxy, Method method, Object[] args) {
			switch (method.getName()) {
				case "open": open = true; return null;
				case "start": if (!started) { started = true; epochNanos = System.nanoTime(); served = 0; } return null;
				case "stop": started = false; return null;
				case "close": started = false; open = false; return null;
				case "isOpen": return open;
				case "isStarted": return started;
				case "available": {
					if (!started)
						return 0;
					long due = (System.nanoTime() - epochNanos) / 20_000_000L - served;
					if (due > 5) { // the thread fell behind: don't burst, drop the backlog
						served += due - 1;
						due = 1;
					}
					return due > 0 ? FRAME : 0;
				}
				case "read": {
					served++;
					return nextFrame();
				}
				case "hashCode": return System.identityHashCode(proxy);
				case "equals": return proxy == args[0];
				case "toString": return "TestBridgeFakeMicrophone";
				default: return null;
			}
		}
	}

	private static short[] nextFrame() {
		short[] f = new short[FRAME];
		if (sayFramesLeft > 0) {
			double step = 2 * Math.PI * sayFreq / RATE;
			double ph = sayPhase;
			double amp = sayAmp * 32767;
			for (int i = 0; i < FRAME; i++) {
				f[i] = (short) Math.round(Math.sin(ph) * amp);
				ph += step;
			}
			sayPhase = ph % (2 * Math.PI);
			sayFramesLeft--;
			toneFrame = true;
		} else {
			toneFrame = false;
		}
		return f;
	}

	/** MicThread.sendAudioPacket hook. */
	public static void onSendAudioPacket() {
		packetsSent.incrementAndGet();
		if (toneFrame)
			tonePacketsSent.incrementAndGet();
	}

	public static void onModError(String key, Object detail) {
		lastError = key + (detail == null ? "" : ": " + detail);
		lastErrorMs = System.currentTimeMillis();
	}

	// ------------------------------------------------------------------ hearing

	private static final class Capture {
		final UUID id;
		volatile UUID sender;
		final Map<String, Integer> kinds = new ConcurrentHashMap<>();
		int packets, stopPackets, whisperPackets;
		long firstMs = -1, lastMs = -1, samples;
		double sumSq;
		int peak;
		float distance = -1;
		final short[] analysis = new short[RATE]; // up to 1 s of sound for the frequency estimate
		int analysisLen;
		ByteArrayOutputStream wav;
		// arrival and playback (AudioChannel.addToQueue / Speaker.play)
		int arrived, arrivedStop, played, playedPositional;
		final int[] arrivedBins = new int[BINS], playedBins = new int[BINS];
		long lastPlayedMs = -1, maxPlayedGapMs;
		double distMin = Double.MAX_VALUE, distMax, distSum;

		Capture(UUID id) {
			this.id = id;
		}
	}

	static final int BINS = 1200; // 100 ms each: two minutes

	private static Method channelIdMethod;

	private static UUID channelId(Object channel) {
		try {
			if (channelIdMethod == null)
				channelIdMethod = channel.getClass().getMethod("getChannelId");
			return (UUID) channelIdMethod.invoke(channel);
		} catch (Throwable t) {
			return null;
		}
	}

	private static int bin(long ms) {
		int b = (int) (ms / 100);
		return b < 0 ? 0 : Math.min(b, BINS - 1);
	}

	/** AudioChannel.addToQueue: a sound packet for this speaker reached the client. */
	public static void onArrive(Object channel, Object packet) {
		if (!capturing)
			return;
		UUID id = channelId(channel);
		if (id == null)
			return;
		Capture c = captures.computeIfAbsent(id, Capture::new);
		Object data = call(packet, "getData");
		Object sender = call(packet, "getSender");
		synchronized (c) {
			if (sender instanceof UUID u)
				c.sender = u;
			if (data instanceof byte[] d && d.length == 0) {
				c.arrivedStop++;
			} else {
				c.arrived++;
				c.arrivedBins[bin(System.currentTimeMillis() - captureStartMs)]++;
			}
		}
	}

	/** AudioChannel.writeToSpeaker is handing a frame to Speaker.play (pos null: not positional). */
	public static void onPlayed(Object channel, Vec3 pos) {
		if (!capturing)
			return;
		UUID id = channelId(channel);
		if (id == null)
			return;
		double dist = -1;
		if (pos != null) {
			try {
				Vec3 cam = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
				dist = cam.distanceTo(pos);
			} catch (Throwable ignored) {}
		}
		Capture c = captures.computeIfAbsent(id, Capture::new);
		long now = System.currentTimeMillis() - captureStartMs;
		synchronized (c) {
			c.played++;
			c.playedBins[bin(now)]++;
			if (c.lastPlayedMs >= 0)
				c.maxPlayedGapMs = Math.max(c.maxPlayedGapMs, now - c.lastPlayedMs);
			c.lastPlayedMs = now;
			if (dist >= 0) {
				c.playedPositional++;
				c.distSum += dist;
				c.distMin = Math.min(c.distMin, dist);
				c.distMax = Math.max(c.distMax, dist);
			}
		}
	}

	/** Voice chat is about to play rawAudio for channel id. Returns what should really be played. */
	public static short[] onReceive(String kind, UUID id, UUID sender, short[] raw, boolean whisper, float distance) {
		if (raw == null)
			return null;
		if (capturing) {
			Capture c = captures.computeIfAbsent(id, Capture::new);
			synchronized (c) {
				if (sender != null)
					c.sender = sender;
				if (distance >= 0)
					c.distance = distance;
				long now = System.currentTimeMillis() - captureStartMs;
				if (raw.length == 0) {
					c.stopPackets++;
				} else {
					c.kinds.merge(kind, 1, Integer::sum);
					c.packets++;
					if (whisper)
						c.whisperPackets++;
					if (c.firstMs < 0)
						c.firstMs = now;
					c.lastMs = now;
					c.samples += raw.length;
					for (short s : raw) {
						c.sumSq += (double) s * s;
						int a = Math.abs((int) s);
						if (a > c.peak)
							c.peak = a;
					}
					// skip the first two packets (decoder warm-up) for the frequency estimate
					if (c.packets > 2 && c.analysisLen < c.analysis.length) {
						int n = Math.min(raw.length, c.analysis.length - c.analysisLen);
						System.arraycopy(raw, 0, c.analysis, c.analysisLen, n);
						c.analysisLen += n;
					}
					if (captureKeepWav) {
						if (c.wav == null)
							c.wav = new ByteArrayOutputStream();
						if (c.wav.size() < RATE * 2 * 300) { // 5 minutes at most
							ByteBuffer bb = ByteBuffer.allocate(raw.length * 2).order(ByteOrder.LITTLE_ENDIAN);
							for (short s : raw)
								bb.putShort(s);
							c.wav.writeBytes(bb.array());
						}
					}
				}
			}
		}
		if (silent && raw.length > 0)
			return new short[raw.length];
		return raw;
	}

	private static double goertzel(short[] x, int n, double freq) {
		double w = 2 * Math.PI * freq / RATE, cw = 2 * Math.cos(w);
		double s1 = 0, s2 = 0;
		for (int i = 0; i < n; i++) {
			double s = x[i] + cw * s1 - s2;
			s2 = s1;
			s1 = s;
		}
		return s1 * s1 + s2 * s2 - cw * s1 * s2;
	}

	private static double dominantHz(short[] x, int n) {
		if (n < FRAME * 5)
			return -1;
		int len = Math.min(n, RATE / 2); // half a second is plenty and keeps this quick
		double best = -1, bestP = 0;
		for (double f = 50; f <= 4000; f += 10) {
			double p = goertzel(x, len, f);
			if (p > bestP) { bestP = p; best = f; }
		}
		double coarse = best;
		for (double f = coarse - 10; f <= coarse + 10; f += 1) {
			double p = goertzel(x, len, f);
			if (p > bestP) { bestP = p; best = f; }
		}
		return best;
	}

	// ------------------------------------------------------------------ HTTP side

	public static Map<String, Object> state(JsonObject b) {
		Map<String, Object> m = new LinkedHashMap<>();
		if (b != null && b.has("testMode")) {
			testMode = b.get("testMode").getAsBoolean();
			syncOwnState();
		}
		if (b != null && b.has("silent"))
			silent = b.get("silent").getAsBoolean();
		m.put("present", present());
		if (!present()) {
			m.put("note", "Simple Voice Chat is not installed in this game");
			return m;
		}
		m.put("testMode", testMode);
		m.put("silent", silent);
		m.put("standInMicrophone", fakeMicsCreated.get() > 0);
		Object client = client();
		m.put("clientRunning", client != null);
		Object conn = call(client, "getConnection");
		Map<String, Object> link = new LinkedHashMap<>();
		link.put("exists", conn != null);
		if (conn != null) {
			link.put("authenticated", field(conn, "authenticated"));
			link.put("connected", call(conn, "isConnected"));
			link.put("initialized", call(conn, "isInitialized"));
			Object addr = call(conn, "getAddress");
			if (addr instanceof InetAddress ia)
				link.put("address", ia.getHostAddress());
			Object data = call(conn, "getData");
			link.put("serverIP", call(data, "getServerIP"));
			link.put("port", call(data, "getServerPort"));
			link.put("voiceDistance", call(data, "getVoiceChatDistance"));
			link.put("groupsEnabled", call(data, "groupsEnabled"));
			Object codec = call(data, "getCodec");
			if (codec != null)
				link.put("codec", codec.toString());
		}
		m.put("link", link);
		if (client != null) {
			m.put("soundOutputReady", call(client, "getSoundManager") != null);
			Object mic = call(client, "getMicThread");
			m.put("microphoneThread", mic == null ? "none" : Boolean.TRUE.equals(call(mic, "isClosed")) ? "stopped" : "running");
			if (mic != null)
				m.put("talking", call(mic, "isTalking"));
		}
		Object psm = stateManager();
		if (psm != null) {
			m.put("disabledNow", call(psm, "isDisabled"));
			m.put("voiceDisconnected", call(psm, "isDisconnected"));
			m.put("mutedNow", call(psm, "isMuted"));
			Object g = call(psm, "getGroupID");
			m.put("group", g == null ? null : g.toString());
		}
		Map<String, Object> saved = new LinkedHashMap<>();
		saved.put("onboardingFinished", configValue("onboardingFinished"));
		saved.put("muted", configValue("muted"));
		saved.put("disabled", configValue("disabled"));
		saved.put("activation", configValue("microphoneActivationType"));
		saved.put("denoiser", configValue("denoiser"));
		saved.put("agc", configValue("agc"));
		m.put("savedSettings", saved);
		m.put("players", players(psm));
		m.put("offlineSessionChecksSkipped", BridgeHooks.sessionCheckSkipped);
		if (lastError != null) {
			m.put("lastError", lastError);
			m.put("lastErrorAgoMs", System.currentTimeMillis() - lastErrorMs);
		}
		return m;
	}

	private static List<Map<String, Object>> players(Object psm) {
		List<Map<String, Object>> out = new ArrayList<>();
		try {
			Minecraft mc = Minecraft.getInstance();
			List<Map<String, Object>> r = mc.submit(() -> {
				List<Map<String, Object>> l = new ArrayList<>();
				if (mc.level == null || mc.player == null)
					return l;
				for (Player p : mc.level.players()) {
					if (p == mc.player)
						continue;
					Map<String, Object> e = new LinkedHashMap<>();
					e.put("name", p.getName().getString());
					e.put("uuid", p.getUUID().toString());
					e.put("distance", Math.round(p.distanceTo(mc.player) * 10) / 10.0);
					Object st = call(psm, "getState", p.getUUID());
					if (st == null) {
						e.put("voice", "no voice chat");
					} else {
						boolean disc = Boolean.TRUE.equals(call(st, "isDisconnected"));
						boolean dis = Boolean.TRUE.equals(call(st, "isDisabled"));
						e.put("voice", disc ? "disconnected" : dis ? "disabled" : "connected");
						Object g = call(st, "getGroup");
						if (g != null)
							e.put("group", g.toString());
					}
					l.add(e);
				}
				return l;
			}).get();
			out.addAll(r);
		} catch (Throwable t) {
			Map<String, Object> e = new LinkedHashMap<>();
			e.put("error", t.toString());
			out.add(e);
		}
		return out;
	}

	public static Map<String, Object> say(JsonObject b) throws InterruptedException {
		Map<String, Object> m = new LinkedHashMap<>();
		if (!present()) {
			m.put("present", false);
			m.put("error", "Simple Voice Chat is not installed in this game");
			return m;
		}
		double freq = b.has("frequency") ? b.get("frequency").getAsDouble() : 440;
		int ms = b.has("durationMs") ? b.get("durationMs").getAsInt() : 2000;
		double amp = b.has("amplitude") ? b.get("amplitude").getAsDouble() : 0.5;
		boolean whisper = b.has("whisper") && b.get("whisper").getAsBoolean();
		boolean wait = !b.has("wait") || b.get("wait").getAsBoolean();
		if (freq < 20 || freq > 20000)
			throw new IllegalArgumentException("frequency must be 20..20000 Hz");
		if (ms < 20 || ms > 60000)
			throw new IllegalArgumentException("durationMs must be 20..60000");
		Object client = client();
		Object conn = call(client, "getConnection");
		List<String> problems = new ArrayList<>();
		if (client == null)
			problems.add("voice chat is not running on this client (no world, or the server has no voice chat)");
		else if (conn == null || !Boolean.TRUE.equals(call(conn, "isInitialized")))
			problems.add("not linked to a voice server yet (see mc_voice_state link)");
		Object mt = call(client, "getMicThread");
		if (client != null && (mt == null || Boolean.TRUE.equals(call(mt, "isClosed"))))
			problems.add("the voice chat's microphone thread is not running");
		if (fakeMicsCreated.get() == 0)
			problems.add("the stand-in microphone was never asked for");
		Object psm = stateManager();
		if (Boolean.TRUE.equals(call(psm, "isDisabled")))
			problems.add("voice chat is disabled on this client (testMode is off?)");
		if (!problems.isEmpty()) {
			m.put("sent", false);
			m.put("problems", problems);
			return m;
		}
		int frames = (int) Math.ceil(ms / 20.0);
		int before = tonePacketsSent.get();
		sayFreq = freq;
		sayAmp = Math.max(0.01, Math.min(1.0, amp));
		sayWhisper = whisper;
		sayPhase = 0;
		sayFramesLeft = frames;
		m.put("frequency", freq);
		m.put("durationMs", frames * 20);
		m.put("whisper", whisper);
		m.put("frames", frames);
		if (!wait) {
			m.put("waiting", false);
			return m;
		}
		long deadline = System.currentTimeMillis() + frames * 20L + 3000;
		while ((sayFramesLeft > 0 || toneFrame) && System.currentTimeMillis() < deadline)
			Thread.sleep(10);
		Thread.sleep(100);
		int sent = tonePacketsSent.get() - before;
		m.put("packetsSent", sent);
		if (sayFramesLeft > 0) {
			m.put("warning", "the microphone thread did not take all frames in time (" + sayFramesLeft + " left)");
			sayFramesLeft = 0;
		}
		if (sent == 0)
			m.put("warning", "no packet left this client: check mc_voice_state");
		return m;
	}

	public static Map<String, Object> hear(JsonObject b) throws IOException {
		String action = b.has("action") ? b.get("action").getAsString() : "read";
		Map<String, Object> m = new LinkedHashMap<>();
		if (!present()) {
			m.put("present", false);
			m.put("error", "Simple Voice Chat is not installed in this game");
			return m;
		}
		switch (action) {
			case "start" -> {
				captures.clear();
				captureKeepWav = b.has("wavDir");
				if (b.has("play")) {
					silentBeforeCapture = silent;
					silent = !b.get("play").getAsBoolean();
				}
				captureStartMs = System.currentTimeMillis();
				captureStopMs = 0;
				capturing = true;
				syncOwnState();
				m.put("capturing", true);
				m.put("silent", silent);
				return m;
			}
			case "stop" -> {
				capturing = false;
				captureStopMs = System.currentTimeMillis();
				if (silentBeforeCapture != null) {
					silent = silentBeforeCapture;
					silentBeforeCapture = null;
				}
				Map<String, Object> r = report();
				if (b.has("wavDir"))
					r.put("wavFiles", writeWavs(Paths.get(b.get("wavDir").getAsString())));
				return r;
			}
			case "read" -> {
				return report();
			}
			default -> throw new IllegalArgumentException("action must be start, stop or read");
		}
	}

	private static Map<String, Object> report() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("capturing", capturing);
		long end = capturing || captureStopMs == 0 ? System.currentTimeMillis() : captureStopMs;
		m.put("captureMs", captureStartMs == 0 ? 0 : end - captureStartMs);
		m.put("silent", silent);
		Map<UUID, String> names = names();
		List<Map<String, Object>> sp = new ArrayList<>();
		for (Capture c : captures.values()) {
			synchronized (c) {
				Map<String, Object> e = new LinkedHashMap<>();
				UUID who = c.sender != null ? c.sender : c.id;
				e.put("uuid", who.toString());
				e.put("name", names.getOrDefault(who, names.get(c.id)));
				if (!c.id.equals(who))
					e.put("channel", c.id.toString());
				e.put("kinds", new LinkedHashMap<>(c.kinds));
				e.put("packets", c.packets);
				e.put("stopPackets", c.stopPackets);
				if (c.whisperPackets > 0)
					e.put("whisperPackets", c.whisperPackets);
				e.put("firstMs", c.firstMs);
				e.put("lastMs", c.lastMs);
				e.put("lengthMs", c.samples * 1000 / RATE);
				double rms = c.samples == 0 ? 0 : Math.sqrt(c.sumSq / c.samples) / 32768.0;
				e.put("rms", Math.round(rms * 10000) / 10000.0);
				e.put("peak", Math.round(c.peak / 32768.0 * 10000) / 10000.0);
				e.put("dominantHz", dominantHz(c.analysis, c.analysisLen));
				if (c.distance >= 0)
					e.put("distance", c.distance);
				e.put("arrived", c.arrived);
				e.put("arrivedStop", c.arrivedStop);
				e.put("played", c.played);
				e.put("notPlayed", Math.max(0, c.arrived - c.played));
				e.put("maxPlayedGapMs", c.maxPlayedGapMs);
				if (c.playedPositional > 0) {
					Map<String, Object> d = new LinkedHashMap<>();
					d.put("min", Math.round(c.distMin * 100) / 100.0);
					d.put("avg", Math.round(c.distSum / c.playedPositional * 100) / 100.0);
					d.put("max", Math.round(c.distMax * 100) / 100.0);
					e.put("speakerToCamera", d);
				}
				int last = -1;
				for (int i = BINS - 1; i >= 0; i--)
					if (c.arrivedBins[i] != 0 || c.playedBins[i] != 0) { last = i; break; }
				if (last >= 0) {
					StringBuilder a = new StringBuilder(), p = new StringBuilder();
					for (int i = 0; i <= last; i++) {
						if (i > 0) { a.append(' '); p.append(' '); }
						a.append(c.arrivedBins[i]);
						p.append(c.playedBins[i]);
					}
					e.put("arrivedPer100ms", a.toString());
					e.put("playedPer100ms", p.toString());
				}
				sp.add(e);
			}
		}
		m.put("speakers", sp);
		return m;
	}

	private static Map<UUID, String> names() {
		Map<UUID, String> out = new LinkedHashMap<>();
		try {
			Object psm = stateManager();
			Object states = call(psm, "getPlayerStates", true);
			if (states instanceof List<?> l)
				for (Object st : l) {
					Object u = call(st, "getUuid"), n = call(st, "getName");
					if (u instanceof UUID uu && n != null)
						out.put(uu, n.toString());
				}
			Minecraft mc = Minecraft.getInstance();
			out.putAll(mc.submit(() -> {
				Map<UUID, String> r = new LinkedHashMap<>();
				if (mc.level != null)
					for (Player p : mc.level.players())
						r.put(p.getUUID(), p.getName().getString());
				return r;
			}).get());
		} catch (Throwable ignored) {}
		return out;
	}

	private static List<String> writeWavs(Path dir) throws IOException {
		Files.createDirectories(dir);
		Map<UUID, String> names = names();
		List<String> files = new ArrayList<>();
		for (Capture c : captures.values()) {
			byte[] pcm;
			synchronized (c) {
				if (c.wav == null)
					continue;
				pcm = c.wav.toByteArray();
			}
			UUID who = c.sender != null ? c.sender : c.id;
			String name = names.getOrDefault(who, who.toString()).replaceAll("[^A-Za-z0-9_.-]", "_");
			Path p = dir.resolve(name + ".wav");
			ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
			h.put("RIFF".getBytes()).putInt(36 + pcm.length).put("WAVE".getBytes());
			h.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2)
					.putShort((short) 2).putShort((short) 16);
			h.put("data".getBytes()).putInt(pcm.length);
			byte[] all = new byte[44 + pcm.length];
			System.arraycopy(h.array(), 0, all, 0, 44);
			System.arraycopy(pcm, 0, all, 44, pcm.length);
			Files.write(p, all);
			files.add(p.toAbsolutePath().toString());
		}
		return files;
	}

	/** World unloaded: stop any tone and capture. */
	public static void reset() {
		sayFramesLeft = 0;
		toneFrame = false;
		capturing = false;
		if (silentBeforeCapture != null) {
			silent = silentBeforeCapture;
			silentBeforeCapture = null;
		}
	}
}
