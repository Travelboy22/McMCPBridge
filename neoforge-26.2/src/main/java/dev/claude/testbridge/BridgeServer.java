package dev.claude.testbridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Loader-independent HTTP server. Binds to 127.0.0.1 only and requires the bearer token that is written
 * to the state file (default: ~/.mc-testbridge.json). All game work is delegated to {@link BridgeOps}.
 */
public final class BridgeServer {
	public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
	private final BridgeOps ops;
	private final String token;
	private HttpServer server;
	private int port;

	public interface Handler {
		Object handle(JsonObject body, Map<String, String> query) throws Exception;
	}

	public BridgeServer(BridgeOps ops) {
		this.ops = ops;
		byte[] raw = new byte[24];
		new SecureRandom().nextBytes(raw);
		this.token = HexFormat.of().formatHex(raw);
	}

	public void start() throws IOException {
		int base = Integer.getInteger("testbridge.port", envInt("TESTBRIDGE_PORT", 25580));
		InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
		IOException last = null;
		for (int p = base; p < base + 20; p++) {
			try {
				server = HttpServer.create(new InetSocketAddress(loopback, p), 16);
				port = p;
				break;
			} catch (BindException e) {
				last = e;
			}
		}
		if (server == null)
			throw last != null ? last : new IOException("no free port");
		server.setExecutor(Executors.newFixedThreadPool(4, r -> {
			Thread t = new Thread(r, "testbridge-http");
			t.setDaemon(true);
			return t;
		}));
		route("/state", (b, q) -> ops.state());
		route("/screen", (b, q) -> ops.screen());
		route("/click", (b, q) -> ops.clickAny(b));
		route("/drag", (b, q) -> ops.drag(b));
		route("/scroll", (b, q) -> ops.scroll(b));
		route("/window", (b, q) -> ops.window(b));
		route("/attack", (b, q) -> ops.attack(b));
		route("/grab", (b, q) -> ops.grab(b));
		route("/hover", (b, q) -> ops.hover(b));
		route("/connect", (b, q) -> ops.connect(b));
		route("/waitticks", (b, q) -> ops.waitTicks(b));
		route("/key", (b, q) -> ops.key(b));
		route("/type", (b, q) -> ops.type(b));
		route("/slot", (b, q) -> ops.slot(b));
		route("/close", (b, q) -> ops.closeScreen());
		route("/worlds", (b, q) -> ops.worlds());
		route("/world/create", (b, q) -> ops.createWorld(b));
		route("/world/open", (b, q) -> ops.openWorld(b));
		route("/world/leave", (b, q) -> ops.leaveWorld());
		route("/command", (b, q) -> ops.command(b));
		route("/chat", (b, q) -> ops.chat(q));
		route("/use", (b, q) -> ops.useOnBlock(b));
		route("/look", (b, q) -> ops.look(b));
		route("/hold", (b, q) -> ops.hold(b));
		route("/useitem", (b, q) -> ops.useItem(b));
		route("/block", (b, q) -> ops.block(b));
		route("/voice/state", (b, q) -> VoiceBridge.state(b));
		route("/voice/say", (b, q) -> VoiceBridge.say(b));
		route("/voice/hear", (b, q) -> VoiceBridge.hear(b));
		server.createContext("/screenshot", this::screenshot);
		server.start();
		writeStateFile();
		TestBridgeLog.info("Test bridge listening on http://127.0.0.1:" + port);
	}

	private void route(String path, Handler h) {
		server.createContext(path, ex -> {
			try {
				if (!authorized(ex))
					return;
				JsonObject body = readBody(ex);
				Object result = h.handle(body, query(ex));
				sendJson(ex, 200, result);
			} catch (Throwable t) {
				Throwable c = t.getCause() != null && t instanceof java.util.concurrent.ExecutionException ? t.getCause() : t;
				Map<String, Object> err = new LinkedHashMap<>();
				err.put("error", c.getClass().getSimpleName() + ": " + c.getMessage());
				sendJson(ex, 500, err);
			} finally {
				ex.close();
			}
		});
	}

	private void screenshot(HttpExchange ex) throws IOException {
		try {
			if (!authorized(ex))
				return;
			Map<String, String> q = query(ex);
			int maxWidth = Integer.parseInt(q.getOrDefault("maxWidth", "960"));
			int width = Integer.parseInt(q.getOrDefault("width", "0"));
			byte[] png = ops.screenshotPng(maxWidth, width);
			ex.getResponseHeaders().add("Content-Type", "image/png");
			ex.sendResponseHeaders(200, png.length);
			try (OutputStream os = ex.getResponseBody()) {
				os.write(png);
			}
		} catch (Throwable t) {
			Map<String, Object> err = new LinkedHashMap<>();
			err.put("error", t.toString());
			sendJson(ex, 500, err);
		} finally {
			ex.close();
		}
	}

	private boolean authorized(HttpExchange ex) throws IOException {
		String auth = ex.getRequestHeaders().getFirst("Authorization");
		String expected = "Bearer " + token;
		if (auth == null || !MessageDigest.isEqual(auth.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
			Map<String, Object> err = new LinkedHashMap<>();
			err.put("error", "unauthorized");
			sendJson(ex, 401, err);
			ex.close();
			return false;
		}
		return true;
	}

	private static JsonObject readBody(HttpExchange ex) throws IOException {
		try (InputStream in = ex.getRequestBody()) {
			String s = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
			if (s.isEmpty())
				return new JsonObject();
			return JsonParser.parseString(s).getAsJsonObject();
		}
	}

	private static Map<String, String> query(HttpExchange ex) {
		Map<String, String> m = new LinkedHashMap<>();
		String q = ex.getRequestURI().getRawQuery();
		if (q == null)
			return m;
		for (String part : q.split("&")) {
			int i = part.indexOf('=');
			if (i > 0)
				m.put(java.net.URLDecoder.decode(part.substring(0, i), StandardCharsets.UTF_8), java.net.URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8));
		}
		return m;
	}

	private static void sendJson(HttpExchange ex, int code, Object o) throws IOException {
		byte[] bytes = GSON.toJson(o).getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
		ex.sendResponseHeaders(code, bytes.length);
		try (OutputStream os = ex.getResponseBody()) {
			os.write(bytes);
		}
	}

	private void writeStateFile() throws IOException {
		String custom = System.getProperty("testbridge.stateFile", System.getenv("TESTBRIDGE_STATE_FILE"));
		Path file = custom != null ? Paths.get(custom) : Paths.get(System.getProperty("user.home"), ".mc-testbridge.json");
		Map<String, Object> st = new LinkedHashMap<>();
		st.put("url", "http://127.0.0.1:" + port);
		st.put("token", token);
		st.put("pid", ProcessHandle.current().pid());
		st.put("minecraft", ops.minecraftVersion());
		st.put("loader", ops.loaderName());
		st.put("gameDir", ops.gameDir());
		Files.writeString(file, GSON.toJson(st), StandardCharsets.UTF_8);
		file.toFile().deleteOnExit();
	}

	private static int envInt(String name, int def) {
		try {
			String v = System.getenv(name);
			return v == null ? def : Integer.parseInt(v);
		} catch (NumberFormatException e) {
			return def;
		}
	}
}
