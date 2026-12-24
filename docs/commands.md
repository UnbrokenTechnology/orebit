# Commands

Orebit is driven by a single `/bot` command with a handful of subcommands. Each bot
belongs to the player who spawns it and answers only to its owner. The verbs are
deliberately small — most of what the bot *does* comes from the
[pathfinding](pathfinding.md) and [world-edit](world_edits.md) machinery reacting to a
simple goal, not from an elaborate command grammar.

## The everyday verbs

| Command | What it does |
|:--------|:-------------|
| `/bot spawn` | Respawn a dead or missing bot. Your bot is spawned for you automatically when you join, so this is the recovery hatch — it refuses while a live bot already exists. Inventory is lost exactly as it would be on a rejoin. |
| `/bot follow` | Follow you around, keeping pace and pathing over whatever terrain you cross. |
| `/bot come` | Path to a spot beside you once, then stop. |
| `/bot goto <x> <y> <z>` | Path to exactly this block, and stop only once standing in it. |
| `/bot stay` | Hold position — stop following or pathing. |
| `/bot roam [radius]` | Send the bot off to explore by itself. It picks a random spot nearby, walks there, and picks another — always preferring the ones that take it *further* from where you set it loose, so it works its way outward instead of pacing in circles. `[radius]` (default 512 blocks) is how far from that starting point it may get; once it reaches the edge it prowls around the rim. It keeps going until you call it off with `/bot stay` or `/bot follow`. **It will not walk off a cliff** — see below. |
| `/bot here` | The escape hatch: **teleport** the bot to you and resume following. For when pathfinding genuinely can't reach — a sealed area, a gap it can't yet bridge — rather than an everyday recall. |
| `/bot mine <x> <y> <z>` | Dig out one named block. The bot stops where it is and mines that coordinate the way a player does — best tool equipped, arm swing, the crack overlay building over the real number of ticks, then a survival break with proper drops. It does **not** path to the block first, so aim it at something already within reach. (Coordinates accept `~` relative form, like vanilla commands.) |
| `/bot find <resource> [minCount]` | Report the nearest known spots for a resource — see [Finding & Gathering](gathering.md). `<resource>` tab-completes; the optional `[minCount]` only reports regions holding at least that many. |
| `/bot gather <resource> [count]` | Go get it: find, path, mine, and come back with the goods. |
| `/bot drop <what>` | Toss items on the ground for you to pick up. `<what>` tab-completes: `all`, `resources` (ores/ingots/gems/logs), `tools`, `trash` (everything that isn't a resource, tool, or armor), or a specific resource name (`iron`, `diamond`, `gold`, `wood`, …). Dropped items get a short pickup delay so the bot doesn't vacuum them back. |
| `/bot craft <item> [count]` | Craft from what the bot is carrying. `<item>` tab-completes to everything it knows how to make (the game's own recipe book); `[count]` is the number of *result* items you want — a single plank craft yields four toward it. Small (2×2) recipes happen on the spot; a big (3×3) recipe sends the bot to a nearby crafting table — or it places one of its own and reclaims it afterward. See [Crafting configuration](configuration.md#crafting--how-bot-craft-handles-recipes-that-need-a-crafting-table). |
| `/bot farm` | Tend the farm around where the bot stands: harvest every fully-grown crop, sweep up the drops, replant, seed bare farmland, and — carrying a hoe — till fresh ground by water. Like `follow`, it's a standing job: the bot reports its tally ("farm: harvested 8, planted 9, tilled 2 — watching the farm."), then stays and watches the fields, harvesting crops as they ripen until you give it another order. Immature crops are never touched. See [Farming configuration](configuration.md#farming--how-bot-farm-tends-the-fields). |
| `/bot build <name> <x> <y> <z>` | Build a Litematica schematic anchored at the given corner. Drop `.litematic` files into `orebit-schematics/` in the server folder (created on first use) — `<name>` tab-completes from there. The bot builds bottom-up from its real inventory with the schematic's exact block states, clears what's in the way (honest timed digs — your protected-blocks list always wins), and finishes with a report of anything it couldn't do, including a shopping list of missing materials. See [Building configuration](configuration.md#building--how-bot-build-executes-schematics). |
| `/bot report` | Dump the bot's resource knowledge (the "compass") as a table: each resource it has mapped, with approximate counts at a few scales — `near`/`mid`/`far` (within ~64 / ~512 / ~8192 blocks of **the bot**, full depth) out to `global` (everything it has **ever explored, anywhere** — even resources it walked past thousands of blocks away). The near/mid/far windows are boxes centered on the bot rather than readings of whichever fixed grid cell it happens to stand in, so the numbers stay steady as it moves a few blocks (no jump at the world origin). The table covers the dimension the bot is currently in. Big numbers show as `~2^n`. The whole census is [saved with the world](persistence.md), so it survives a server restart. See [Finding & Gathering](gathering.md). |
| `/bot config reload` | Re-read the bot's [configuration](configuration.md) from disk and apply it without a server restart (`reload` is the only subcommand today). It echoes back a few of the freshly-loaded values so you can see the change took. |

The bot is a real server-side player, so `follow` / `come` / `goto` are not teleports —
the bot walks, jumps, swims, climbs, bridges, and (if you let it) digs its way there,
paying honest survival costs the whole way. If it can't reach a goal it says so rather
than cheating its way over.

## Roaming won't step off a ledge

`/bot roam` is the one order that changes what the bot is *able* to do rather than just
where it's going: while roaming, the **Fall** movement — the deliberate step off an edge
into a free drop — is switched off entirely. Not "discouraged", not "limited to a safe
height": the route planner never produces one, so there is no drop off a cliff, off the
lip of a ravine, or off the rim of a floating island, no matter how survivable the landing
looks or how much of a detour the alternative is. An exploring bot you have to go fish out
of a hole isn't much use.

Everything else it can normally do, it still does while roaming. It jumps gaps (and a jump
may well land it lower than it took off), swims, climbs ladders and vines, bridges, steps
down single blocks, and digs if you've let it. So it isn't stuck on one plateau — it just
takes the way down that a careful player would take, and if a spot is *only* reachable by
jumping off something, it shrugs and goes somewhere else instead.

The destinations it chooses are always real ground it can already see: a standing spot in
terrain the bot has loaded, with room for its head, and not underwater. It never guesses at
a coordinate in chunks that haven't generated yet — the frontier moves outward on its own
as it travels. It also **proves it can get there before it sets off**, so it won't commit to
a spot on the far side of a drop it refuses to take.

That last part is what makes roaming work in awkward places. Put the bot on a small floating
island and every spot it can see is on the ground below, with nothing but a drop in between —
so it shortens its stride and looks closer to home instead. Keep shortening and eventually
the destinations land on the island itself, and the bot happily paces the island it's on.
If even that finds nothing — a bot marooned on a single block — it says so plainly and waits
where it is rather than pretending. Build it a bridge and it notices and carries on exploring
by itself; there's no timer to wait out.

## No verb for fighting

There is deliberately no `/bot fight`. Combat is a reflex, not a job: the moment a
hostile mob takes aim at the bot, it pauses whatever it was doing, draws the best weapon
it carries, and deals with the threat — then picks its task back up exactly where it left
off. It fights per-mob: creepers are knocked back out of fuse range before the hiss
finishes, skeletons are rushed down between arrows, and everything else gets timed,
full-strength swings. An invulnerable bot (the default) is never targeted by mobs in the
first place, so this mostly matters once you make the bot mortal — and
`combat.defend=false` turns it into a strict pacifist. See
[Combat configuration](configuration.md#combat--does-the-bot-defend-itself).

## Diagnostics

The interesting commands are the ones for *seeing why the bot did what it did*. Because
the bot's behaviour is entirely a product of the cost model — "every 'why did it swim
instead of taking the ladder?' is answered by the arithmetic" — the diagnostics expose
that arithmetic directly. These write to the server's run directory and are meant for
tuning and bug reports, not everyday play.

- **`/bot trace`** — stop the bot and run a single block-level search from where it
  stands to your position, logging *every* candidate position it considers and why each
  was accepted or rejected, to `orebit-trace.txt`. You can aim it without moving yourself:
  `/bot trace <x> <y> <z>` traces from the bot to that goal, and `/bot trace <from> <to>`
  traces between two coordinates you name. An offline analyzer renders the dump
  as a four-panel picture of the search's *shape* — where it flooded, where it threaded —
  which is how the open-air pillar-flood and the region-heuristic behaviour were both
  diagnosed.
- **`/bot rtrace`** — the same idea one tier up: trace the **region** search, logging each
  coarse edge (walk / fall / dig-through / mine) with its full cost breakdown, so you can
  see *why the skeleton takes the route it takes* — the "did it route the loop or the
  direct dig, and at what price" question.
- **`/bot probe <x> <y> <z>`** — dump exactly what the planner sees at one cell: its
  navtype, the decoded neighbour flags, the per-cell surcharge for passing through it
  versus the price to break it, and the capability gate in force. This is the
  stale-grid-versus-stale-flags-versus-caps discriminator when a bot behaves oddly at a
  specific spot.
- **`/bot stats`** — a read-only dump of the bot's search-health telemetry for the
  current journey and the last completed one: searches run, positions examined, partial
  paths, replans and route repairs, plus a route-efficiency figure (distance actually
  traveled versus the straight line). It's the live, mid-journey view of the same numbers
  the bot logs when a journey ends — the quick way to see a flood or a roundabout route
  developing without tailing the console.
- **`/bot debug on|off`** — toggle per-tick planner logging (skeleton dumps, window swaps,
  block-plan summaries), plus the particle overlay and chat progress, for watching the
  two-tier driver work in real time. Bare `/bot debug` flips it. It's a server-wide switch,
  so it works even with no bot spawned. **`/bot debug verbose on|off`** is a second, finer
  switch on top: it announces the movement the bot is currently executing, and the medium
  it's in, each time either changes.

If you're filing a bug about the bot taking a strange route, a `/bot trace` or `/bot
rtrace` dump is worth a thousand words — it's the difference between "the bot went the
wrong way" and "the bot priced the two-block dig at 1736 because of X."
