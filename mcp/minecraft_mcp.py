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
import re
import secrets
import socket
import struct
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
    ("neoforge", "26.1.2"): "testbridge-neoforge-26.1.2.jar",
    ("neoforge", "26.2"): "testbridge-neoforge-26.2.jar",
    ("forge", "1.20.1"): "testbridge-forge-1.20.1-dev.jar",
}

_launched = {}  # project -> Popen
# Named clients this session launched (mc_launch with client), in launch order: id -> info dict.
_clients = {}
# The client the current tool call is for (its 'client' argument), or None for the default one.
_client = None
_server = None  # the dedicated server this session started (mc_server_start)
SLOTS_DIR = ROOT / ".mcslots"
MAX_SLOTS = 2  # FINAL-RELEASE.md section 0: at most 2 Minecraft clients at once across all sessions
INIT_SCRIPT = Path(__file__).resolve().parent / "testbridge-run.init.gradle"
# Multiplayer clients are lighter by default: two clients plus a server is heavy.
MP_OPTIONS = {"renderDistance": "5", "simulationDistance": "5", "maxFps": "60", "graphicsMode": "0", "particles": "1",
              "pauseOnLostFocus": "false", "onboardAccessibility": "false", "tutorialStep": "none", "soundCategory_music": "0.0",
              "skipMultiplayerWarning": "true", "joinedFirstServer": "true"}
MP_WINDOW = (854, 480)


def log(*a):
    print(*a, file=sys.stderr, flush=True)


# ------------------------------------------------------------------ bridge HTTP

def _safe_id(c):
    c = str(c).strip()
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,16}", c):
        raise RuntimeError("client ids are 1-16 letters, digits, '-' or '_' (e.g. 'a', 'b')")
    return c


def client_state_file(c):
    return STATE_DIR / ("mcp-%d-%s.json" % (os.getpid(), _safe_id(c)))


def state_file(client=None):
    """The bridge file of the client a call is for: the named one, else the default (unnamed) client, else the first named one."""
    c = client if client is not None else _client
    if c:
        return client_state_file(c)
    if STATE_FILE.exists() or not _clients:
        return STATE_FILE
    return _clients[next(iter(_clients))]["state"]


def bridge_info():
    f = state_file()
    if not f.exists():
        which = (" for client '%s'" % _client) if _client else ""
        raise RuntimeError("This session has no running test bridge%s. Start a client with mc_launch, or join one that "
                           "is already running with mc_attach." % which)
    return json.loads(f.read_text(encoding="utf-8"))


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


def _locks():
    SLOTS_DIR.mkdir(exist_ok=True)
    return sorted(SLOTS_DIR.glob("*.lock"))


def claim_slots(names):
    """Creates one .mcslots lock per name, all or none; refuses when that would exceed MAX_SLOTS."""
    have = [l for l in _locks()]
    mine = [SLOTS_DIR / (n + ".lock") for n in names]
    new = [m for m in mine if not m.exists()]
    if len(have) + len(new) > MAX_SLOTS:
        others = [l.name for l in have if l not in mine]
        stale = [l.name for l in have if time.time() - l.stat().st_mtime > 1800]
        raise RuntimeError("Not enough free Minecraft client slots: this needs %d, %d of %d are taken (%s)%s. Wait until another "
                           "session closes its client (FINAL-RELEASE.md section 0)." % (
                               len(new), len(have), MAX_SLOTS, ", ".join(others) or "-",
                               "; older than 30 min: " + ", ".join(stale) if stale else ""))
    for m in new:
        m.write_text("testbridge MCP pid %d, %s\n" % (os.getpid(), time.strftime("%Y-%m-%dT%H:%M:%S")), encoding="utf-8")
    return [m.name for m in new]


def release_slots(names):
    for n in names:
        try:
            (SLOTS_DIR / (n if n.endswith(".lock") else n + ".lock")).unlink()
        except OSError:
            pass


def _slot_name(pdir, client):
    return "%s-%s-mp-%s" % (pdir.parent.name, pdir.name, client)


def _write_options(run_dir, extra):
    f = run_dir / "options.txt"
    lines = f.read_text(encoding="utf-8", errors="replace").splitlines() if f.exists() else []
    keys = {l.split(":", 1)[0]: i for i, l in enumerate(lines) if ":" in l}
    for k, v in extra.items():
        if k in keys:
            lines[keys[k]] = "%s:%s" % (k, v)
        else:
            lines.append("%s:%s" % (k, v))
    f.write_text("\n".join(lines) + "\n", encoding="utf-8")


