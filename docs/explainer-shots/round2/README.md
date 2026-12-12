# Explainer screenshots, round 2 (`r*` files)

Real, unedited in-game captures taken 2026-12-12. Nothing in the parent folder was changed.

## Applies to every picture

| | |
|---|---|
| Minecraft / loader | **26.2**, **Fabric** (fabric-loader 0.19.3, fabric-api), JDK 25 |
| Source | branch `main`, commit **`01534b6`** (the developer's local `main`, newer than this branch's base `1a1e3ba` and not published here). No source file was changed. |
| Mod jar | `orebit-1.0.0+26.2.jar` (`./gradlew :26.2:buildAndCollect`) |
| Start | `./gradlew :26.2:runServer` (an external Gradle init script only moves the server's working folder) and `./gradlew :26.2:runClient --args="--quickPlayMultiplayer 127.0.0.1:25565"` |
| World | **new, empty world** for this round (seed `orebit`, so the same terrain as before but none of the old towers), `/time set 6000` (noon), `/weather clear`, time/weather/mob-spawning frozen, Peaceful except r08 |
| Observer | `Dev`, **spectator mode** (no arm, no hotbar, no crosshair) except r16 |
| Picture | 1920x1080, GUI scale 3, Particles: All, F2, HUD on, coordinate overlay off, locator bar off (`/gamerule locator_bar false`) |
| Orebit config | generated defaults, except r08 |
| Chat | cleared with F3+D before each scene; one F2 per cleared chat, so no "Saved screenshot" lines |

How it was driven, as in the earlier sets: a dedicated dev server on localhost with the dev client
joined (not a single-player world). `/bot ...` commands shown in a picture were typed into the real
chat box. Camera placement (`/tp Dev ... facing ...`), props, item hand-outs and `/tick rate` went
through the server console, so they never appear in chat. The camera was aimed beside the bot, not
at it. Where a scene was repeated to get a better frame, only the last take was kept.

## Files

Replies are quoted exactly. "Slow" means `/tick rate N` was set for the moment of the picture.

### A. The plan drawn in the world (`/bot debug on`)

| File | Typed in chat | Chat reply in the picture | Staging / settings | Different from the brief |
|---|---|---|---|---|
| `r01-route-hill.png` | `/bot debug on`, `/bot goto 48 94 170` | `Bot debug ON.` / `Bot heading to 48 94 170.` / `[bot] moving to S3/3 (3,9,10)` | Natural terraced hill, bot starts at its foot (y=71), goal on top (y=94, about 38 blocks away). Slow (5). | The red line runs from the bot up the slope; its last part passes behind a ridge near the top. The bot is small because the shot is about the route. Also visible: green, blue and orange columns and the white dotted line. |
| `r02-two-maps.png` | `/bot goto -30 66 -215` (debug still on) | `Bot debug ON.` / `Bot heading to -30 66 -215.` / `[bot] moving to S3/8 (-2,8,-8)` | 145 blocks over open desert. Camera 15 blocks up and 12 behind the bot. Slow (5); best of five frames. | All five colours are in one picture: red line, white dotted line, green column (bottom right), orange column (centre, far), blue column (next to the bot). The red line is shown as far as the current search window reaches (about 20 blocks); it does not run the whole 145 blocks. The desert is not perfectly flat. |
| `r02-two-maps-b.png` | (same journey, about 60 blocks in) | `[bot] moving to S7/8 (-2,8,-12) [digging through to buried crossing]` | Side view. Slow (5). | Shows two blue columns, a green and an orange column in the distance, the white line and the red line. The red line has a short gap where it dips behind a ledge. |
| `r03-tower-a.png` | `/bot goto -32 98 -168` (bot at y=68) | `Bot heading to -32 98 -168.` / `[bot] moving to S2/2 (-2,10,-11)` | Open flat sand. Fixed camera. Slow (5). | Bot 8 blocks up. The red line is **not straight**: the planned route steps sideways twice on the way up. The white, green, orange and blue markers of the region route are also in view. |
| `r03-tower-b.png` | (same climb) | none (chat cleared) | Same camera. Slow (5). | Bot 25 blocks up, close to the top; the finished tower shows the two sideways steps. |
| `r04-ore-target.png` | `/bot gather iron 3` (debug on) | `gathering iron ×3…` | A stone wall (4x3x6) with a row of five iron ore blocks, placed with `/fill` on open savanna. Bot given a stone pickaxe. Slow (3). | Bot swinging, orange flames on the chosen ore, red route line on the ground, blue column behind. **The crack marks are hidden behind the flames** from this close; three takes from other angles showed them only with the bot much smaller. |

### B. The other jobs (debug off)

| File | Typed in chat | Chat reply in the picture | Staging / settings | Different from the brief |
|---|---|---|---|---|
| `r05-farm.png` | `/bot farm`, then T | `farming around -8,67,-104…` / `farm: harvested 53, planted 52, tilled 0 — watching the farm.` | 9x9 hydrated farmland with a water block in the middle, 53 ripe wheat and 27 unripe, placed with `/fill` flush with a flattened sand pad. Bot given an iron hoe and 16 seeds and put in the field. | Taken after the pass: all wheat is freshly replanted (the ripe rows are gone because the bot harvested them). A single cobblestone block behind the field was placed by the bot during the run. See "What went wrong" for two earlier attempts. |
| `r06-build-half.png` | `/bot build house -12 68 -108` | `building 'house' (71 blocks) at -12,68,-108…` | `orebit-schematics/house.litematic` in the server folder: an original 5x4x5 hut generated for this purpose (copy in this folder). Bot given 64 oak planks, 16 cobblestone, 8 glass. Slow (4) for the frame. | The whole build takes about 5.5 s; this is 2.6 s in (first layer done, bot standing on it). |
| `r06-build-done.png` | (same) | `build done — placed 71, cleared 0.` | Same camera. | The bot is inside the hut; its name tag shows through the wall. |
| `r07-craft.png` | `/bot craft torch 8`, `/bot craft stone_pickaxe 1`, then T | `crafting torch ×8…` / `crafted 8 torch.` / `crafting stone_pickaxe ×1…` / `crafted 1 stone_pickaxe.` | Bot given 8 coal, 16 sticks, 8 oak planks, 3 cobblestone. A crafting table was placed with `/setblock` three blocks from the bot. | Torches need no table. The pickaxe does; the bot used the table that was already there (it stood within reach and did not have to walk). The bot holds the coal it was given, not the pickaxe. |
| `r08-fight.png` | none (zombie summoned from the server console) | `[bot] defending myself — Zombie!` | `survival.takesDamage=true`, `combat.defend=true`, `/bot config reload`; iron sword; `/time set 18000`; `/difficulty easy`; `/summon zombie` 6 blocks from the bot; **Night Vision on the observer**; slow (5). Afterwards takesDamage=false, reload, Peaceful, noon, effect cleared. | Taken at the moment the bot's hit landed: the zombie flashes red and the sword trail is visible. |
| `r09-roam.png` | `/bot roam 64`, then T | `Bot is off exploring (within 64 blocks, and it won't walk off any ledges). Use /bot stay or /bot follow to call it off.` / `roaming to (114,68,157) (61m from where I started).` / `roaming to (107,62,107) (59m from where I started).` | Hilly desert by the terraced hill. Slow (4). | The bot still carries the sword from r08. |

### C. Smaller gaps

| File | Typed in chat | Chat reply in the picture | Staging / settings | Different from the brief |
|---|---|---|---|---|
| `r10-ladder.png` | `/bot goto -2 77 -112` | `Bot heading to -2 77 -112.` | Open-front shaft of oak planks, 9 high, with a 9-block ladder, placed with `/fill`. Slow (3). | The bot is about one sixth of the picture height so the whole shaft fits. It climbed the ladder to the top without digging or placing blocks. |
| `r11-probe.png` | `/bot probe 1 67 -95`, then T and Page Up | `probe (1,67,-95) as FLOOR cell:` / `cell: built navtype=1 standable=true passable=false damaging=false transitSlow=none climbable=false portal=false protected=false hardness=8 breakable=true` / `flags=0xc headroom=jump CLEARABLE_HAZARD=false SLOW_TRANSIT=false RISKS_GRAVITY=false HAS_FLUID_NEIGHBOR=false` / `body y+1: …` / `body y+2: …` / `bodyTransitCost(flags-gated)=0.0` / `caps: takesDamage=false costPerHitpoint=100.0 canBreak=true canPlace=true allowUnbreakable=false maxNodes=10000 greedyWeight=2.0` / `protectedBlocks: …` | 3x3 stone slab set into the sand; bot standing on it. | The reply ends with the full protected-blocks list (about 55 more wrapped lines). Only its first four lines fit; everything before it is readable. |
| `r12-swim.png` | `/bot goto 0 64 10` | none (chat cleared) | Bay crossing, camera under water beside the bot. **Night Vision on the observer.** Slow (2). | Bot lying flat, seen from the side, about 2 blocks under the surface. |
| `r13-pillar-1.png`, `-2`, `-3` | `/bot goto -15 78 -100` | none (chat cleared between frames) | Close fixed camera, `/tick rate 1`, three consecutive frames of one step (y 71 to 72). | 1: at the top of the jump, clear gap under the feet. 2: new block placed, bot coming down onto it, arm out. 3: standing on it, looking down. |
| `r14-refusal.png` | `/bot come` | `I can't find a way to reach you.` | Bot shut into a hollow bedrock box (3x3x3 inside) placed with `/fill … bedrock hollow`; observer 7 blocks outside. | **Which message:** "I can't find a way to reach you." (not the "walled off" one). **After how long:** about 1 second. In that second the bot first printed about a dozen lines `[bot] path blocked — invalidating a region crossing and rerouting.`; four of them are in the picture above the refusal. The bot cannot be seen (it is inside); its name tag shows through the wall. |
| `r15-report.png` | `/bot report`, then T | header row `resource near mid far global` and all 17 resource rows (sandstone … obsidian) | Camera pointed at empty scenery. | The reply is 22 chat lines and the chat window shows 20, so the first two intro lines are cut off here. |
| `r15-report-b.png` | (same, then Page Up) | `Resource knowledge around you — near/mid/far = within ~64/512/8192 blocks (full depth); global = everything explored anywhere, and it PERSISTS across restarts. Counts approximate.` then the header and 15 rows | | Extra file with the first lines; the last two rows (amethyst, obsidian) are cut off instead. |
| `r16-follow.png` | `/bot follow` | `Bot is now following you.` | Observer in **survival** mode, front third-person view (F5 twice), walking. | The observer walks **diagonally** (forward + strafe left). Walking straight, the bot runs exactly behind the observer and is hidden in this view. Hearts, hunger bar and hotbar are visible because of survival mode. |
| `r17-mods-folder.png` | none | n/a | Windows File Explorer, one window captured and cropped to remove the navigation pane. | The folder is a **staged copy** (`C:\Users\Public\orebit-demo\.minecraft\mods`) holding only the built jar, so no account name or other file is on screen. |

### D. Files

| File | Command | Reply |
|---|---|---|
| `r18-trace/orebit-trace.txt`, `r18-trace/orebit-trace-region.txt` | `/bot trace -30 66 -215` (run as `Dev` from the server console) | `A* trace (start=bot, goal=(-30,65,-215)) written to baseline=17 expansions → orebit-trace.txt   |   region-heuristic=103 expansions → orebit-trace-region.txt  (field pillar=45.79/blk vs stand-in 2.29)` |
| `house.litematic` | | The schematic used for r06. |

## What went wrong on the way (for the author)

- **Farming next to uneven ground.** The first two r05 attempts used a field dug into a natural
  slope. In the first the bot finished (`harvested 53, planted 53`) but printed
  `[bot] path blocked — invalidating a region crossing and rerouting.` about 30 times. In the
  second it left the field, printed the same line for four minutes and never reported a tally;
  the server log shows `step FAILED (validity envelope) Ascend … holding`. The kept picture is
  from a third run on a flattened pad, which took 21 s.
- **r14** produced about a dozen "path blocked" lines before the refusal, and the "walled off" wording did
  not appear.
- **r03**: the planned straight-up route contains two one-block sideways steps.

## Missing or different, in short

- Nothing on the list is missing.
- r04: crack marks not visible (behind the flames).
- r10: bot smaller than a quarter of the height.
- r15: needs two pictures to show everything.
- r16: observer walks diagonally, survival HUD visible.
- r14: second message variant, after about 1 s, with extra lines above it.
- r02: red line covers only the current window, not the whole route.
- r17: staged folder.
