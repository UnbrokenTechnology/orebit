# Abilities

Walking somewhere is the hard part. Once a bot can genuinely cross terrain, most of what
you'd actually want it to *do* is bookkeeping on top: `follow`, `come`, `goto` and `roam`
simply point the [navigation stack](pathfinding.md) at a coordinate. The jobs on this page
— crafting, farming, building, and [gathering](gathering.md) — point it at **work**
instead, and add a small state machine whose only real question each tick is "what's the
next block I need to be standing next to?"

Fighting is the odd one out and gets the last section, because it isn't a job at all.

## The shape they all share

Every job is a per-tick state machine that steps **one phase per tick**. That's a cadence,
not a timer: nothing is ever inferred from how long something took. The machines are built
the same way and fail the same way, so it's worth reading this once instead of four times.

- **One job at a time.** `craft`, `farm`, `build`, `gather` and `roam` are modes, and a new
  order replaces the old one — there's no queue and nothing resumes. Giving `/bot come`
  halfway through a build abandons the build; running `/bot build` again starts a fresh
  diff from scratch (which, for building, happens to be nearly the same thing).
- **Real reach.** A work cell must be within **4.5 blocks** of the bot's eyes — the same
  interaction reach a player has — before it acts. Out of reach, it walks. It doesn't
  reach through walls to place a block or till a field from across the farm.
- **The world is the source of truth.** Every task is re-validated against the live world
  the tick it comes up (someone may have beaten the bot to it), acted on through the real
  vanilla code path, and then **verified by reading the block back**. A till that vanilla
  refuses, a torch that pops off an unsupported wall, a crop that won't grow in the dark —
  all of these are noticed, not assumed.
- **A refusal is a result.** When the pathfinder can't reach a cell, that cell is dropped
  from the run rather than retried forever, and the count shows up in the final report.
  Every job ends by telling you what it did *and* what it couldn't do, then holds position.

## Crafting

```
/bot craft <item> [count]
```

`<item>` tab-completes to every result the **server's own recipes** can produce — the index
is built from the live recipe manager at server start, so a datapack that adds recipes adds
them to the bot's vocabulary too. `[count]` (default 1) counts *result items*, so
`/bot craft oak_planks 3` is satisfied by a single craft, which yields four.

The bot crafts headlessly and server-side: no menu opens, no recipe book, no packets. It
does **one craft operation per tick**, and re-plans each one against the live inventory, so
the run naturally stops the moment the ingredients run out rather than committing to a batch
it can't finish.

Ingredients come only from the bot's **36 storage slots** — hotbar and main inventory. A
player can't feed the crafting grid from worn armour or the offhand, and neither can the
bot.

### Small recipes beat big ones

If a recipe fits the 2×2 inventory grid, the bot crafts it where it stands. A 3×3 recipe
needs a crafting table within reach, and the bot works down a short ladder to get one:

1. **Find one.** It looks for the nearest crafting table in the loaded chunks around it,
   accepting it only if it's within `crafting.tableSearchRadius` (default 16 blocks), then
   walks there.
2. **Place one.** If there's nothing nearby — or the nearest table turns out to be
   unreachable — and `crafting.placeTable` allows, it sets down a table from its own
   inventory. Carrying no table but enough planks, it crafts the table first (that's a 2×2
   recipe) and says so. The table goes on one of the eight cells around its feet: air, over
   a solid floor, nearest first.
3. **Take it back.** With `crafting.reclaimTable` on, a table the *bot itself placed* is
   broken afterwards and the dropped item chased down and picked up. Your
   `mining.protectedBlocks` list doesn't block this: that list is a routing policy, and
   reclaiming its own temporary table is exactly the case it isn't meant to cover. A table
   it merely *found* is never broken.

