# Explainer screenshots (second set, `p*` and `x-*` files)

Real, unedited in-game captures taken 2026-12-12 for the explainer PDF. The earlier numbered set
(`01-…` to `33-…`) is still in this folder and is described in `README-first-set.md`.

## Applies to every shot

| | |
|---|---|
| Minecraft / loader | **26.2**, **Fabric** (fabric-loader 0.19.3, fabric-api), JDK 25 |
| Source | branch **`main`**, commit **`01534b6`** (the developer's local `main`; it is newer than this branch's base commit and is not published here). No source file was changed. |
| Mod jar | `orebit-1.0.0+26.2.jar`, built with `./gradlew :26.2:buildAndCollect` |
| How the game was started | `./gradlew :26.2:runServer` (with an external Gradle init script that only moves the server's working folder) and `./gradlew :26.2:runClient --args="--quickPlayMultiplayer 127.0.0.1:25565"` |
| Player / bot | `Dev` (operator, creative, usually hovering) / `Dev_bot` |
| Picture | 1920x1080, GUI scale 3, Particles: All, F2 screenshots, HUD visible |
| World | seed `orebit`, `/time set 1000`, `/weather clear`, time/weather/mob-spawning gamerules frozen, Peaceful (except the fight shot) |
| Orebit config | generated defaults (`config/orebit.properties`), except where a shot says otherwise |

**Differences from the brief that apply to all shots**

- **Not a single-player world.** The game ran as a dedicated dev server on localhost with the dev
  client joined to it. This let helper commands (camera placement, giving items, building props,
  slowing the clock) go through the server console instead of the chat box, so the chat in every
  picture contains only what a player typed and what the bot answered. The server address is not
  visible in any picture.
- **Camera** was placed with `/tp Dev … facing …` from the server console.
- **Slow motion.** Where noted, `/tick rate N` (N between 1 and 5) was set for the moment of the
  picture so a mid-action frame could be caught. It changes speed only.
- "Typed command and reply" shots were made as the brief says: run the command, press T, press
  Up, press F2.
- "Saved screenshot as …" lines in a few pictures are vanilla's reply to F2. The "New Recipe(s)
  Unlocked" toast in the swim shots is vanilla too.
- Leftovers from earlier takes (thin cobblestone pillars, a plank shaft, a hut) are visible in the
  background of some desert shots. They were all built by the bot or as props for other shots.

## Shots

Replies are quoted exactly as they appeared in chat.

| # | File | Commands typed in chat | Settings / staging | Bot's chat reply | Differences |
|---|---|---|---|---|---|
| 1 | `p02-follow.png` | `/bot follow` | Savanna; `/tick rate 4` for the frame | `Bot is now following you.` | none |
| 2 | `p03-mods-folder.png` | none | Windows File Explorer showing a `mods` folder that holds only the built jar, selected | n/a | The folder is a **staged copy** (`C:\Users\Public\orebit-demo\.minecraft\mods`), made so no account name or other file is on screen. The picture is a capture of that one window, cropped to remove the navigation pane. |
| 3 | `p03-spawn.png` | `/bot spawn` | Bot alive, standing | `Your bot is alive and well.` | none |
| 4 | `p04-gather-1-ask.png` | `/bot gather iron 5` | Bot holds a stone pickaxe. The stone outcrop with six exposed iron ore blocks was **placed by command** as a prop. `/tick rate 4` | `gathering iron ×5…` | none |
| 5 | `p04-gather-2-dig.png` | `/bot debug on`, `/bot gather iron 5` | Same outcrop, ore refilled; `/tick rate 3` | `Bot debug ON.` / `gathering iron ×5…` / `[bot] moving to S1/1 (-7,8,-5)` | Crack marks, orange flames on the chosen ore and red route dots are all visible. A blue column (doorway marker) is also in frame. |
| 6 | `p04-gather-3-got.png` | `/bot gather iron 5` | Debug off; `/tick rate 2` after the line appeared | `got 5 iron — heading back.` | Separate run from shot 5 (ore refilled each time). The whole gather takes about 10 s. |
| 7 | `p04-gather-4-back.png` | (same run as 6) | | `back with 5 iron.` | none |
| 8 | `p04-find-report.png` | `/bot find iron`, `/bot report`, then T | | The report table: header row `resource near mid far global`, then 17 resource rows (sandstone … obsidian) | **Chat holds only 20 lines at this GUI scale**, so the `find` lines have scrolled off here. See next row. |
| 8b | `p04-find-report-b.png` | (same, then Page Up) | | `nearest iron (5) — coords are the 16³ region CENTRE, not the ore cell:` and five `iron x~N in region @ … [LIVE: N exact, nearest …]` lines, then the first lines of the report | Extra file, added so the `find` numbers are readable. |
| 9 | `p07-probe.png` | `/bot probe -114 68 -70` | Observer standing on plain stone (the prop outcrop); chat scrolled to the top of the reply with Page Up | `probe (-114,68,-70) as FLOOR cell:` / `cell: built navtype=1 standable=true passable=false damaging=false transitSlow=none climbable=false portal=false protected=false hardness=8 breakable=true` / `flags=0xc headroom=jump CLEARABLE_HAZARD=false SLOW_TRANSIT=false RISKS_GRAVITY=false HAS_FLUID_NEIGHBOR=false` / two `body y+N:` lines / `bodyTransitCost(flags-gated)=0.0` / `caps: …` / `protectedBlocks: …` | The reply ends with the full protected-blocks list (about 55 more wrapped lines), which continues below the visible area. |
| 10 | `p09-stairs.png` | `/bot goto 48 94 170` | Natural terraced hill; `/tick rate 5` | `Bot heading to 48 94 170.` | none |
| 11 | `p09-ladder.png` | `/bot goto -5 72 20` | Shaft of oak planks 3x3x8 with a ladder inside, placed as a prop. The side facing the camera is **glass** so the bot can be seen (glass is protected too). `/tick rate 3` | `Bot heading to -5 72 20.` | The bot climbed the ladder to the top and did not dig or pillar. |
| 12 | `p09-pillar.png` | `/bot goto -28 76 -126` (bot started at y=66) | Flat sand | `Bot heading to -28 76 -126.` (not in frame) | Chat is empty in this picture; it was taken after the climb finished. |
| 13 | `p09-sprint-swim.png` | `/bot goto 0 64 10` | Bay about 50 blocks wide; camera under water; `/tick rate 4` | `Bot heading to 0 64 10.` (not in frame) | Head-on underwater view; it is dim, as it is in game. |
| 13b | `p09-sprint-swim-b.png` | (same crossing) | Camera at the waterline | | Extra file: side view of the bot lying flat just under the surface. |
| 14 | `p10-route-dots.png` | `/bot debug on`, `/bot goto 48 94 170` | Same hill as shot 10, from the side; `/tick rate 4` | `Bot debug ON.` / `Bot heading to 48 94 170.` / `[bot] moving to S3/3 (3,9,10)` | The bot is small (lower right). Also in frame: a white dotted line and an orange column from the region overlay, and a blue column. |
| 15 | `p11-tower.png` | `/bot debug on`, `/bot goto -34 97 -132` (bot started at y=67) | Flat sand; `/tick rate 3` | `Bot debug ON.` / `Bot heading to -34 97 -132.` / `[bot] moving to S2/2 (-3,10,-9)` | none. Red dots run straight up above the bot; ground visible. |
| 16 | `p12-skeleton.png` | `/bot goto -190 65 -128` (debug still on) | 146 blocks over desert and savanna; `/tick rate 3` | `Bot heading to -190 65 -128.` / `[bot] moving to S2/8 (-5,8,-8)` | Visible: green column, white connector line, one orange column in the distance, one blue column, red route. **No white columns** for later regions: the particles are only sent near the observer, and the later regions were farther away. |
| 16b | `p12-skeleton-b.png` | (same journey, a few seconds later) | Higher camera | adds `[bot] moving to S5/8 (-8,8,-8) [digging through to buried crossing]` | Second view as allowed by the brief. Fewer markers in frame than the first. |
| 17 | `p14-pillar-1-jump.png`, `p14-pillar-2-place.png`, `p14-pillar-3-land.png` | `/bot goto -22 78 -114` | Fixed camera; `/tick rate 1`, frames taken about one game tick apart; chat cleared between frames | `Bot heading to -22 78 -114.` (not in frame) | One pillar step (y 70 to 71): feet in the air above the old block / new block placed under it, arm coming down / standing on it. An older pillar is in the background. |
| 18 | `p14-dig.png` | `/bot mine 2 65 6` | Stone wall placed as a prop; stone pickaxe; `/tick rate 3` | `Bot mining 2 65 6.` (then `[bot] mined (2,65,6)` after the frame) | Crack marks are visible but partly behind the pickaxe. |
| 19 | `p16-farm.png` | `/bot farm` | 9x9 hydrated farmland with a water block in the middle and wheat (ripe and unripe rows), placed by command. Bot given an iron hoe and 16 wheat seeds and put in the field. | `farming around 12,63,14…` / `farm: harvested 53, planted 53, tilled 0 — watching the farm.` | Between the two lines the bot also printed four `[bot] path blocked — invalidating a region crossing and rerouting.` lines. They are in the picture. |
| 19b | `p16-farm-working.png` | `/bot farm` (first run) | | `farming around 12,63,14…` and vanilla's `Dev_bot has made the advancement [A Seedy Place]` | Extra file: the bot mid-harvest. |
| 20 | `p16-build.png` | `/bot build house -6 64 4` | `orebit-schematics/house.litematic` in the server folder: an **original** 5x4x5 hut (71 blocks) generated for this purpose; a copy is in this folder. Bot given 64 oak planks, 16 cobblestone, 8 glass. | `building 'house' (71 blocks) at -6,64,4…` | The whole build takes about 6 s, so "half finished" is one frame taken 3 s in. |
| 20b | `p16-build-done.png` | (same) | | `build done — placed 71, cleared 0.` | The bot is inside the hut (name tag visible through the wall). |
| 21 | `p16-craft.png` | `/bot craft torch 8` | Bot given 8 coal, 8 sticks, 4 oak planks | `crafting torch ×8…` / `crafted 8 torch.` | The bot was still holding the stone pickaxe from the previous shot. |
| 22 | `p16-fight.png` | none (the zombie was summoned from the server console) | `survival.takesDamage=true`, `combat.defend=true`, config reloaded; iron sword; `/time set 14000` (night); difficulty Normal; one zombie; observer in creative; `/tick rate 5`. **takesDamage was set back to false afterwards.** | `[bot] defending myself — Zombie!` | The bot is striking the zombie (zombie flashes red). The chat also carries five "Saved screenshot" lines because this is the sixth frame of a burst. It is night, so the picture is dark. |
| 22b | `p16-fight-b.png` | (same fight, earlier frame) | | same line | Extra file: the zombie approaching, cleaner chat. |
| 23 | `p16-roam.png` | `/bot roam 64` | Savanna with small ledges | `Bot is off exploring (within 64 blocks, and it won't walk off any ledges). Use /bot stay or /bot follow to call it off.` / `roaming to (-93,68,-140) (58m from where I started).` / `roaming to (-46,67,-155) (29m from where I started).` | The bot is at the right edge of the frame; it ran past the camera. |
| 24 | `x-trace-files.png` | `/bot trace -30 67 -128` (run from the server console as `Dev`) | | `A* trace (start=bot, goal=(-30,66,-128)) written to baseline=40 expansions → orebit-trace.txt   |   region-heuristic=131 expansions → orebit-trace-region.txt  (field pillar=45.79/blk vs stand-in 2.29)` | **Not an editor.** The first 30 lines were printed in a plain terminal window and that window was captured. Long lines wrap, so the picture shows roughly lines 13 to 30. The files themselves are here: `orebit-trace.txt`, `orebit-trace-region.txt`, and `orebit-region-trace.txt` (from `/bot rtrace`). |
| 25 | `x-verbose.png` | `/bot debug verbose on`, `/bot goto 0 64 10`, then T | Bay crossing; `/tick rate 4` | `Bot debug verbose ON — announcing the executing movement + medium per change.` (scrolled off), then many `[bot] seam: k=…` lines, `[bot] drive: SEAM-PAUSE (holding centered at terminal step 8)` and `[bot] swim STAND->PRONE sprint=true inWater=true underWater=true vy=-0.014 move=StartSprintSwim steered=true` | Verbose prints far more than the movement name; most lines are `seam:` progress lines. |

## Missing or different, in short

- Nothing on the list is missing.
- Not single-player (dedicated local server); see top.
- Shot 2 is a staged folder; shot 24 is a terminal window, not an editor.
- Shot 8 needed a second picture because chat shows 20 lines.
- Shot 12 has no chat; shots 13 and 17 do not show the `goto` reply.
- Shot 16 shows no white "later" columns.
- Shot 22's chat has extra screenshot lines and the scene is dark.
- Props placed by command: iron-ore outcrop (4-7, 9), ladder shaft (11), stone wall (18), wheat field (19). Items were given to the bot by command.
