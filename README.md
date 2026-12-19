# Claude Test Bridge

A dev-only client mod plus an MCP server that lets Claude (or any MCP client) look at and drive a Minecraft dev client to test mods: launch it, read screens and slots, click, type, press keys, run commands, take screenshots and read blocks.

The mod serves a small HTTP API on `127.0.0.1`, protected by a random token. It writes the address and token to a state file. The MCP server reads that file and turns the API into `mc_*` tools.

**Never ship it in a modpack.** It is for development clients only.

## Layout

| Folder | What |
|---|---|
| `neoforge-1.21.1/` | Bridge mod for NeoForge 1.21.1 |
| `forge-1.20.1/` | Bridge mod for Forge 1.20.1 |
| `mcp/minecraft_mcp.py` | MCP server (stdio, Python 3, no third-party packages) |
| `dist/` | Built bridge jars that `mc_launch` copies into a project's `run/mods` |

Both loaders share the MCP server, so they live side by side on one branch, unlike the mod repos, which keep one branch per version.

## Building

```
cd neoforge-1.21.1
gradlew build
```

Copy `build/libs/testbridge-*.jar` into `dist/` as `testbridge-neoforge-1.21.1.jar`. For Forge, copy `build/libs/testbridge-*.jar` to `testbridge-forge-1.20.1.jar` and `build/devlibs/testbridge-*.jar` to `testbridge-forge-1.20.1-dev.jar` (the dev jar is the one `mc_launch` installs in dev clients). Gradle downloads a matching JDK (21 for NeoForge, 17 for Forge) if none is installed.

## MCP server

The server expects this repo at `<modding root>/tools/testbridge`, with mod projects such as `<modding root>/beegenerator/1.21.1`. Set `MODDING_ROOT` to point it somewhere else.

```json
{ "mcpServers": { "minecraft": { "command": "python", "args": ["<modding root>/tools/testbridge/mcp/minecraft_mcp.py"] } } }
```

Each MCP server process keeps its own state file (`~/.mc-testbridge/mcp-<pid>.json`) and only controls the client it launched. That way two sessions never take over each other's game. `mc_attach` joins a client that is already running, and `TESTBRIDGE_STATE_FILE` overrides the state file path.

**Tools:**
- **Client:** `mc_launch`, `mc_stop`, `mc_attach`, `mc_state`, `mc_wait`, `mc_window`
- **Multiplayer:** `mc_multiplayer_start`, `mc_multiplayer_stop`, `mc_server_start`, `mc_server_eula`, `mc_server_command`, `mc_server_status`, `mc_server_stop`, `mc_connect`, `mc_disconnect`
- **Screens:** `mc_screenshot`, `mc_screen`, `mc_hover`, `mc_click`, `mc_drag`, `mc_scroll`, `mc_key`, `mc_type`, `mc_slot`, `mc_close_screen`
- **Worlds:** `mc_worlds`, `mc_create_world`, `mc_open_world`, `mc_leave_world`
- **In game:** `mc_command`, `mc_chat`, `mc_use_block`, `mc_look`, `mc_hold`, `mc_use_item`, `mc_mine`, `mc_attack`, `mc_block`, `mc_grab`
- **Voice chat:** `mc_voice_state`, `mc_voice_say`, `mc_voice_hear`

**Input that behaves like a player** (bridge 0.2.0):
- `mc_click` at `x,y`, `mc_drag` and `mc_scroll` move the game's cursor, let frames render so hover states update, then go through the game's own mouse callbacks. Custom screens that track the cursor themselves (FTB Quests, modded grids) react as to a human click, and the carried item stays on the cursor.
- `mc_key` with `raw=true` goes through the real GLFW key callback, and the key reads as held for code that polls the key state: F3, F2, `f3+b`, `f3+g`, mod hotkeys.
- `mc_hold` movement keys also read as held in the raw key state, so mods that poll keys directly (Create train controls) react to them. (bridge 0.3.3)
- `mc_key` raw with `down=true` holds a key (Shift for "hold Shift" tooltips) while other calls run; `down=false` releases it, and held keys are released when the world unloads. `mc_hover` returns the tooltip under a slot or point as text. (bridge 0.2.2)
- `mc_use_item` and `mc_use_block` take `holdTicks` to hold right-click (eating, bows, TFC firestarter).
- Actions return the `chat` and `actionBar` lines that appeared while they ran. `mc_chat` marks action-bar entries with `"overlay": true`.
- `mc_mine` and `mc_attack` hold left-click with the vanilla mining and attack logic running (vanilla only mines while the mouse is grabbed, which a driven window never is), and report ticks, break progress, the block before and after, and entities hit. `mc_hold attack` mines too. (bridge 0.2.1)
- The bridge never grabs the mouse on its own, but a human who clicks into the focused window can play normally until they alt-tab away; `mc_grab` toggles that. (bridge 0.2.1)
- `mc_state` reports fps, frame time and window size. `mc_window` resizes the window or switches fullscreen. `mc_screenshot` can save to `path` at an exact `width`.