When it can't finish, it says why, specifically: `I don't know how to make X`, `I can't
craft X — missing: 2x iron_ingot, 1x stick`, `I need a crafting table for X and there's
none nearby`, `no room to place a crafting table here`. If it crafted some and then ran
dry, you get the partial count.

A last wrinkle: a craft result that doesn't fit in the inventory is dropped at the bot's
feet rather than deleted, and container remainders (the empty bucket from a cake) come back
too.

See [Crafting configuration](configuration.md#crafting--how-bot-craft-handles-recipes-that-need-a-crafting-table).

### What crafting doesn't do

Only **shaped and shapeless crafting recipes** are indexed. Special or dynamic recipes —
firework rockets, armour dyeing and their kin — have no fixed ingredient list to plan
against and are excluded by design. Nor is this a crafting *tree*: `/bot craft
iron_pickaxe` needs sticks and ingots already in the bag; it will not go make the sticks
first. (The one exception is the crafting table itself, and only because it's needed to
craft at all.) Furnaces, smithing, brewing and stonecutting aren't crafting recipes and
aren't covered.

One known rough edge: a datapack `/reload` that changes recipes mid-session doesn't reach
the bot's index until the next server start — or a `/bot config reload`, which re-bakes it
as a courtesy.

## Farming

```
/bot farm
```

No arguments: the farm is wherever the bot is standing when you say it. Everything within
`farming.workRadius` (default 16 blocks) and ±4 blocks vertically is the field.

Each pass surveys that box and queues work in the order that funds itself — **harvests
first** (they produce the seeds), then bare farmland to plant, then ground to till — with
each group sorted nearest-first. Then it drains the queue.

- **Harvest** is a genuine timed break with real drops, exactly like mining. Only
  **fully-grown** crops are ever queued; maturity is read from the crop's own `age`
  property, so a half-grown wheat stalk is never touched.
- **Plant** and **till** go through the real vanilla right-click path — the same code a
  player's click runs, with its own checks and its own tool durability — and are then
  confirmed by reading the block back. A cell vanilla refuses (too dark, wrong soil) is
  dropped from the run instead of being hammered at.
- **Sweep up.** Before a cycle ends, the bot chases down the drops lying on its own field
  by following the actual item entities — not a timer, not a guess at where they should
  be. This is what makes replanting work: freshly harvested seeds carry vanilla's pickup
  delay, so the replant can only happen on the *next* survey, once the seeds are genuinely
  in the bag.

Tilling is the one part that grows your farm rather than tending it, so it has the most
conditions: the bot must be carrying a hoe, `farming.till` must be on, and the ground must
be grass, dirt or a dirt path with air above it — and hydrated by **vanilla's own water
rule**, verbatim: any water within 4 blocks horizontally (diagonals included) at the cell's
own level or one above. Walls in between don't matter, and waterlogged blocks count. A
freshly tilled cell is planted on the very next tick, from where the bot already stands.

### It keeps watching

`/bot farm` is a standing job, like `follow`. When a cycle finds nothing left to do it
reports the tally —

```
farm: harvested 8, planted 9, tilled 2 — watching the farm.
```

— and then stays put and re-surveys every ten seconds, harvesting crops as they ripen,
indefinitely, until you give it another order. Crop growth is random-tick driven with
medians in the minutes, so a ten-second poll loses nothing. Each re-look also forgives the
cells that failed earlier: a spot that was too dark at dusk gets a fresh, cheap re-check.

The only thing that ends a farm run by itself is genuinely barren ground — no farmland, no
crops, nothing tillable and hydrated, nothing ever done. That's a mis-aimed command rather
than a quiet farm, and the bot says `nothing to farm here.` instead of standing in a field
of dirt forever.

Two details worth knowing. The bot walks its field rather than jumping around it, and
trampling farmland requires a fall of more than half a block — so it doesn't destroy its own
soil getting to work. And crop seeds are permanently excluded from the bot's bridging
material: when the pathfinder wants something to place as footing it deliberately skips
seeds, however cheap they'd otherwise be. Seeds are farm stock, never scaffolding.

See [Farming configuration](configuration.md#farming--how-bot-farm-tends-the-fields).

### What farming doesn't do

Four crops in this version: **wheat, carrots, potatoes and beetroots**. Nether wart, melon
and pumpkin stems, cocoa, sugar cane and bamboo have their own soil and growth rules and
aren't handled. Neither is anything to do with animals, bone meal, or hauling the harvest
to a chest. Coarse dirt and rooted dirt are skipped even though a hoe works on them,
because hoeing those yields plain dirt rather than farmland — a two-step the farmer doesn't
chase. The sweep-up stage picks up *any* item lying in the work box, not just crop drops,
so don't leave a pile of loot on the field you'd rather keep separate.

## Building

```
/bot build <name> <x> <y> <z>
```

Drop `.litematic` files into `orebit-schematics/` in the server folder — it's created the
first time you use the command, so the drop spot is discoverable — and `<name>`
tab-completes from that directory. The coordinate is the **origin**: the world position
that every region of the schematic offsets from. It accepts vanilla's `~` relative form.

The schematic parser is Orebit's own, written against the Litematica format directly. Two
things about that format matter enough to mention: region sizes may be negative per axis
(they preserve which corner you dragged from), and the packed block-state array is *tightly*
packed with entries spanning 64-bit boundaries — unlike vanilla's own chunk storage, which
pads. Decoding it with vanilla's reader gives you garbage. Files older than Litematica's
version 5 (pre-1.13.2 block palettes) are **rejected** with a message telling you to re-save
them, rather than mis-built.

### A diff, not a script

The build isn't a sequence of moves to replay — it's a **difference between the schematic
and the live world**, recomputed from scratch each sweep. That makes it idempotent and
resumable: run it twice and the second run finds nothing to do; interrupt it and re-issue
it and it picks up the remaining difference. It also means you can build into terrain that
already partly matches.

Each sweep queues cells **bottom-up** — strictly lower Y first, so supports exist before
the things they support — and nearest-first within a layer, then drains the queue:

- An **empty** cell that should hold a block is placed with the schematic's exact block
  state, consuming a matching block item from the bot's real inventory.
- A **wrong occupant** is cleared with a real timed break (real drops), and the follow-up
  sweep places into it.
- Every act is verified. A block that pops straight back off — a torch with nothing to hang
  on yet — doesn't count as progress and gets retried on a later sweep, once its support
  exists.

Sweeps repeat as long as a sweep achieves *something*. A sweep with work still pending and
zero progress means the remainder isn't buildable from here, and the run ends with an honest
report:

```
build done — placed 412, cleared 6. unreachable: 3. protected/unbreakable: 1.
missing: 64x oak_planks 12x glass 4x oak_door …
```

The missing-material list is the useful half: it's a shopping list, in real block ids, of
exactly what the build ran out of.

Two subtleties keep this from thrashing. Properties that **heal themselves** — fence, pane
and wall connections, stair shapes, leaf distance and persistence — are excluded from the
diff entirely, because vanilla recomputes them from neighbours as soon as those neighbours
exist. (Comparing them strictly is the classic schematic-builder oscillation bug.) And the
second cell of a two-block structure — a door's upper half, a bed's head — is treated as
satisfied by placing its root, because vanilla places both halves at once.

See [Building configuration](configuration.md#building--how-bot-build-executes-schematics).

### What building doesn't do

**Blocks only.** Tile entities, entities and pending ticks are parsed past and never
applied, so chests come out empty, signs blank, and spawners inert. The bot builds from
what it is **actually carrying** — there is no acquisition step, no trip to a chest, and no
crafting of what's missing; unbuildable cells are counted and named instead. Block ids it
doesn't recognise (a newer-version or modded palette) are skipped and reported rather than
substituted with a guess. And clearing is still governed by your rules: with
`building.clearMismatches` off the build is strictly additive, and your
`mining.protectedBlocks` list always wins — refusals are counted in the report, never
forced.

## Fighting is an interrupt, not a mode

There is deliberately no `/bot fight`, and combat is not one of the jobs above. It's a
check that runs **before** the job dispatch every single tick, and when a threat is engaged
it *consumes* that tick: the current job's machine simply isn't stepped. Its state doesn't
get reset or unwound — it freezes exactly where it was, and the moment combat ends the job
carries on from that same point. A bot interrupted mid-build resumes mid-build. A bot
interrupted walking to a crop resumes walking to that crop.

This is why fighting isn't a mode. A mode would *replace* the job; an interrupt pauses it.

### What counts as a threat

Not proximity. A threat is a **live mob that has declared the bot its target** — the mob's
own targeting state, read directly — within `combat.scanRadius` (default 16 blocks). The
nearest such mob wins.

Two consequences follow from that definition, and both surprise people:

- **The bot never starts fights.** A skeleton minding its own business ten blocks away is
  not a threat, and the bot walks past it.
- **It defends itself, not you.** A mob targeting *you* isn't targeting the bot, so the bot
  doesn't intervene.

There's also a third: an invulnerable bot — the default — is never targeted by mobs in the
first place, so this whole system is quiescent until you make the bot mortal with
`survival.takesDamage=true`. Setting `combat.defend=false` turns it into a strict pacifist
regardless.

When it does engage, it clears whatever it was walking toward and says so once:
`[bot] defending myself — Creeper!`

### How it fights

It picks a weapon by name and material — the best sword it carries, or an axe if it has no
sword, ranked netherite through diamond, iron, copper, stone, gold. Nothing else counts as
a weapon, so it never goes looking for a pickaxe to fight with; if it owns no sword or axe
at all it simply swings whatever is already in its hand.

It self-imposes a **3-block reach**, because `Player.attack` on the server has no reach
check of its own and a bot with no client could otherwise hit things from absurd distances.
And it only ever lands **fully-charged** hits, read off vanilla's own attack-strength ticker
rather than a clock of its own: an uncharged swing does about a fifth of the damage and no
knockback at all, so spamming attacks is strictly worse than waiting. It re-faces the target
before each hit, because vanilla derives the knockback direction from the *attacker's* yaw —
swing without looking and the mob flies sideways.

On top of that, three per-mob behaviours, each derived from the mob's actual mechanics
rather than tuned by feel:

| Threat | Behaviour |
|:-------|:----------|
| **Creeper** | Hit-and-retreat. A creeper starts swelling within 3 blocks and keeps swelling out to 7 with line of sight, and the fuse **counts down** rather than resetting when interrupted. So while its attack is recharging the bot deliberately opens the range past 8 and lets the fuse drain instead of loitering inside the swell band; at full charge it sprints in and lands a hit at under 3 blocks. Sprinting is the point — a sprint hit at full charge adds the bonus knockback that punts the creeper several blocks clear. |
| **Skeleton family** (skeleton, stray, bogged) | Close fast. A bow skeleton has no melee behaviour and will keep shooting at point-blank range, its arrows are aimed at where the bot *is* with no lead, and it reloads for 40 ticks (20 on Hard). Every tick spent at range is another arrow, so the bot sprints straight in and then fights it as a plain melee target. |
| **Everything else** | Stand and swing. The mob is closing on the bot by definition, so the bot holds its ground within reach and lands full-charge hits, chasing only if the mob kites away. |

If a retreat is cornered — nowhere to back off to — the bot stops trying to retreat and
fights from where it stands.

See [Combat configuration](configuration.md#combat--does-the-bot-defend-itself).

### What fighting doesn't do

One threat at a time: the nearest mob that's targeting the bot, re-picked every tick. No
ranged weapons, no shield or blocking, no potions, no eating to heal, no fleeing at low
health, and no retaliation on players. The skeleton strategy would ideally strafe
perpendicular to break the arrow line — the driver has no sideways-strafe primitive yet, so
that's a later pass.

## Gathering and mining

`/bot gather`, `/bot find`, `/bot report` and `/bot mine` have their own pages, since they
lean on the resource census rather than on a work box:
[Finding & Gathering](gathering.md) for the first three, and
[World Edits](world_edits.md) for how a break actually happens — the real destroy time, the
tool choice, the drops, and the rules about what the bot is allowed to break.

The full command syntax for everything on this page is in [Commands](commands.md).
