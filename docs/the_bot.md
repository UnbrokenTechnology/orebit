# The Bot

An Orebit bot is not a mob with a player skin, and it is not a puppet the server draws for you. It is a
**real `ServerPlayer`** — the same class the server uses for you — joined into the world through the same
vanilla routine (`PlayerList.placeNewPlayer`) that a connecting client goes through. The only thing it is
missing is a client: its network connection is a stub that swallows every packet instead of sending it.

That one design decision explains almost everything else on this page. It was made so the bot passes vanilla's
`instanceof Player` checks — so hostile mobs can target it, its inventory and XP and hunger are the real
vanilla ones rather than an imitation, and anything that asks the server "who is here?" gets an honest answer.
Very little about the bot's presence in the world had to be re-implemented, because it *is* a player.

The flip side is that it is a player in the ways you might not want it to be, too. This page is for server
admins: **what a bot costs you**, and what it can and can't survive.

## It occupies a player slot

The bot is a member of the server's player list, so:

- **It counts against `max-players`.** Vanilla refuses a login when the player list is already at the limit,
  and the bots are in that list. A 10-slot server with five players who each have a bot is a **full** server.
  If you run Orebit, size `max-players` for players *plus* their bots.
- **It appears in the tab list**, under the name `<yourname>_bot` — your name truncated to 12 characters, plus
  the four-character suffix. So `stevendesu` gets `stevendesu_bot`. That same name is what floats above the
  bot's head in-game: it is a real player profile name, and vanilla renders a player's profile name rather
  than any custom entity name.
- **Its join is announced in chat** like any player's, and it shows up in `/list` and in the server's player
  count.
- **It has real player data.** The bot's inventory, tools, XP and position live in a `<uuid>.dat` file in the
  world's player-data folder, exactly like yours — not in Orebit's own [saved data](persistence.md). Mine
  diamonds with it, stop the server, come back: they are still on the bot.

One bot per player, and it is spawned for you automatically the moment you join — you don't need to ask for
it. When you disconnect, your bot is removed with you. [`/bot spawn`](commands.md) exists only as the recovery
hatch for a bot that died or went missing.

## It is always in Survival — even in a Creative world

Whatever the world's default game mode is, the bot is forced to `SURVIVAL` immediately after it joins.

This is not cosmetic. A Creative player carries `abilities.invulnerable`, which blocks **all** damage
regardless of any other setting — so a Creative bot would be permanently immortal no matter how you configured
`survival.takesDamage`. It would also be able to fly and to break blocks instantly, and at that point none of
the route planner's arithmetic would mean anything: the whole point of the [cost model](pathfinding.md) is
that a fall hurts, that a two-block dig takes real ticks, and that lava is worth walking a long way around.
An immortal flying bot has no reason to path at all.

So the bot is a survival player, and the *only* thing that makes it tougher than you is the explicit
invulnerability flag described below — one flag you control, rather than a game mode quietly exempting it from
the rules.

## A roaming bot is a moving chunk loader

**This is the one with real server-performance consequences.** Vanilla plants a player's chunk tickets once at
login and then re-centres them in exactly one place: the handler for the movement packets a client sends,
about twenty a second. A bot has no client and sends none — so left alone, its tickets would stay pinned at
its spawn point forever while the entity walked away from them, leaving it in a world that is loaded but
*frozen*: crops that never grow, blocks whose scheduled updates never arrive, a bamboo stalk that keeps
floating after you dig out the dirt under it.

Orebit therefore re-centres the bot's chunk tickets on its position **every tick**, using the same vanilla call
the packet handler uses. The consequence is the one you'd expect from any player:

- The bot **loads chunks around itself** out to the server's `view-distance`, and **ticks** them out to
  `simulation-distance`, wherever it goes.
- A bot sent off with [`/bot roam`](commands.md) drags that bubble across the world with it, and a bot on a
  long `/bot goto` does the same along the whole route.

In short, **a bot costs a server roughly what a second player costs it.** Budget for them the same way. (The
call itself is cheap — it self-guards on crossing a chunk-section boundary, so a tick where the bot hasn't
moved that far is a single comparison.)

## Mortality: three switches, all off by default