def gradle_run(pdir, task, run_dir, logfile, env_extra):
    """Starts gradlew <task> with the init script that points the run at run_dir (and passes extra program args)."""
    env = dict(os.environ)
    if JDK21:
        env["JAVA_HOME"] = str(JDK21)
    env.update({"TESTBRIDGE_RUN_TASK": task, "TESTBRIDGE_RUN_DIR": str(run_dir)})
    env.update(env_extra)
    logf = open(logfile, "w", encoding="utf-8", errors="replace")
    return subprocess.Popen([str(pdir / "gradlew.bat"), task, "--console=plain", "-I", str(INIT_SCRIPT)], cwd=str(pdir), env=env,
                            stdout=logf, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))


def launch_client(args, project, pdir, loader, version, jar):
    """mc_launch with a client id: its own game folder (run-mp-<id>), player name, bridge file and slot lock."""
    global _client
    c = _safe_id(args["client"])
    prev = _client
    _client = c
    try:
        return _launch_client(args, project, pdir, loader, version, jar, c)
    finally:
        _client = prev


def _launch_client(args, project, pdir, loader, version, jar, c):
    if c in _clients and _clients[c]["popen"].poll() is None:
        raise RuntimeError("Client '%s' is already running; mc_stop {client:'%s'} first." % (c, c))
    sf = client_state_file(c)
    if sf.exists():
        sf.unlink()
    n = (ord(c.lower()) - 96) if len(c) == 1 and c.isalpha() else len(_clients) + 1
    user = args.get("username") or "Player%d" % n
    run_dir = pdir / ("run-mp-%s" % c)
    (run_dir / "mods").mkdir(parents=True, exist_ok=True)
    for old in (run_dir / "mods").glob("testbridge-*.jar"):
        old.unlink()
    (run_dir / "mods" / jar).write_bytes((BRIDGE_DIST / jar).read_bytes())
    opts = dict(MP_OPTIONS)
    if args.get("renderDistance"):
        opts["renderDistance"] = str(int(args["renderDistance"]))
    _write_options(run_dir, opts)
    width = int(args.get("width") or MP_WINDOW[0])
    height = int(args.get("height") or MP_WINDOW[1])
    slot = _slot_name(pdir, c)
    claimed = [] if args.get("_slotsClaimed") else claim_slots([slot])
    logfile = pdir / ("mcp-client-%s.log" % c)
    try:
        STATE_DIR.mkdir(exist_ok=True)
        p = gradle_run(pdir, "runClient", run_dir, logfile, {
            "TESTBRIDGE_STATE_FILE": str(sf), "TESTBRIDGE_USERNAME": user,
            "TESTBRIDGE_PROGRAM_ARGS": "--width\n%d\n--height\n%d" % (width, height)})
        _clients[c] = {"state": sf, "popen": p, "project": project, "slot": slot, "username": user, "runDir": str(run_dir)}
        deadline = time.time() + float(args.get("timeout", 420))
        while time.time() < deadline:
            time.sleep(3)
            if p.poll() is not None:
                tail = logfile.read_text(encoding="utf-8", errors="replace")[-3000:]
                raise RuntimeError("runClient for client '%s' exited with code %s before the bridge started.\n%s" % (c, p.returncode, tail))
            if sf.exists():
                try:
                    st = call("/state", timeout=3)
                except Exception:
                    continue
                if st.get("loading"):
                    continue
                return {"launched": project, "client": c, "player": st.get("playerName"), "loader": loader, "minecraft": version,
                        "runDir": str(run_dir), "slotLock": slot, "state": st, "log": str(logfile)}
        raise RuntimeError("Timed out waiting for client '%s' to start (see %s)" % (c, logfile))
    except Exception:
        stop_client(c)
        release_slots(claimed)
        raise


def stop_client(c):
    info = _clients.pop(c, None)
    sf = client_state_file(c)
    stopped = []
    if sf.exists():
        try:
            pid = json.loads(sf.read_text(encoding="utf-8")).get("pid")
            if pid:
                subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"], capture_output=True)
                stopped.append(pid)
        except Exception as e:
            log("stop:", e)
        try:
            sf.unlink()
        except OSError:
            pass
    if info:
        if info["popen"].poll() is None:
            subprocess.run(["taskkill", "/PID", str(info["popen"].pid), "/T", "/F"], capture_output=True)
        release_slots([info["slot"]])
    return stopped