**Multiplayer tests** (bridge 0.3.0): one session can run a local dedicated server and several clients that join it.
- `mc_multiplayer_start {project, players: 2}` claims one `.mcslots` lock per client (all or nothing), starts the project's server in `<project>/run-server` (`gradlew runServer`, offline mode, a free port, RCON), launches clients `a` and `b` as Player1 and Player2 in `<project>/run-mp-a` and `run-mp-b`, joins them and ops them. `mc_multiplayer_stop` stops all of it and releases the locks.
- Every tool takes `client: "a"` / `"b"` to say which client to drive (default: the unnamed client, else the first one). `mc_launch {client}`, `mc_connect`, `mc_disconnect` and `mc_stop {client}` work one client at a time.
- `mc_server_start`, `mc_server_command` (RCON, returns the output), `mc_server_status` and `mc_server_stop` run the server on its own. The user accepted the Minecraft EULA for local test servers once and for all (2026-12-11), so a server folder inside the modding folder without one gets `eula=true` written automatically, with a note; the tool output says so. ATLauncher instances and servers are never touched.
- The server's world type: flat by default; `flat: false` uses the project's normal type (`tfc:overworld` when it depends on TFC), `levelType` any type. Requested options are written to `server.properties` before every start; if the existing world was made with another generator, the output warns, and `resetWorld: true` moves it aside. (0.3.2)
- Multiplayer clients start light: an 854x480 window, render and simulation distance 5, fast graphics, music off (`width`, `height` and `renderDistance` change it).
- Runs are redirected by a Gradle init script (`mcp/testbridge-run.init.gradle`, passed with `-I`), so the projects' build files stay untouched. Add `run-mp-*/` to a project's `.gitignore`.

**Simple Voice Chat tests** (bridge 0.4.0): a test client can speak and listen. Nothing depends on the voice chat mod: without it the three tools answer `present: false`.
- While the bridge is loaded the voice chat never opens a real microphone. It gets a stand-in that gives silence, or the test tone while `mc_voice_say` runs, so tests work on a PC without a microphone and never pick up the room.
- **Test mode** (on by default) makes the voice chat act as set up and enabled: its setup ("onboarding") and its own "disabled" switch are ignored in memory, and its saved settings stay untouched. **Silent** (on by default) replaces every voice chat sound with silence just before it plays, so nothing comes out of the speakers. `mc_voice_state {testMode, silent}` changes them.
- `mc_voice_state` reports the link to the voice server (authenticated, connected, address, port, voice distance), sound output, the microphone thread, the effective and saved switches, the other players as the voice chat sees them (connected, disconnected, disabled or no voice chat), and the last voice chat error.
- `mc_voice_say {frequency: 440, durationMs: 2000, whisper, amplitude}` sends a sine tone the mod's real way out: its microphone thread, its Opus encoder and this client's own link. It acts as if push-to-talk were held, also with voice activation or when muted, and skips noise suppression and gain control for the tone. It returns `packetsSent` (50 a second).
- `mc_voice_hear {action: start | read | stop}` notes what the voice chat is about to play, per speaker. It reports packets, first and last time, length, RMS and peak, `dominantHz`, and the kind of sound: `entity` (near a player), `location` (at a place) or `static` (everywhere, such as a group). `wavDir` on start and stop writes one WAV per speaker, and `play: true` lets one capture be heard.
- Each capture also counts per speaker the packets that `arrived` and the frames really `played`. The voice chat silently drops near-a-player sound when it can't find the speaker in the level, or when the sound is farther from the main camera than its distance. A capture also gives `maxPlayedGapMs`, counts per 100 ms, and `speakerToCamera` (min/avg/max distance from each played positional sound to the main camera).
- **Joining a world opened to LAN:** for offline test accounts, the client's failed Mojang session check ("Invalid session") is ignored, so `/publish` on one client plus `mc_connect {host: '127.0.0.1', port}` on the other works without a helper mod. The server still decides: an integrated server lets the player in, an online-mode server refuses. `mc_voice_state` counts these as `offlineSessionChecksSkipped`.
- Tested in game on NeoForge 1.21.1 with voice chat 2.6.22 (dedicated server and LAN). The Forge 1.20.1 (voice chat 2.5) and NeoForge 26.1.2 builds compile, but they have not been tested in game yet.
- Works with voice chat 2.6 (NeoForge 1.21.1) and 2.5 (Forge 1.20.1). On a dedicated server, set the voice port in `run-server/config/voicechat/voicechat-server.properties` if two servers could run at once.

**Picking up a new version:** restart the session's MCP server (or the Claude session) to load the new `minecraft_mcp.py`, then start the client again with `mc_launch` (or `atl_test_run` / `atl_launch_offline`), which copies the current jar from `dist/`. A client that is already running keeps the old jar; the new tools then say so.

## License

MIT © 2026 Travelboy22
