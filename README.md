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
- **Screens:** `mc_screenshot`, `mc_screen`, `mc_hover`, `mc_click`, `mc_drag`, `mc_scroll`, `mc_key`, `mc_type`, `mc_slot`, `mc_close_screen`
- **Worlds:** `mc_worlds`, `mc_create_world`, `mc_open_world`, `mc_leave_world`
- **In game:** `mc_command`, `mc_chat`, `mc_use_block`, `mc_look`, `mc_hold`, `mc_use_item`, `mc_mine`, `mc_attack`, `mc_block`, `mc_grab`

**Input that behaves like a player** (bridge 0.2.0):
- `mc_click` at `x,y`, `mc_drag` and `mc_scroll` move the game's cursor, let frames render so hover states update, then go through the game's own mouse callbacks. Custom screens that track the cursor themselves (FTB Quests, modded grids) react as to a human click, and the carried item stays on the cursor.
- `mc_key` with `raw=true` goes through the real GLFW key callback, and the key reads as held for code that polls the key state: F3, F2, `f3+b`, `f3+g`, mod hotkeys.
- `mc_key` raw with `down=true` holds a key (Shift for "hold Shift" tooltips) while other calls run; `down=false` releases it, and held keys are released when the world unloads. `mc_hover` returns the tooltip under a slot or point as text. (bridge 0.2.2)
- `mc_use_item` and `mc_use_block` take `holdTicks` to hold right-click (eating, bows, TFC firestarter).
- Actions return the `chat` and `actionBar` lines that appeared while they ran. `mc_chat` marks action-bar entries with `"overlay": true`.
- `mc_mine` and `mc_attack` hold left-click with the vanilla mining and attack logic running (vanilla only mines while the mouse is grabbed, which a driven window never is), and report ticks, break progress, the block before and after, and entities hit. `mc_hold attack` mines too. (bridge 0.2.1)
- The bridge never grabs the mouse on its own, but a human who clicks into the focused window can play normally until they alt-tab away; `mc_grab` toggles that. (bridge 0.2.1)
- `mc_state` reports fps, frame time and window size. `mc_window` resizes the window or switches fullscreen. `mc_screenshot` can save to `path` at an exact `width`.

**Picking up a new version:** restart the session's MCP server (or the Claude session) to load the new `minecraft_mcp.py`, then start the client again with `mc_launch` (or `atl_test_run` / `atl_launch_offline`), which copies the current jar from `dist/`. A client that is already running keeps the old jar; the new tools then say so.

## License

MIT © 2026 Travelboy22