def tool_launch(args):
    project = args["project"].replace("\\", "/").strip("/")
    pdir = (ROOT / project).resolve()
    if not (pdir / "gradlew.bat").exists():
        raise RuntimeError("%s is not a Gradle project folder under %s" % (project, ROOT))
    loader, version = project_loader(pdir)
    jar = BRIDGE_JARS.get((loader, version))
    if not jar or not (BRIDGE_DIST / jar).exists():
        raise RuntimeError("No bridge jar for %s %s in %s" % (loader, version, BRIDGE_DIST))
    if args.get("client"):
        return launch_client(args, project, pdir, loader, version, jar)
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
    if args.get("client"):
        c = _safe_id(args["client"])
        return {"stopped": stop_client(c), "client": c}
    stopped = []
    for c in list(_clients):
        stopped += stop_client(c)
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


# ------------------------------------------------------------------ dedicated server (multiplayer tests)

def _free_port(start):
    for port in range(start, start + 200):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sk:
            try:
                sk.bind(("0.0.0.0", port))
                return port
            except OSError:
                continue
    raise RuntimeError("no free port from %d" % start)


def _rcon(cmd, timeout=20):
    if not _server:
        raise RuntimeError("This session has no running server. Start one with mc_server_start.")
    with socket.create_connection(("127.0.0.1", _server["rconPort"]), timeout=timeout) as sk:
        def send(rid, kind, body):
            data = body.encode("utf-8")
            sk.sendall(struct.pack("<iii", len(data) + 10, rid, kind) + data + b"\x00\x00")

        def recv():
            head = b""
            while len(head) < 4:
                chunk = sk.recv(4 - len(head))
                if not chunk:
                    raise RuntimeError("RCON connection closed")
                head += chunk
            (n,) = struct.unpack("<i", head)
            body = b""
            while len(body) < n:
                chunk = sk.recv(n - len(body))
                if not chunk:
                    raise RuntimeError("RCON connection closed")
                body += chunk
            rid, kind = struct.unpack("<ii", body[:8])
            return rid, body[8:-2].decode("utf-8", errors="replace")

        send(1, 3, _server["rconPassword"])
        rid, _ = recv()
        if rid == -1:
            raise RuntimeError("RCON login refused")
        send(2, 2, cmd)
        _, out = recv()
        return re.sub(r"\u00a7.", "", out)


def _read_nbt(path):
    """Minimal reader for a gzipped NBT file (level.dat). Returns nested dicts/lists."""
    import gzip
    data = gzip.decompress(Path(path).read_bytes())
    pos = [0]

    def take(n):
        b = data[pos[0]:pos[0] + n]
        pos[0] += n
        return b

    def string():
        (n,) = struct.unpack(">H", take(2))
        return take(n).decode("utf-8", errors="replace")

    def payload(t):
        if t == 1: return struct.unpack(">b", take(1))[0]
        if t == 2: return struct.unpack(">h", take(2))[0]
        if t == 3: return struct.unpack(">i", take(4))[0]
        if t == 4: return struct.unpack(">q", take(8))[0]
        if t == 5: return struct.unpack(">f", take(4))[0]
        if t == 6: return struct.unpack(">d", take(8))[0]
        if t == 7:
            (n,) = struct.unpack(">i", take(4)); take(n); return None
        if t == 8: return string()
        if t == 9:
            et = take(1)[0]
            (n,) = struct.unpack(">i", take(4))
            return [payload(et) for _ in range(n)]
        if t == 10:
            out = {}
            while True:
                tt = take(1)[0]
                if tt == 0:
                    return out
                name = string()
                out[name] = payload(tt)
        if t == 11:
            (n,) = struct.unpack(">i", take(4)); take(4 * n); return None
        if t == 12:
            (n,) = struct.unpack(">i", take(4)); take(8 * n); return None
        raise ValueError("bad NBT tag %d" % t)

    t = take(1)[0]
    string()
    return payload(t)


def _world_generator(sdir):
    """(type, settings) of the existing world's overworld generator, or None when there is no readable world."""
    f = sdir / "world" / "level.dat"
    if not f.exists():
        return None
    try:
        gen = _read_nbt(f)["Data"]["WorldGenSettings"]["dimensions"]["minecraft:overworld"]["generator"]
    except Exception:
        return ("unreadable", None)
    settings = gen.get("settings")
    return (gen.get("type"), settings if isinstance(settings, str) else None)


