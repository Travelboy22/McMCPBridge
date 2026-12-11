#!/usr/bin/env python3
"""Minecraft test-bridge MCP server (stdio, no third-party dependencies).

Talks to the "Claude Test Bridge" client mod, which serves a token-protected HTTP API on 127.0.0.1 and writes
its address + token to ~/.mc-testbridge.json (override with TESTBRIDGE_STATE_FILE).

It can also launch a dev client for one of the Gradle projects in the modding folder (runClient), after
copying the matching bridge jar into that project's run/mods folder.
"""
import base64
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(os.environ.get("MODDING_ROOT", Path(__file__).resolve().parents[3]))
TOOLS = ROOT / "tools"
BRIDGE_DIST = TOOLS / "testbridge" / "dist"
# Each MCP server process (one per Claude session) gets its own state file and only talks to the client it
# launched, so two sessions can never take over each other's game. TESTBRIDGE_STATE_FILE overrides it.
STATE_DIR = Path.home() / ".mc-testbridge"
STATE_FILE = Path(os.environ.get("TESTBRIDGE_STATE_FILE") or (STATE_DIR / ("mcp-%d.json" % os.getpid())))
JDK21 = next(iter(sorted(TOOLS.glob("jdk-21*"))), None)
PROTOCOL = "2025-06-18"

# Bridge jars to drop into run/mods for dev clients, by (loader, minecraft version).
BRIDGE_JARS = {
    ("neoforge", "1.21.1"): "testbridge-neoforge-1.21.1.jar",
    ("forge", "1.20.1"): "testbridge-forge-1.20.1-dev.jar",
}

_launched = {}  # project -> Popen


def log(*a):
    print(*a, file=sys.stderr, flush=True)


# ------------------------------------------------------------------ bridge HTTP

def bridge_info():
    if not STATE_FILE.exists():
        raise RuntimeError("This session has no running test bridge. Start a client with mc_launch, or join one that "
                           "is already running with mc_attach.")
    return json.loads(STATE_FILE.read_text(encoding="utf-8"))


