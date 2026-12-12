# Explainer screenshots

Real in-game captures of Orebit for the explainer PDF, taken 2026-12-12 from the repo's own dev
run tasks. Nothing here is mocked up or edited; every PNG is an unmodified F2 screenshot at
1920x1080, GUI scale 3.

## How these were captured

- **Build:** the developer's local `main` at `01534b6` (newer than the commit this branch is based on; that newer work is not published here), Minecraft **26.2**, Fabric, JDK 25.
- **Server:** `./gradlew :26.2:runServer` (dedicated server with the mod; fresh world, seed `orebit`,
  creative default game mode, peaceful, `online-mode=false`).
- **Client:** `./gradlew :26.2:runClient --args="--quickPlayMultiplayer 127.0.0.1:25565"` (player name
  `Dev`, so the bot is `Dev_bot`). Orebit is server-side only, so the client is plain Fabric.
- **World state:** `/time set 1000`, `/weather clear`, time/weather/mob-spawning gamerules frozen.
- **Driving:** `/bot ...` commands were typed into the real chat box by script; the camera was placed
  with `/tp ... facing entity Dev_bot` from the server console, and F2 was pressed by script.

Things in the pictures that are **not** Orebit, so nobody mistakes them for mod features:

- The coordinate readout in the top-left corner is vanilla's debug overlay (it was already enabled
  in this dev profile). It is handy for matching a shot to the command coordinates below.
- "Saved screenshot as ..." chat lines are vanilla's reply to F2.
- The first-person arm, hotbar and the occasional hovering viewpoint are the observing player
  (creative mode, flying).

Staging that was done, stated plainly:

- `/tick rate 5` (or 8) was used during shots 13-15, 20-22, 28-29 to slow the game so a mid-action
  frame could be caught. It changes speed only, not behaviour.
- The two grey stone-brick platforms in shots 10-14 were placed with `/fill` as targets. Every
  cobblestone block in those shots was placed by the bot.
- The bot was handed a diamond pickaxe, shovel and axe with `/give` before shot 15.
- Shots 18 and 19 (inside the tunnel) use a Night Vision effect on the observing player; without it
  the tunnel is too dark to see.
- In shot 27 the dropped log stack was moved onto the player with a command so it would be picked
  up. In shot 33 the player was simply standing next to the drop and picked it up normally.

## Files