def _generator_matches(level_type, gen):
    gtype, settings = gen
    if gtype == "unreadable":
        return True
    lt = level_type.replace("\\:", ":").lower()
    if lt in ("minecraft:flat", "flat"):
        return gtype == "minecraft:flat"
    if lt in ("minecraft:normal", "normal", "default", "minecraft:large_biomes", "minecraft:amplified"):
        return gtype == "minecraft:noise"
    ns = lt.split(":")[0]
    return (gtype or "").startswith(ns + ":") or (settings or "").startswith(ns + ":")


def _project_default_level_type(pdir):
    """The world type a full (non-flat) server of this project should use: TFC projects need tfc:overworld."""
    try:
        text = (pdir / "build.gradle").read_text(encoding="utf-8", errors="replace").lower()
    except OSError:
        text = ""
    return "tfc:overworld" if "terrafirmacraft" in text else "minecraft:normal"


def _server_props(sdir, args, port, rcon_port, password):
    f = sdir / "server.properties"
    lines = f.read_text(encoding="utf-8", errors="replace").splitlines() if f.exists() else []
    keys = {l.split("=", 1)[0]: i for i, l in enumerate(lines) if "=" in l and not l.startswith("#")}
    forced = {"server-port": port, "online-mode": "false", "enable-rcon": "true", "rcon.port": rcon_port, "rcon.password": password,
              "server-ip": "", "enforce-secure-profile": "false"}
    defaults = {"motd": "Claude test bridge server", "gamemode": "creative", "difficulty": "peaceful",
                "spawn-protection": "0", "view-distance": "6", "simulation-distance": "6", "max-players": "4",
                "level-type": "minecraft:flat", "spawn-monsters": "false", "sync-chunk-writes": "false", "allow-flight": "true"}
    # Options the caller asked for are always written, before the server first starts (it makes its world from them).
    if args.get("levelType"):
        forced["level-type"] = args["levelType"]
    elif "flat" in args:
        forced["level-type"] = "minecraft:flat" if args["flat"] else args.get("_defaultLevelType", "minecraft:normal")
    if args.get("gameMode"):
        forced["gamemode"] = args["gameMode"]
    forced["level-type"] = str(forced.get("level-type", "")).replace("\\:", ":") or None
    if forced["level-type"] is None:
        del forced["level-type"]
    for k, v in list(forced.items()) + [(k, v) for k, v in defaults.items() if k not in keys and k not in forced]:
        line = "%s=%s" % (k, str(v).replace(":", "\\:") if k == "level-type" else v)
        if k in keys:
            lines[keys[k]] = line
        else:
            keys[k] = len(lines)
            lines.append(line)
    f.write_text("\n".join(lines) + "\n", encoding="utf-8")
    for l in lines:
        if l.startswith("level-type="):
            return l.split("=", 1)[1].replace("\\:", ":")
    return "minecraft:normal"


def _project_dir(project):
    project = project.replace("\\", "/").strip("/")
    pdir = (ROOT / project).resolve()
    if not (pdir / "gradlew.bat").exists():
        raise RuntimeError("%s is not a Gradle project folder under %s" % (project, ROOT))
    return project, pdir


def _eula_ok(sdir):
    f = sdir / "eula.txt"
    return f.exists() and re.search(r"(?m)^\s*eula\s*=\s*true\s*$", f.read_text(encoding="utf-8", errors="replace")) is not None


def _auto_accept_eula(sdir):
    """The user's standing instruction (2026-12-11): accept the Minecraft EULA for local dev/test servers in the modding
    folder automatically. Only for folders under ROOT; never ATLauncher instances or servers, never anywhere else."""
    sdir = Path(sdir).resolve()
    root = ROOT.resolve()
    if root not in sdir.parents or "atlauncher" in str(sdir).lower():
        return False
    sdir.mkdir(parents=True, exist_ok=True)
    (sdir / "eula.txt").write_text("# Minecraft EULA (https://aka.ms/MinecraftEULA) accepted by Travelboy22's standing instruction for local "
                                   "test servers, %s.\neula=true\n" % time.strftime("%Y-%m-%d"), encoding="utf-8")
    return True


def tool_server_eula(args):
    project, pdir = _project_dir(args["project"])
    sdir = pdir / "run-server"
    if _eula_ok(sdir):
        return {"accepted": True, "already": True, "file": str(sdir / "eula.txt")}
    if args.get("accept") is not True:
        raise RuntimeError("pass accept=true")
    sdir.mkdir(parents=True, exist_ok=True)
    (sdir / "eula.txt").write_text("# The user accepted the Minecraft EULA (https://aka.ms/MinecraftEULA) in chat on %s for this test server.\n"
                                   "eula=true\n" % time.strftime("%Y-%m-%d"), encoding="utf-8")
    return {"accepted": True, "file": str(sdir / "eula.txt"), "note": "Recorded that the user accepted the Minecraft EULA."}