Out of the box a bot is invulnerable, never hungry, and never out of breath. Each is a separate
[configuration](configuration.md#survival--is-the-bot-mortal) key:

| Key | Default | When it's on |
|:--|:--|:--|
| `survival.takesDamage` | `false` | The bot takes damage like a player — falls, fire, lava, cactus, mobs. It also *plans* differently: hazards and long drops acquire a real price, so it routes around things an invulnerable bot strolls through. |
| `survival.hunger` | `false` | Its food bar drains from activity. Note the bot doesn't yet feed itself, so a hungry bot is your problem to keep fed. With hunger off it also never drops below the sprint threshold, so it can always sprint. |
| `survival.needsBreath` | `false` | Its air depletes underwater and it can drown. With this off it swims submerged indefinitely. |

Two of these work by intercepting vanilla's own per-tick hooks — the air-supply decrement and the exhaustion
accumulator — so turning one **on** hands the job straight back to unmodified vanilla machinery rather than to
an Orebit imitation of it. Damage is gated separately, by setting the entity's invulnerability flag each tick.

That flag has a side effect worth knowing about: **an invulnerable bot is never targeted by hostile mobs at
all.** Vanilla's targeting test asks whether a candidate "can be seen as an enemy", and that check begins by
rejecting anything invulnerable. So on a default install the bot walks through a mob farm unmolested, and the
[combat behaviour](commands.md#no-verb-for-fighting) only starts to matter once you make the bot mortal.

## Fall damage had to be rebuilt from scratch

Here is a fact that surprises everyone who assumes a server-side player is a complete player: **a clientless
bot takes no fall damage at all.** Not "reduced" — none.

Minecraft doesn't apply a *player's* fall damage from the entity physics path. It applies it from the **move
packet**: the client reports where it moved and whether it landed, and the packet handler is what runs the fall
check. On several versions the player-side entity path is not merely unused but literally empty —
`ServerPlayer.checkFallDamage` is a bare `return;` from 1.20.2 through 1.21.3. A bot that never sends a move
packet never runs the handler, so nothing ever asks the question.

So Orebit forges the report. Once per tick, right where the packet handler would have run, it hands vanilla the
bot's **actual** movement for that tick and lets the real fall check run on it. On newer versions it forges the
other half of the report too — the "known movement" vector — which is what drives sweet berry, cactus, magma
block and powder snow damage; those are movement-based, and were equally invisible without it. There are three
versions of this seam across the supported range, differing only in what the era's method signatures accept,
and it was measured on a real server rather than assumed: no fall damage on 1.17.1 / 1.18.1 / 1.19.1, working
on 1.20.1 / 1.21.1 once forged.

Forging it can't double-count. Vanilla clears the accumulated fall distance whenever the entity is on the
ground, and gates the damage on that distance being above zero — so on a version where the entity path *did*
already apply the damage, the forged call arrives to find a zeroed distance and does nothing.

There is one more gate, and it is a trap: `Player.causeFallDamage` opens with `if (abilities.mayfly) return
false;`. A bot carrying the flight ability takes **zero** fall damage no matter how the two invulnerability
flags are set — which would make every test of the bot's landing behaviour a tautology. Forcing Survival at
spawn clears the flag, but Orebit also clears it every tick, because a `/gamemode`, a force-gamemode server, or
a restored profile can put it back behind the mod's back.

## When it dies

Nothing brings a bot back automatically, and that is a vanilla limitation rather than a choice: player respawn
is client-driven — it's the death screen that sends the respawn request — and the bot has no death screen. So a
dead bot stays a dead member of the player list until you say otherwise.

Death itself is entirely vanilla. The death message is broadcast (subject to `showDeathMessages`), and the bot
**drops its inventory** on the ground under the normal rules — your `keepInventory` setting applies to it
exactly as it does to you.

`/bot spawn` is the recovery: it tears the corpse down through the same path a disconnect uses, then runs the
join-time spawn again. It deliberately **refuses while the bot is alive** ("Your bot is alive and well") —
today there is one bot per owner, and silently replacing a healthy one would throw away its inventory and its
current plan. Disconnecting and rejoining does the same thing; `/bot spawn` just saves you the round trip.

## Identity: how the bot finds its stuff again

Because the bot's belongings live in vanilla player data keyed by UUID, the bot needs the **same UUID** every
session or its diamonds are orphaned. Orebit derives it deterministically from the owner's UUID (salted so it
can never collide with a real offline player's), which handles the ordinary case for free.

The awkward case is when the *owner's* identity changes — an offline-mode rename, or a single-player dev
relaunch that assigns a fresh name each time. The derived bot UUID changes with it, and the real bot data sits
orphaned under the old one. So Orebit keeps a one-line-per-bot registry beside the world save,
`orebit-bots.properties`, mapping each known bot UUID to the owner name it was created for. When the derivation
comes up empty and the world has exactly one registered bot, the bot is **adopted** rather than re-created, and
its inventory survives.

That adoption is restricted to single-player and LAN-host worlds, deliberately. On a dedicated server, a
brand-new player's first join looks identical to the drifted case — and with one bot registered, adopting it
would hand the newcomer someone else's inventory. Multiplayer keeps the plain derivation.

Two related pieces of housekeeping happen at spawn for the same "it's a player without a client" reason. A bot
that logged out in **another dimension** is restored there by the vanilla data load, so it is teleported back to
its owner and re-seated beside them. And on 1.21.11 and later, vanilla keeps a joining player invulnerable
until their client reports the world finished loading — a signal a clientless bot never sends, which would
leave it permanently unhurtable — so Orebit marks the connection loaded on its behalf, at spawn and again after
any dimension change.

The registry file is *not* part of the [rebuildable cache](persistence.md); deleting it costs you only that
adoption fallback, in the one case it exists to cover.