| File | Command run | What is happening |
|---|---|---|
| `01-spawn-command-typed.png` | `/bot spawn` (typed, not yet sent) | Chat box open with the command. The bot had been killed first (`/kill Dev_bot`, visible as "Dev_bot was killed"), so no bot is in the world. |
| `02-spawn-bot-standing.png` | `/bot spawn` | Replies "Dev_bot joined the game" and "Bot respawned."; the bot stands next to the player. (Normally the bot spawns automatically when its owner joins; `/bot spawn` is the recovery command.) |
| `03-chat-replies-and-refusals.png` | `/bot stay`, `/bot spawn`, `/bot gather unobtainium 3`, `/bot find diamond`, `/bot mine ~ ~40 ~` | Chat history with one reply per command: "Bot will stay here."; the **refusal** "Your bot is alive and well."; the **error** "unknown output 'unobtainium' (try: cobblestone, stone, iron, ...)"; the `find` table of nearest diamond regions; "Bot mining ..." / "[bot] mined ...". The tall cobblestone column behind the bot is what it built to reach the block 40 above it. `/bot report` is typed, not yet sent. |
| `04-report-and-command-suggestions.png` | `/bot report`, then `/bot ` typed | The resource "compass" table (near / mid / far / global counts per resource) and vanilla tab-completion listing the `/bot` subcommands. |
| `05-walking-uneven-ground-a.png` | `/bot goto -30 67 -130` | Reply "Bot heading to -30 67 -130."; the bot running along sand terraces. |
| `06-walking-uneven-ground-b.png` | (same journey, ~4 s later) | Further along, stepping up the terraces between cacti. It reached the goal, 82 blocks away, in under 25 s. |
| `07-water-crossing-swimming-a.png` | `/bot goto 0 64 10` | Reply in chat; the bot wading into the bay from the north shore. |
| `08-water-crossing-swimming-b.png` | (same journey) | The bot swimming submerged (prone sprint-swim) across the bay. |
| `09-water-crossing-arrived.png` | (same journey) | The bot standing on the far shore at the goal, about 66 blocks from where it started, roughly 30 s later. |
| `10-pillaring-up-a.png` | `/bot goto 11 72 15` | Goal is the top of a floating platform 6 blocks above the sand. The bot has just placed its first cobblestone block. |
| `11-pillaring-up-b.png` | (same journey) | The bot on top of the cobblestone pillar it built, about to step across to the platform. |
| `12-pillaring-up-arrived.png` | (same journey) | The bot standing on the platform; the pillar it left behind is in the foreground. The whole climb took a few seconds. |
| `13-bridging-gap-a.png` | `/bot goto 21 72 15` | Goal is a second platform across a 7-block gap. The bot is laying cobblestone outwards from the first platform. |
| `14-bridging-gap-b.png` | (same journey) | The bot bridged four blocks and is caught mid-air jumping the remaining gap to the second platform. |
| `15-mining-staircase-start.png` | `/bot goto 34 50 30` | Goal is a cell 15 blocks underground. The bot is digging down into the sand; the opening it has cut is visible around it. |
| `16-mining-staircase-result-from-entrance.png` | (after arrival) | The tunnel mouth seen from the surface. |
| `18-mining-staircase-looking-down.png` | (after arrival) | Inside the result: a one-wide staircase the bot dug from y=64 down to y=50, looking down it. Night Vision on the observer. |
| `19-mining-tunnel-bot-at-goal.png` | (after arrival) | The level tunnel at the bottom, with the bot standing at the goal cell. Night Vision on the observer. |
| `20-gather-command-typed.png` | `/bot gather wood 6` (typed, not yet sent) | Chat box with the gather command. |
| `21-gather-wood-chopping-a.png` | `/bot gather wood 6` | The bot standing on cobblestone it placed, swinging a diamond axe at an acacia trunk under the canopy. The lower trunk is already gone. |
| `22-gather-wood-chopping-b.png` | (same task) | Earlier in the same task: the bot under the cut trunk, reaching up for the next log. |
| `23-gather-wood-heading-back.png` | `/bot gather wood 3` (the first run) | Chat shows "gathering wood x3...", "got 3 wood - heading back."; the bot is running back to where the command was issued, axe in hand. This whole run took about 6 s. |
| `24-gather-wedged-hopping-under-canopy.png` | (the `wood 6` run) | **A failure.** After 4 of the 6 logs the bot stopped making progress and hopped in place under the canopy for over 40 s until `/bot stay` was sent. See "What did not work". |
| `25-handover-drop-wood.png` | `/bot here`, `/bot stay`, `/bot drop wood` | Replies "Bot teleported to you.", "Bot will stay here.", "dropped 7 items (wood)". This is how the bot hands items over: it tosses them on the ground. |
| `26-handover-logs-on-ground.png` | (after the drop) | The dropped acacia log stack lying on the sand in front of the bot. |
| `27-handover-logs-in-player-hotbar.png` | (after pickup) | The player's hotbar now holds the 7 acacia logs. |
| `28-debug-overlay-path-particles-a.png` | `/bot debug on`, `/bot goto -30 67 -130` | The mod's debug overlay, drawn with particles, just after the journey starts. |
| `29-debug-overlay-path-particles-b.png` | (same journey) | The clearest view of the overlay: the red line is the bot's current block-level path, the white dotted line is the coarse region route, the coloured vertical beams are waypoint markers. Chat shows the debug progress lines ("[bot] moving to S2/8 ..."). |
| `30-diagnostics-stats.png` | `/bot stats`; `/bot probe -30 66 -130` typed | The journey statistics table (searches, partial paths, replans, distance, route efficiency). Note the "expansions total / max" values (4295017342 / 2147483647) look like a counter overflow rather than real counts. |
| `32-gather-iron-returned.png` | `/bot config reload`, `/bot find iron`, `/bot gather iron 3`; `/bot drop iron` typed | Full chat history of an underground ore run: the config-reload echo, the `find iron` table, "gathering iron x3...", "Dev_bot has made the advancement [Stone Age]", "got 3 iron - heading back.", "back with 3 iron." The bot went about 55 blocks away and down to y=31, then walked back, in a little over 2 minutes. |
| `33-handover-raw-iron-dropped.png` | `/bot drop iron` | Reply "dropped 3 items (iron)"; the 3 raw iron are in the player's hotbar next to the logs, with vanilla's "New Recipe(s) Unlocked" toast. |
| `orebit.properties` | (none) | The config file exactly as the mod generated it on first server start (`<server dir>/config/orebit.properties`). This is the file a server owner edits; `/bot config reload` applies changes. |
| `game-log-gather-wood.txt` | `/bot gather wood 3`, then `/bot gather wood 6` | 27 lines of the server log covering the two wood-gathering runs (debug off): path searches with timings, the blocks broken, and the per-journey `NAVSTATS` summaries. Only the timestamped lines are kept; the indented per-search candidate dumps between them are left out. |

The "wow" moments, in my judgement: shot 14 (the bot builds a bridge only as far as it needs to and
jumps the rest), shot 29 (the planner's route drawn in the world), and shot 32 (one typed command
sends the bot underground for ore and it comes back with it).

## What did not work or does not exist

- **LLM / natural-language commands: not implemented.** There is no shot of it because there is
  nothing to run. The natural-language pipeline exists in this repo only as design notes; the only
  way to command the bot today is the `/bot` command.
- **No custom screen or HUD.** The mod is server-side and draws no GUI. Its only visuals are chat
  replies and the particle overlay from `/bot debug on` (shots 28-29).
- **No chest or inventory screen for the bot.** There is no command that shows the bot's inventory
  or stores items in a chest. Hand-over is `/bot drop ...` (shots 25-27, 33).
- **The second wood run stalled** (shot 24): asked for 6 logs, the bot collected 4 and then hopped
  in place until told to stop. The first run (3 logs) and the iron run completed normally.
- **No mid-dig shot from inside the tunnel.** One attempt put the camera inside a block and was
  discarded; the dig is shown at its start (15) and as the finished result (16, 18, 19).
- Not attempted: `/bot follow`, `/bot roam`, `/bot craft`, `/bot farm`, `/bot build`, combat.