def tool_server_start(args):
    global _server
    if _server and _server["popen"].poll() is None:
        raise RuntimeError("This session's server is already running (%s, port %d); mc_server_stop first." % (_server["project"], _server["port"]))
    project, pdir = _project_dir(args["project"])
    loader, version = project_loader(pdir)
    sdir = pdir / "run-server"
    eula_note = None
    if not _eula_ok(sdir):
        if not _auto_accept_eula(sdir):
            raise RuntimeError("EULA_NOT_ACCEPTED: %s is outside the modding folder, so its EULA is not accepted automatically." % sdir)
        eula_note = "Wrote eula=true in %s (Minecraft EULA accepted by Travelboy22's standing instruction for local test servers)." % (sdir / "eula.txt")
    port = int(args.get("port") or _free_port(25600))
    rcon_port = _free_port(port + 1 if not args.get("port") else 25700)
    password = secrets.token_hex(12)
    level_type = _server_props(sdir, dict(args, _defaultLevelType=_project_default_level_type(pdir)), port, rcon_port, password)
    world_note = None
    gen = _world_generator(sdir)
    if gen and not _generator_matches(level_type, gen):
        if args.get("resetWorld"):
            aside = sdir / ("world-old-%s" % time.strftime("%Y%m%d-%H%M%S"))
            (sdir / "world").rename(aside)
            world_note = "The existing world (generator %s %s) did not match level-type %s; moved it to %s, so a new world is made." % (
                gen[0], gen[1] or "", level_type, aside.name)
        else:
            world_note = ("WARNING: the existing world in %s was made with generator %s %s, which does not match level-type %s. The server keeps "
                          "using that world; pass resetWorld=true to move it aside and generate a new one." % (sdir / "world", gen[0], gen[1] or "", level_type))
    logfile = pdir / "mcp-server.log"
    p = gradle_run(pdir, "runServer", sdir, logfile, {})
    _server = {"project": project, "pdir": pdir, "popen": p, "port": port, "rconPort": rcon_port, "rconPassword": password,
               "log": logfile, "loader": loader, "minecraft": version}
    STATE_DIR.mkdir(exist_ok=True)
    (STATE_DIR / ("server-%d.json" % os.getpid())).write_text(json.dumps({k: str(v) for k, v in _server.items() if k != "popen"}), encoding="utf-8")
    deadline = time.time() + float(args.get("timeout", 480))
    while time.time() < deadline:
        time.sleep(3)
        if p.poll() is not None:
            tail = logfile.read_text(encoding="utf-8", errors="replace")[-3000:]
            _server = None
            raise RuntimeError("runServer exited with code %s before it was ready.\n%s" % (p.returncode, tail))
        try:
            players = _rcon("list", timeout=3)
        except Exception:
            continue
        return {"started": project, "loader": loader, "minecraft": version, "host": "127.0.0.1", "port": port, "eula": eula_note or "already accepted",
                "levelType": level_type, "world": world_note or ("new world" if not gen else "existing world matches"),
                "folder": str(sdir), "log": str(logfile), "list": players,
                "note": "Clients join with mc_connect {client, port:%d}. Commands: mc_server_command." % port}
    tool_server_stop({})
    raise RuntimeError("Timed out waiting for the server (see %s)" % logfile)


def tool_server_command(args):
    cmd = args["command"].strip().lstrip("/")
    return {"command": cmd, "output": _rcon(cmd)}


def tool_server_stop(args):
    global _server
    if not _server:
        return {"stopped": False, "note": "no server running in this session"}
    srv, p = _server, _server["popen"]
    how = "rcon stop"
    try:
        _rcon("stop", timeout=5)
    except Exception:
        how = "killed"
    deadline = time.time() + float(args.get("timeout", 60))
    while p.poll() is None and time.time() < deadline:
        time.sleep(1)
        # gradle keeps running a moment after the game JVM exits
    if p.poll() is None:
        subprocess.run(["taskkill", "/PID", str(p.pid), "/T", "/F"], capture_output=True)
        how += " + taskkill"
    _server = None
    try:
        (STATE_DIR / ("server-%d.json" % os.getpid())).unlink()
    except OSError:
        pass
    return {"stopped": True, "project": srv["project"], "how": how}


