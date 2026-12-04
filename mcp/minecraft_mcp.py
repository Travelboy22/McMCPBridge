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


def tool_use_block(args):
    if args.get("teleport", True):
        x, y, z = args["x"], args["y"], args["z"]
        call("/command", {"command": "tp @s %s %s %s" % (x + 0.5, y + 1, z + 2.5), "waitMs": 300})
        time.sleep(0.3)
    res = call("/use", {k: args[k] for k in ("x", "y", "z", "face", "hand") if k in args})
    time.sleep(float(args.get("settleSeconds", 0.6)))
    res["screenAfter"] = call("/state").get("screen")
    return res


def screenshot_content(args):
    png = call("/screenshot", query={"maxWidth": int(args.get("maxWidth", 960))}, raw=True)
    return [{"type": "image", "data": base64.b64encode(png).decode(), "mimeType": "image/png"}]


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
    ("mc_state", "Current client state: open screen, in-world flag, player position/rotation/dimension/game mode, held item, block under crosshair.",
     S(), lambda a: call("/state")),
    ("mc_screenshot", "Screenshot of the game window as a PNG image.", S({"maxWidth": INT}), None),
    ("mc_screen", "Describe the open screen: widgets (index, text, position, active) and, for container screens, every slot with its item and screen position.",
     S(), lambda a: call("/screen")),
    ("mc_click", "Click a widget on the open screen by visible text (exact, then substring match), by widget index from mc_screen, or at GUI coordinates x,y.",
     S({"text": STR, "index": INT, "x": NUM, "y": NUM, "button": INT}), lambda a: call("/click", a)),
    ("mc_key", "Press a key: names like escape, enter, tab, e, f3, 1-9, or a GLFW key code. Goes to the open screen, or to key bindings when in-game.",
     S({"key": STR, "modifiers": INT}, ["key"]), lambda a: call("/key", a)),
    ("mc_type", "Type text into the focused text field of the open screen.", S({"text": STR}, ["text"]), lambda a: call("/type", a)),
    ("mc_slot", "Click a slot of the open container screen by slot index (from mc_screen). type: PICKUP (default), QUICK_MOVE (shift-click), THROW, SWAP, CLONE.",
     S({"slot": INT, "button": INT, "type": STR}, ["slot"]), lambda a: call("/slot", a)),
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
    ("mc_use_block", "Right-click a block at x,y,z (like using it to open its GUI). By default teleports the player next to it first. Returns the screen that opened.",
     S({"x": INT, "y": INT, "z": INT, "face": STR, "hand": STR, "teleport": BOOL, "settleSeconds": NUM}, ["x", "y", "z"]), tool_use_block),
    ("mc_look", "Turn the player: either yaw+pitch, or look at a point x,y,z.", S({"yaw": NUM, "pitch": NUM, "x": NUM, "y": NUM, "z": NUM}), lambda a: call("/look", a)),
    ("mc_hold", "Hold (down=true, default) or release (down=false) a player key: sneak, sprint, jump, forward, back, left, right, use, attack. Held keys act like a real player holding them (e.g. sneak + mc_use_block = sneak-right-click).",
     S({"key": STR, "down": BOOL}, ["key"]), lambda a: call("/hold", a)),
    ("mc_use_item", "Use the held item in the air (right-click without a target block). hand: main (default) or off.", S({"hand": STR}), lambda a: call("/useitem", a)),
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
                "serverInfo": {"name": "minecraft-testbridge", "version": "0.1.0"}}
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
            return {"content": [{"type": "text", "text": json.dumps(result, indent=1)}]}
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