def call(path, body=None, query=None, raw=False, timeout=40):
    info = bridge_info()
    url = info["url"] + path
    if query:
        url += "?" + "&".join("%s=%s" % (k, urllib.request.quote(str(v))) for k, v in query.items())
    data = json.dumps(body or {}).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data is not None else "GET",
                                 headers={"Authorization": "Bearer " + info["token"], "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            payload = r.read()
    except urllib.error.HTTPError as e:
        payload = e.read()
        if e.code == 404:
            raise RuntimeError("The running client's bridge jar has no %s endpoint (it is older than this MCP server). "
                               "Restart the client with mc_launch, which installs the current jar from %s." % (path, BRIDGE_DIST))
        try:
            raise RuntimeError(json.loads(payload).get("error", payload.decode(errors="replace")))
        except ValueError:
            raise RuntimeError(payload.decode(errors="replace"))
    except urllib.error.URLError as e:
        raise RuntimeError("Bridge not reachable at %s (%s). Is the client running?" % (info["url"], e.reason))
    return payload if raw else json.loads(payload)


def bridge_alive():
    try:
        call("/state", timeout=3)
        return True
    except Exception:
        return False


# ------------------------------------------------------------------ launch / stop

def project_loader(pdir: Path):
    text = (pdir / "build.gradle").read_text(encoding="utf-8", errors="replace")
    loader = "forge" if "moddev.legacyforge" in text else "neoforge"
    return loader, pdir.name


def tool_launch(args):
    project = args["project"].replace("\\", "/").strip("/")
    pdir = (ROOT / project).resolve()
    if not (pdir / "gradlew.bat").exists():
        raise RuntimeError("%s is not a Gradle project folder under %s" % (project, ROOT))
    loader, version = project_loader(pdir)
    jar = BRIDGE_JARS.get((loader, version))
    if not jar or not (BRIDGE_DIST / jar).exists():
        raise RuntimeError("No bridge jar for %s %s in %s" % (loader, version, BRIDGE_DIST))
    mods = pdir / "run" / "mods"
    mods.mkdir(parents=True, exist_ok=True)
    for old in mods.glob("testbridge-*.jar"):
        old.unlink()
    (mods / jar).write_bytes((BRIDGE_DIST / jar).read_bytes())
    if bridge_alive():
        raise RuntimeError("A bridge client is already running (%s). Call mc_stop first." % bridge_info().get("gameDir"))
    if STATE_FILE.exists():
        STATE_FILE.unlink()
    env = dict(os.environ)
    if JDK21:
        env["JAVA_HOME"] = str(JDK21)
    STATE_DIR.mkdir(exist_ok=True)
    env["TESTBRIDGE_STATE_FILE"] = str(STATE_FILE)  # the game writes its address here, not to the shared file
    logf = open(pdir / "mcp-client.log", "w", encoding="utf-8", errors="replace")
    p = subprocess.Popen([str(pdir / "gradlew.bat"), "runClient", "--console=plain"], cwd=str(pdir), env=env,
                         stdout=logf, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                         creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    _launched[project] = p
    deadline = time.time() + float(args.get("timeout", 420))
    while time.time() < deadline:
        time.sleep(3)
        if p.poll() is not None:
            tail = (pdir / "mcp-client.log").read_text(encoding="utf-8", errors="replace")[-3000:]
            raise RuntimeError("runClient exited with code %s before the bridge started.\n%s" % (p.returncode, tail))
        if STATE_FILE.exists() and bridge_alive():
            st = call("/state")
            if st.get("loading"):
                continue
            return {"launched": project, "loader": loader, "minecraft": version, "state": st,
                    "log": str(pdir / "mcp-client.log")}
    raise RuntimeError("Timed out waiting for the client to start (see %s)" % (pdir / "mcp-client.log"))


def _alive(pid):
    out = subprocess.run(["tasklist", "/FI", "PID eq %d" % int(pid), "/NH"], capture_output=True, text=True).stdout
    return str(pid) in out


def tool_attach(args):
    """Join a bridge client that is already running (one another tool or session started). Explicit on purpose."""
    cands = []
    for f in list(STATE_DIR.glob("*.json")) + [Path.home() / ".mc-testbridge.json"]:
        try:
            info = json.loads(f.read_text(encoding="utf-8"))
        except Exception:
            continue
        if info.get("pid") and _alive(info["pid"]) and f != STATE_FILE:
            cands.append((f, info))
    want = args.get("pid")
    proj = (args.get("project") or "").replace("/", "\\").lower()
    match = [c for c in cands if (not want or c[1].get("pid") == int(want)) and (not proj or proj in str(c[1].get("gameDir", "")).lower())]
    if not match:
        return {"attached": False, "running": [{"pid": i.get("pid"), "gameDir": i.get("gameDir"), "minecraft": i.get("minecraft"),
                                                  "loader": i.get("loader")} for _, i in cands]}
    if len(match) > 1:
        return {"attached": False, "note": "several clients match; pass pid", "running": [m[1] for m in match]}
    STATE_DIR.mkdir(exist_ok=True)
    STATE_FILE.write_text(json.dumps(match[0][1]), encoding="utf-8")
    return {"attached": True, "pid": match[0][1].get("pid"), "gameDir": match[0][1].get("gameDir"),
            "note": "mc_stop would now close this client; leave it to whoever started it unless asked"}


def tool_stop(args):
    stopped = []
    if STATE_FILE.exists():
        try:
            pid = bridge_info().get("pid")
            if pid:
                subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"], capture_output=True)
                stopped.append(pid)
        except Exception as e:
            log("stop:", e)
        try:
            STATE_FILE.unlink()
        except OSError:
            pass
    for proj, p in list(_launched.items()):
        if p.poll() is None:
            subprocess.run(["taskkill", "/PID", str(p.pid), "/T", "/F"], capture_output=True)
        _launched.pop(proj, None)
    return {"stopped": stopped}


def wait_for(args):
    timeout = float(args.get("timeout", 60))
    want_world = args.get("inWorld")
    screen = args.get("screenContains")
    deadline = time.time() + timeout
    st = None
    while time.time() < deadline:
        try:
            st = call("/state", timeout=5)
            good = True
            if want_world is not None and bool(st.get("inWorld")) != bool(want_world):
                good = False
            if want_world and st.get("screen") and "ReceivingLevel" in str(st.get("screen")):
                good = False
            if screen is not None:
                s = (st.get("screen") or "") + " " + (st.get("screenTitle") or "")
                if screen == "" and st.get("screen") is not None:
                    good = False
                elif screen and screen.lower() not in s.lower():
                    good = False
            if good:
                return {"matched": True, "state": st}
        except Exception:
            pass
        time.sleep(1)
    return {"matched": False, "state": st}


def recent_errors(limit=12):
    """ERROR/exception lines from the running client's latest.log (helps when a world fails to load)."""
    try:
        logf = Path(bridge_info()["gameDir"]) / "logs" / "latest.log"
        lines = logf.read_text(encoding="utf-8", errors="replace").splitlines()
    except Exception:
        return []
    keep = [l for l in lines if ("/ERROR]" in l or "Exception" in l or l.startswith("Caused by")) and "Realms" not in l]
    return keep[-limit:]


def world_wait(started):
    w = wait_for({"inWorld": True, "timeout": 120})
    out = {"start": started, "wait": w}
    if not w.get("matched"):
        out["errors"] = recent_errors()
    return out


def hold_timeout(args):
    return 40 + max(0, int(args.get("holdTicks", 0) or 0)) * 0.2


def chat_seq():
    try:
        return call("/chat", query={"since": 1 << 62}, timeout=5).get("lastSeq")
    except Exception:
        return None


def with_chat(fn, wait_ms=250):
    """Wraps an action so its result also carries the chat lines and action-bar text that appeared meanwhile."""
    def run(args):
        seq = chat_seq()
        res = fn(args)
        if seq is not None and isinstance(res, dict):
            time.sleep(max(0, float(args.get("chatWaitMs", wait_ms))) / 1000.0)
            try:
                msgs = call("/chat", query={"since": seq}, timeout=5).get("messages", [])
                res["chat"] = [m.get("text") for m in msgs if not m.get("overlay")]
                res["actionBar"] = [m.get("text") for m in msgs if m.get("overlay")]
            except Exception as e:
                res["chatError"] = str(e)
        return res
    return run


def tool_use_block(args):
    if args.get("teleport", True):
        x, y, z = args["x"], args["y"], args["z"]
        call("/command", {"command": "tp @s %s %s %s" % (x + 0.5, y + 1, z + 2.5), "waitMs": 300})
        time.sleep(0.3)
    res = call("/use", {k: args[k] for k in ("x", "y", "z", "face", "hand", "holdTicks") if k in args}, timeout=hold_timeout(args))
    time.sleep(float(args.get("settleSeconds", 0.6)))
    res["screenAfter"] = call("/state").get("screen")
    return res


def tool_key(args):
    """mc_key; with raw + screenshotAfterTicks: press, wait, screenshot while held, wait the rest, release."""
    n = args.get("screenshotAfterTicks")
    if not (args.get("raw") and n is not None and "down" not in args):
        return call("/key", args, timeout=hold_timeout(args))
    base = {k: args[k] for k in ("key", "modifiers") if k in args}
    base["raw"] = True
    pressed = call("/key", dict(base, down=True))
    try:
        call("/waitticks", {"ticks": int(n)}, timeout=40 + int(n) * 0.2)
        shot = screenshot_content({k: args[k] for k in ("maxWidth", "width", "path") if k in args})
        rest = int(args.get("holdTicks", 0) or 0) - int(n)
        if rest > 0:
            call("/waitticks", {"ticks": rest}, timeout=40 + rest * 0.2)
    finally:
        released = call("/key", dict(base, down=False))
    return {"ok": True, "mode": "raw", "pressed": pressed.get("changed"), "released": released.get("changed"),
            "screenshotAfterTicks": int(n), "_content": shot}


def tool_hold(args):
    if args.get("raw"):
        return call("/key", {"key": args["key"], "raw": True, "down": args.get("down", True)})
    return call("/hold", args)


def tool_attack(args, mine):
    a = dict(args)
    if mine:
        a.setdefault("untilBroken", True)
        a.setdefault("holdTicks", 600)
    if a.get("teleport") and all(k in a for k in ("x", "y", "z")):
        call("/command", {"command": "tp @s %s %s %s" % (a["x"] + 0.5, a["y"] + 1, a["z"] + 2.5), "waitMs": 300})
        time.sleep(0.3)
    return call("/attack", {k: a[k] for k in ("x", "y", "z", "face", "entity", "holdTicks", "untilBroken") if k in a},
                timeout=hold_timeout(a))


def screenshot_content(args):
    query = {"maxWidth": int(args.get("maxWidth", 960))}
    if args.get("width"):
        query["width"] = int(args["width"])
    png = call("/screenshot", query=query, raw=True)
    content = [{"type": "image", "data": base64.b64encode(png).decode(), "mimeType": "image/png"}]
    if args.get("path"):
        out = Path(os.path.expandvars(os.path.expanduser(str(args["path"]))))
        if not out.suffix:
            out = out.with_suffix(".png")
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_bytes(png)
        content.append({"type": "text", "text": json.dumps({"saved": str(out.resolve()), "bytes": len(png)})})
    return content


# ------------------------------------------------------------------ tool table

def S(props=None, required=None):
    return {"type": "object", "properties": props or {}, "required": required or []}


NUM = {"type": "number"}
INT = {"type": "integer"}
STR = {"type": "string"}
BOOL = {"type": "boolean"}

TOOLS = [
    ("mc_launch", "Start a dev Minecraft client (gradlew runClient) for a project folder such as 'beegenerator/1.21.1', with the test bridge installed, and wait until it is controllable.",
     S({"project": STR, "timeout": NUM}, ["project"]), tool_launch),
    ("mc_stop", "Stop the Minecraft client this session launched (never another session's).", S(), tool_stop),
    ("mc_attach", "Join a bridge client that is already running (started by another tool or session): lists them, or attaches by pid or project. Use only when asked; the client belongs to whoever started it.",
     S({"pid": INT, "project": STR}), tool_attach),
    ("mc_state", "Current client state: open screen, in-world flag, player position/rotation/dimension/game mode, held item, block under crosshair, "
     "userPlaying (a human has the mouse), fps, frameTimeMs (average over the last 60 frames), lastFrameTimeMs, and window (width/height, framebuffer size, GUI scale and size, fullscreen, minimized, maximized).",
     S(), lambda a: call("/state")),
    ("mc_screenshot", "Screenshot of the game window as a PNG image. maxWidth (default 960) only shrinks; width scales to exactly that width (up or down). "
     "path also saves the PNG to that file (folders are created, .png added if there is no extension); the image is still returned.",
     S({"maxWidth": INT, "width": INT, "path": STR}), None),
    ("mc_window", "Resize the game window (width, height in window pixels) and/or switch fullscreen on or off (like F11; options.txt is not changed). "
     "A minimized window is restored first (restore=false to skip). Returns the window info before and after.",
     S({"width": INT, "height": INT, "fullscreen": BOOL, "restore": BOOL}), lambda a: call("/window", a)),
    ("mc_screen", "Describe the open screen: widgets (index, text, position, active) and, for container screens, every slot with its item and screen position.",
     S(), lambda a: call("/screen")),
    ("mc_click", "Click on the open screen: a widget by visible text (exact, then substring match) or by widget index from mc_screen, or at GUI coordinates x,y. "
     "Clicks at x,y are real mouse events: the cursor moves there, frames render (so hover states update), then the press and release go through the game's own "
     "mouse callback (mouseClicked + mouseReleased, mod screen events, carried item kept), as a human click does. This works on custom screens such as FTB Quests "
     "and modded grids. Text/index clicks call the widget directly as before; real=true makes them real too, real=false makes x,y clicks direct. "
     "button: 0 left, 1 right, 2 middle; modifiers: GLFW bits (1 shift, 2 ctrl, 4 alt), held as keys during a real click (so modifiers=1 is a real shift-click). Returns screen and carried item before/after, plus chat and actionBar lines that appeared.",
     S({"text": STR, "index": INT, "x": NUM, "y": NUM, "button": INT, "modifiers": INT, "real": BOOL, "chatWaitMs": INT}), with_chat(lambda a: call("/click", a))),
    ("mc_drag", "Drag with a mouse button held on the open screen, with real mouse events: press at x1,y1, move in 'steps' steps (default 8, one frame each), release at x2,y2. "
     "Or give points=[[x,y],...] for a path. GUI coordinates, like mc_click.",
     S({"x1": NUM, "y1": NUM, "x2": NUM, "y2": NUM, "steps": INT, "points": {"type": "array", "items": {"type": "array", "items": NUM}},
        "button": INT, "modifiers": INT}), with_chat(lambda a: call("/drag", a))),
    ("mc_scroll", "Turn the mouse wheel at GUI point x,y through the game's own scroll callback (the screen's mouseScrolled), e.g. to zoom the FTB quest book or scroll a list. "
     "amount: wheel clicks, positive = up/away (default 1); amountX for horizontal. Without x,y it scrolls where the cursor is; with no screen open it changes the hotbar slot. "
     "modifiers (1 shift, 2 ctrl, 4 alt) are held during the scroll, e.g. ctrl+wheel.",
     S({"x": NUM, "y": NUM, "amount": NUM, "amountX": NUM, "modifiers": INT}), lambda a: call("/scroll", a)),
    ("mc_key", "Press a key: names like escape, enter, tab, e, f3, 1-9, shift, ctrl, alt, or a GLFW key code. Goes to the open screen, or to key bindings when in-game. "
     "raw=true sends it through the game's real GLFW key callback (KeyboardHandler.keyPress, press then release) and makes the key read as held for code that polls "
     "the raw key state, so F3, F2 (screenshot), F3 combos written 'f3+b' / 'f3+g', and mod keys such as GenViewer's J work. In raw mode 'a+b+c' presses in order and "
     "releases in reverse; holdTicks keeps them down that many client ticks. Raw keys don't type characters into text fields (use mc_type). "
     "raw + down=true presses and returns at once, leaving the keys held (they read as held everywhere, e.g. Shift for 'hold Shift' tooltips) while "
     "other calls (mc_screenshot, mc_state, mc_hover, mc_click) run; raw + down=false releases them (key 'all' releases every held key). Held keys are "
     "listed in mc_state rawKeysHeld and released automatically when the world unloads. raw + screenshotAfterTicks=N (no down) presses, takes a "
     "screenshot after N ticks (maxWidth/width/path as mc_screenshot), waits out holdTicks, then releases. Returns chat and actionBar lines that appeared.",
     S({"key": STR, "modifiers": INT, "raw": BOOL, "down": BOOL, "holdTicks": INT, "screenshotAfterTicks": INT, "maxWidth": INT, "width": INT, "path": STR,
        "chatWaitMs": INT}, ["key"]), with_chat(tool_key)),
    ("mc_hover", "Hover the cursor over a slot (index from mc_screen) or GUI point x,y on the open screen, let frames render, and return the tooltip drawn "
     "there as text lines (non-text parts such as images show as [ClassName]), plus the hovered slot's item. Hold Shift first with "
     "mc_key {key:'shift', raw:true, down:true} to read 'hold Shift' tooltips; the cursor stays there, so a following mc_screenshot shows the tooltip.",
     S({"slot": INT, "x": NUM, "y": NUM, "waitFrames": INT}), lambda a: call("/hover", a)),
    ("mc_type", "Type text into the focused text field of the open screen.", S({"text": STR}, ["text"]), lambda a: call("/type", a)),
    ("mc_slot", "Click a slot of the open container screen by slot index (from mc_screen). type: PICKUP (default), QUICK_MOVE (shift-click), THROW, SWAP, CLONE.",
     S({"slot": INT, "button": INT, "type": STR}, ["slot"]), with_chat(lambda a: call("/slot", a), 150)),
    ("mc_close_screen", "Close the open screen/container.", S(), lambda a: call("/close", {})),
    ("mc_worlds", "List singleplayer worlds.", S(), lambda a: call("/worlds")),
    ("mc_create_world", "Create and join a new singleplayer world (default: flat, creative, cheats on, peaceful). Waits until the player is in the world. "
     "preset picks the world type by id (e.g. 'tfc:overworld', 'minecraft:large_biomes'); preset='default' or flat=false uses whatever the "
     "Create World screen would pick, so modpack defaults such as TFC's apply.",
     S({"name": STR, "flat": BOOL, "preset": STR, "gameMode": STR, "seed": INT}),
     lambda a: world_wait(call("/world/create", a, timeout=180))),
    ("mc_open_world", "Join an existing singleplayer world by folder id (from mc_worlds). Waits until in the world.",
     S({"id": STR}, ["id"]), lambda a: world_wait(call("/world/open", a))),
    ("mc_leave_world", "Save and quit to the title screen.", S(), lambda a: {"leave": call("/world/leave", {}), "wait": wait_for({"inWorld": False, "timeout": 60})}),
    ("mc_command", "Run a chat command as the player (leading slash optional), e.g. 'tp @s 0 -60 0' or 'setblock 0 -60 3 beegenerator:beepower'. Returns chat output that followed.",
     S({"command": STR, "waitMs": INT}, ["command"]), lambda a: call("/command", a)),
    ("mc_chat", "Recent chat/system messages after sequence number 'since'.", S({"since": INT}), lambda a: call("/chat", query={"since": a.get("since", 0)})),
    ("mc_use_block", "Right-click a block at x,y,z (like using it to open its GUI). By default teleports the player next to it first (to x+0.5, y+1, z+2.5). "
     "With teleport=false the player stays put; note that a player held sneaking (mc_hold sneak) falls unless standing on a block. "
     "holdTicks keeps the use key held that many client ticks with the normal use-item logic running, then releases it, as a player holding right-click does "
     "(TFC firestarter ~75: it lights at 72, eating 32+, drawing a bow 20, charging items); while holding, a block that doesn't take the click passes it to the held item. "
     "Returns the screen that opened, the hold outcome, and chat and actionBar lines that appeared (e.g. TFC 'Found traces of...').",
     S({"x": INT, "y": INT, "z": INT, "face": STR, "hand": STR, "teleport": BOOL, "settleSeconds": NUM, "holdTicks": INT, "chatWaitMs": INT}, ["x", "y", "z"]),
     with_chat(tool_use_block, 0)),
    ("mc_mine", "Mine a block in survival like a player holding left-click: looks at x,y,z (optionally a face), presses attack and keeps the vanilla mining logic "
     "running each tick until the block breaks or holdTicks (default 600) runs out. Without x,y,z it mines whatever is under the crosshair. teleport=true first moves "
     "the player to x+0.5, y+1, z+2.5 (default: stay put; reach is about 4.5 blocks). Returns ticksHeld, broken, blockBefore/blockAfter, maxDestroyProgress (0-1), "
     "swings, the item before/after (durability shows in its name only), and chat and actionBar lines.",
     S({"x": INT, "y": INT, "z": INT, "face": STR, "holdTicks": INT, "teleport": BOOL, "chatWaitMs": INT}),
     with_chat(lambda a: tool_attack(a, True), 300)),
    ("mc_attack", "Left-click like a player: press attack (hit an entity, or start mining a block) and hold it for holdTicks client ticks (default 1, a single click). "
     "Aim with entity (type id such as 'minecraft:zombie' or 'zombie'; the nearest living one within 6 blocks, followed while held) or x,y,z, else whatever is under "
     "the crosshair. Holding doesn't repeat hits on entities (a player has to click again): call it again after the attack cooldown. Returns entitiesHit with health "
     "before/after and alive, plus the block fields of mc_mine when aiming at a block.",
     S({"entity": STR, "x": INT, "y": INT, "z": INT, "face": STR, "holdTicks": INT, "chatWaitMs": INT}),
     with_chat(lambda a: tool_attack(a, False), 300)),
    ("mc_grab", "Let a human play in this bridge client: grab=true (default) lets the game capture the mouse (only while its window has focus and no screen is open), "
     "grab=false hands it back. A real click into the focused game window does the same as grab=true, and alt-tabbing away releases it; the bridge never grabs on its own.",
     S({"grab": BOOL}), lambda a: call("/grab", a)),
    ("mc_look", "Turn the player: either yaw+pitch, or look at a point x,y,z.", S({"yaw": NUM, "pitch": NUM, "x": NUM, "y": NUM, "z": NUM}), lambda a: call("/look", a)),
    ("mc_hold", "Hold (down=true, default) or release (down=false) a player key: sneak, sprint, jump, forward, back, left, right, use, attack. Held keys act like a real player holding them (e.g. sneak + mc_use_block = sneak-right-click). "
     "Holding attack presses left-click once (hit or start mining) and keeps mining whatever is under the crosshair until released; mc_mine and mc_attack do the same with a result. "
     "raw=true instead holds any keyboard key through the real key path (shift, ctrl, alt, f3, a letter...), like mc_key raw with down; note that 'shift' without raw is the sneak key binding.",
     S({"key": STR, "down": BOOL, "raw": BOOL}, ["key"]), with_chat(tool_hold, 100)),
    ("mc_use_item", "Use the held item in the air (right-click without a target block). hand: main (default) or off. "
     "holdTicks keeps the use key held that many client ticks, then releases (eat: 32+, bow: 20 for full draw, TFC firestarter: ~75 while looking at the block). "
     "Returns the hold outcome and chat and actionBar lines that appeared.",
     S({"hand": STR, "holdTicks": INT, "chatWaitMs": INT}), with_chat(lambda a: call("/useitem", a, timeout=hold_timeout(a)), 300)),
    ("mc_block", "Read the block state and block entity data at x,y,z (client-side view).", S({"x": INT, "y": INT, "z": INT}, ["x", "y", "z"]), lambda a: call("/block", a)),
    ("mc_wait", "Wait until a condition holds: inWorld true/false and/or the open screen's class or title contains screenContains ('' = no screen).",
     S({"inWorld": BOOL, "screenContains": STR, "timeout": NUM}), wait_for),
]
TOOL_MAP = {t[0]: t for t in TOOLS}


def handle(msg):
    method = msg.get("method")
    mid = msg.get("id")
    if method == "initialize":
        return {"protocolVersion": msg.get("params", {}).get("protocolVersion", PROTOCOL),
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "minecraft-testbridge", "version": "0.2.0"}}
    if method == "ping":
        return {}
    if method == "tools/list":
        return {"tools": [{"name": n, "description": d, "inputSchema": s} for n, d, s, _ in TOOLS]}
    if method == "tools/call":
        params = msg.get("params", {})
        name = params.get("name")
        args = params.get("arguments") or {}
        if name not in TOOL_MAP:
            return {"content": [{"type": "text", "text": "Unknown tool " + str(name)}], "isError": True}
        try:
            if name == "mc_screenshot":
                return {"content": screenshot_content(args)}
            result = TOOL_MAP[name][3](args)
            extra = result.pop("_content", []) if isinstance(result, dict) else []
            return {"content": [{"type": "text", "text": json.dumps(result, indent=1)}] + extra}
        except Exception as e:
            return {"content": [{"type": "text", "text": "Error: %s" % e}], "isError": True}
    if mid is None:
        return None  # notification
    raise KeyError(method)


def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            continue
        mid = msg.get("id")
        try:
            result = handle(msg)
            if mid is None:
                continue
            out = {"jsonrpc": "2.0", "id": mid, "result": result}
        except KeyError as e:
            out = {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": "Method not found: %s" % e}}
        except Exception as e:
            out = {"jsonrpc": "2.0", "id": mid, "error": {"code": -32603, "message": str(e)}}
        sys.stdout.write(json.dumps(out) + "\n")
        sys.stdout.flush()


if __name__ == "__main__":
    main()