def tool_server_status(args):
    if not _server:
        return {"running": False}
    alive = _server["popen"].poll() is None
    out = {"running": alive, "project": _server["project"], "port": _server["port"], "log": str(_server["log"])}
    if alive:
        try:
            out["list"] = _rcon("list", timeout=3)
        except Exception as e:
            out["rcon"] = str(e)
    return out


def tool_connect(args):
    port = int(args.get("port") or (_server["port"] if _server else 25565))
    host = args.get("host") or "127.0.0.1"
    total = float(args.get("timeout", 150))
    res = call("/connect", {"host": host, "port": port})
    w = wait_for({"inWorld": True, "timeout": min(75.0, total)})
    out = {"connect": res, "wait": w}
    if not w.get("matched") and total > 75:
        # A join sometimes stalls on the connect screen (seen on Forge 1.20.1 with two clients); cancel and try once more.
        try:
            call("/world/leave", {})
            call("/close", {})
        except Exception:
            pass
        time.sleep(2)
        out["retried"] = True
        out["connect"] = call("/connect", {"host": host, "port": port})
        w = out["wait"] = wait_for({"inWorld": True, "timeout": total - 75})
    if not w.get("matched"):
        out["errors"] = recent_errors()
    return out


def tool_mp_start(args):
    """Server + N named clients that join it: claims every slot first, all or nothing."""
    global _client
    project, pdir = _project_dir(args["project"])
    n = int(args.get("players", 2))
    ids = [chr(97 + i) for i in range(n)]
    slots = claim_slots([_slot_name(pdir, c) for c in ids])
    out = {"project": project, "slotLocks": slots, "clients": {}}
    try:
        if not (_server and _server["popen"].poll() is None):
            out["server"] = tool_server_start(args)
        for c in ids:
            out["clients"][c] = {k: v for k, v in tool_launch(dict(args, client=c, _slotsClaimed=True)).items() if k != "state"}
        for c in ids:
            prev, _client = _client, c
            try:
                w = tool_connect({"port": _server["port"]})
            finally:
                _client = prev
            out["clients"][c]["joined"] = w["wait"].get("matched")
            if w.get("retried"):
                out["clients"][c]["retried"] = True
            time.sleep(3)  # let the server settle the join before the next one
            out["clients"][c]["player"] = (w["wait"].get("state") or {}).get("playerName")
        for c in ids:
            name = _clients.get(c, {}).get("username")
            if name and args.get("op", True):
                _rcon("op " + name)
        out["list"] = _rcon("list")
        return out
    except Exception:
        tool_mp_stop({})
        release_slots(slots)
        raise


def tool_mp_stop(args):
    out = {"clients": {}}
    for c in list(_clients):
        out["clients"][c] = stop_client(c)
    out["server"] = tool_server_stop({})
    return out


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
    ("mc_launch", "Start a dev Minecraft client (gradlew runClient) for a project folder such as 'beegenerator/1.21.1', with the test bridge installed, and wait until it is controllable. "
     "With client (an id such as 'a' or 'b') it starts one of several clients this session can run at once (for multiplayer tests): its own game folder "
     "<project>/run-mp-<id>, offline player name (username, default Player1 for 'a', Player2 for 'b'), bridge file, and a .mcslots lock that it claims "
     "first (it refuses when no slot is free) and releases on mc_stop. Multiplayer clients default to a light setup: 854x480 window (width/height), "
     "render distance 5 (renderDistance), simulation distance 5, fast graphics, music off. Without client it works exactly as before (run/, no lock).",
     S({"project": STR, "timeout": NUM, "client": STR, "username": STR, "width": INT, "height": INT, "renderDistance": INT}, ["project"]), tool_launch),
    ("mc_stop", "Stop the Minecraft client this session launched (never another session's). With client, only that one (and its slot lock); without, every client this session launched.",
     S({"client": STR}), tool_stop),
    ("mc_server_start", "Start a local dedicated server for a project (gradlew runServer) in <project>/run-server, wait until it is ready, and return its port. "
     "It sets online-mode=false (dev clients are offline), a free port, and RCON for mc_server_command; on a new properties file also creative, peaceful, "
     "flat (flat=false: the project's normal world type, tfc:overworld when it depends on TFC; levelType for any type), view distance 6. "
     "Requested options (flat, levelType, gameMode) are written before the server starts, every time. If an existing world was made with another "
     "generator the output warns; resetWorld=true moves it aside (world-old-<time>) so a new one is made. Needs no client slot. A server folder in the modding folder without "
     "an accepted Minecraft EULA gets eula=true written automatically (the user's standing acceptance for local test servers; the output says so). "
     "Never touches ATLauncher servers or instances.",
     S({"project": STR, "port": INT, "flat": BOOL, "levelType": STR, "gameMode": STR, "resetWorld": BOOL, "timeout": NUM}, ["project"]), tool_server_start),
    ("mc_server_eula", "Write eula=true for <project>/run-server ahead of time (mc_server_start does it by itself; the user gave a standing acceptance of the "
     "Minecraft EULA for local test servers in the modding folder). Pass accept=true.",
     S({"project": STR, "accept": BOOL, "userAccepted": BOOL}, ["project", "accept", "userAccepted"]), tool_server_eula),
    ("mc_server_command", "Run a console command on this session's server (over RCON) and return its output, e.g. 'list', 'op Player1', 'say hi', 'time set day'.",
     S({"command": STR}, ["command"]), tool_server_command),
    ("mc_server_status", "Whether this session's server runs, its port, log, and who is online.", S(), tool_server_status),
    ("mc_server_stop", "Stop this session's server (console 'stop', then kill if it hangs). Do it when the test ends.", S({"timeout": NUM}), tool_server_stop),
    ("mc_connect", "Join a multiplayer server with a client (default: this session's server on 127.0.0.1) and wait until in the world. Leave any world first.",
     S({"client": STR, "host": STR, "port": INT, "timeout": NUM}), tool_connect),
    ("mc_disconnect", "Leave the server (or world) the client is in and return to the title screen.",
     S({"client": STR}), lambda a: {"leave": call("/world/leave", {}), "wait": wait_for({"inWorld": False, "timeout": 60})}),
    ("mc_multiplayer_start", "One call for a multiplayer test: claims one .mcslots lock per player (all or nothing; refuses if not enough slots are free), "
     "starts the project's server (mc_server_start, EULA accepted automatically), launches clients 'a', 'b', ... (Player1, Player2, ...), joins them all and ops them. "
     "Then drive each with the usual tools and client:'a' / client:'b'.",
     S({"project": STR, "players": INT, "flat": BOOL, "levelType": STR, "gameMode": STR, "resetWorld": BOOL, "width": INT, "height": INT, "renderDistance": INT,
        "op": BOOL, "timeout": NUM}, ["project"]), tool_mp_start),
    ("mc_multiplayer_stop", "Stop every client this session launched (releasing their slot locks) and its server.", S(), tool_mp_stop),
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
     "The key each binding is bound to also reads as held in the raw key state while held, so mods that poll keys directly react too: "
     "e.g. Create train controls: look at the controls, mc_hold {key:'use', tap:true} (one click; holding use toggles them every 4 ticks), "
     "then mc_hold forward/back (and left/right) to drive; stay within 8 blocks of the controls or Create stops the controlling. "
     "tap=true presses the binding once without holding it. "
     "Holding attack presses left-click once (hit or start mining) and keeps mining whatever is under the crosshair until released; mc_mine and mc_attack do the same with a result. "
     "raw=true instead holds any keyboard key through the real key path (shift, ctrl, alt, f3, a letter...), like mc_key raw with down; note that 'shift' without raw is the sneak key binding.",
     S({"key": STR, "down": BOOL, "raw": BOOL, "tap": BOOL}, ["key"]), with_chat(tool_hold, 100)),
    ("mc_use_item", "Use the held item in the air (right-click without a target block). hand: main (default) or off. "
     "holdTicks keeps the use key held that many client ticks, then releases (eat: 32+, bow: 20 for full draw, TFC firestarter: ~75 while looking at the block). "
     "Returns the hold outcome and chat and actionBar lines that appeared.",
     S({"hand": STR, "holdTicks": INT, "chatWaitMs": INT}), with_chat(lambda a: call("/useitem", a, timeout=hold_timeout(a)), 300)),
    ("mc_block", "Read the block state and block entity data at x,y,z (client-side view).", S({"x": INT, "y": INT, "z": INT}, ["x", "y", "z"]), lambda a: call("/block", a)),
    ("mc_voice_state", "Simple Voice Chat on this client: present or not, the link to the voice server (authenticated, connected, address, port, "
     "voice distance), whether sound output is ready, the microphone thread, this client's effective disabled/muted state and its saved settings "
     "(onboarding, muted, disabled, activation), the other players as the voice chat sees them (connected / disconnected / disabled / no voice "
     "chat, with distance) and the last voice chat error. With the bridge loaded the voice chat never opens a real microphone (a stand-in gives "
     "silence or the test tone). testMode (default on) makes it act as set up and enabled without changing its saved settings; silent (default on) "
     "replaces all voice chat sound with silence before it plays, so nothing comes out of the speakers. Pass testMode or silent to change them.",
     S({"testMode": BOOL, "silent": BOOL}), lambda a: call("/voice/state", a)),
    ("mc_voice_say", "Make this client speak a sine test tone through Simple Voice Chat's real way out: its microphone thread (stand-in microphone, "
     "never the real one), its Opus encoder and its own link to the voice server, as if push-to-talk were held (works with voice activation and "
     "when muted too; noise suppression and gain control are skipped for the tone). Defaults: frequency 440 Hz, durationMs 2000, amplitude 0.5 "
     "(of full scale). whisper sends it as a whisper. wait (default true) returns when the tone is sent, with packetsSent (50 per second). "
     "Returns problems instead when the client is not linked to a voice server.",
     S({"frequency": NUM, "durationMs": INT, "amplitude": NUM, "whisper": BOOL, "wait": BOOL}),
     lambda a: call("/voice/say", a, timeout=10 + float(a.get("durationMs", 2000)) / 1000.0)),
    ("mc_voice_hear", "Capture what Simple Voice Chat is about to play on this client. action 'start' clears and starts a capture (wavDir keeps the "
     "sound for WAV files; play:true lets it out of the speakers for this capture), 'read' reports without stopping, 'stop' stops and reports "
     "(wavDir writes one 48 kHz mono WAV per speaker there). Per speaker: uuid, name, kinds (entity = near a player, location = at a place, "
     "static = everywhere, e.g. a group), packets, stopPackets, whisperPackets, firstMs and lastMs (from the capture start), lengthMs, rms and "
     "peak (0..1) and dominantHz (strongest frequency, -1 when too short), plus arrived (packets that reached this client), played (frames "
     "handed to the speaker; the voice chat silently drops near-a-player sound whose speaker it can't find or that is farther from the main "
     "camera than the voice distance), notPlayed, maxPlayedGapMs, arrivedPer100ms and playedPer100ms (counts per 100 ms from the capture "
     "start), and speakerToCamera min/avg/max (distance from each played positional sound to the main camera at that moment).",
     S({"action": STR, "wavDir": STR, "play": BOOL}, ["action"]), lambda a: call("/voice/hear", a)),
    ("mc_wait", "Wait until a condition holds: inWorld true/false and/or the open screen's class or title contains screenContains ('' = no screen).",
     S({"inWorld": BOOL, "screenContains": STR, "timeout": NUM}), wait_for),
]
TOOL_MAP = {t[0]: t for t in TOOLS}
CLIENT_ARG = {"type": "string", "description": "Which of this session's clients to drive (the id given to mc_launch, e.g. 'a' or 'b'). "
              "Default: the unnamed client, else the first one launched."}
NO_CLIENT = {"mc_server_start", "mc_server_eula", "mc_server_command", "mc_server_status", "mc_server_stop", "mc_multiplayer_start",
             "mc_multiplayer_stop", "mc_attach"}


def _with_client(schema):
    return schema if "client" in schema["properties"] else dict(schema, properties=dict(schema["properties"], client=CLIENT_ARG))


def handle(msg):
    method = msg.get("method")
    mid = msg.get("id")
    if method == "initialize":
        return {"protocolVersion": msg.get("params", {}).get("protocolVersion", PROTOCOL),
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "minecraft-testbridge", "version": "0.4.0"}}
    if method == "ping":
        return {}
    if method == "tools/list":
        return {"tools": [{"name": n, "description": d, "inputSchema": s if n in NO_CLIENT else _with_client(s)} for n, d, s, _ in TOOLS]}
    if method == "tools/call":
        params = msg.get("params", {})
        name = params.get("name")
        args = params.get("arguments") or {}
        if name not in TOOL_MAP:
            return {"content": [{"type": "text", "text": "Unknown tool " + str(name)}], "isError": True}
        global _client
        _client = args.pop("client", None) if name not in ("mc_launch", "mc_stop") else args.get("client")
        if _client is not None:
            _client = _safe_id(_client) if _client != "" else None
        try:
            if name == "mc_screenshot":
                return {"content": screenshot_content(args)}
            result = TOOL_MAP[name][3](args)
            extra = result.pop("_content", []) if isinstance(result, dict) else []
            return {"content": [{"type": "text", "text": json.dumps(result, indent=1)}] + extra}
        except Exception as e:
            return {"content": [{"type": "text", "text": "Error: %s" % e}], "isError": True}
        finally:
            _client = None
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
