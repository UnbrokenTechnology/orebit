# STUDY: why FLOOD doubles when PR 1, 2 and 4 are stacked

Branch `karen/flood-study`, on `a0a6e9f` (PR 4 with 1 and 2 merged in). Study only: `FloodCensus` holds counters
and switches, all off by default; with the defaults the search is the branch: same routes, costs
and spot counts in 668 of 668 searches (167 random worlds, all four versions). Not for merging.

**Answer.** Every version stops at the same limit, 10,001 spots. The stack does the same number of spots at twice the
price each. Shell search (PR 1) parks open ground after two steps, so the ground under a tower's neighbours is never
walked to. The tower rule (PR 4) needs the walking price of that ground to drop a sideways step. Without it the towers
come back, and the rule is asked 2.3 times as often, on the dearest kind of spot, mostly to say nothing useful.

## What FLOOD is

`PathfinderBenchmark`, scenario `FLOOD`: one operation is exactly one `BlockPathfinder.findPath`, no corridor,
`BotCaps.BREAK_PLACE`, average time. World: 9 x 9 loaded chunks (144 x 144), stone at y 0, air up to y 63, nothing
loaded above. Start (8,0,8), goal (8,100,8), 37 above the loaded top: no search can arrive, so each one ends at
`caps.maxNodes()` = 10,000. A tick is 50 ms. In the game `pathing.async` is on by default: searches run on planner
threads with a 250 ms limit. Only `pathing.async=false` puts one on the tick, and then with this very 10,000 cap.

![the world](studies/flood-stack/world.png)
![visited spots](studies/flood-stack/visited.png)

## How long it takes, on Kevin

Real builds of the four branches, one JVM at a time, order rotated, each run 5 s warm-up and 6 s measured, 10 runs each.

| ms | main | 1+2 | 4 alone | all three |
|---|---:|---:|---:|---:|
| median | 21.4 | 27.5 | 19.9 | 49.1 |
| range | 20.2 - 24.2 | 26.0 - 32.1 | 19.5 - 20.8 | 47.0 - 56.5 |

57 ms is the top of the range; 3 of 10 runs passed the 50 ms of a tick. In a second session, 5 runs each: all three 47.2
(47.0 - 48.0), this study build with everything off 48.3 (47.4 - 48.9), prototype A 31.4 (31.0 - 31.9), prototype B 26.9
(26.7 - 27.5), A and B 23.0 (22.6 - 23.0).

## Counters, one search

| | main | 1+2 | 4 alone | all three |
|---|---:|---:|---:|---:|
| spots expanded | 10,000 | 9,904 | 10,000 | 9,888 |
| probed by the shell search, then parked | - | 96 | - | 112 |
| expanded standing on placed blocks | 9,559 | 9,879 | 552 | 9,863 |
| new rows | 13,012 | 12,944 | 8,752 | 13,023 |
| heap pushes / pops | 24,712 / 19,781 | 19,311 / 14,990 | 11,519 / 11,016 | 16,781 / 12,670 |
| candidates | 175,042 | 172,170 | 134,226 | 171,410 |
| - walk level | 3,528 | 2,340 | 75,600 | 2,640 |
| - walk up | 0 | 140 | 0 | 168 |
| - down | 37,072 | 40,444 | 4,468 | 41,406 |
| - straight tower | 9,987 | 9,879 | 9,975 | 9,856 |
| - sideways, placing | 38,236 | 38,268 | 2,092 | 38,020 |
| - step up, placing | 39,948 | 39,444 | 39,900 | 39,336 |
| - other edits (digging, stepping down onto a placed block) | 46,271 | 41,655 | 2,191 | 39,984 |
| rule asked | - | - | 50,620 | 114,586 |
| - dropped: the tower is cheaper | - | - | 21,610 | 48,405 |
| - dropped after looking round | - | - | 28,793 | 22,635 |
| - kept: "came from better" | - | - | 20 | 37,091 |
| - kept: floor parked, or may be | - | - | 0 | 5,546 |
| - kept: no clear floor | - | - | 0 | 712 |
| grid reads by the rule | - | - | 3.4 M | 5.0 M |

The counts repeat exactly from run to run.

## Where the time goes (this Mac under light load, processor time, ms)

| | total | the search itself | the tower rule |
|---|---:|---:|---:|
| main | 29.8 | 29.8 | |
| 1+2 | 34.5 | 34.5 | |
| 4 alone | 31.9 | 13.0 | 18.9 |
| all three | 68.5 | 35.8 | 32.7 |

The middle column is measured: the rule's answers are recorded, then played back without its reads. Heap work is
0.7 to 1.7 ms, rebuilding the placed blocks of a path 1.4 to 3.7 ms, shell probes 0.1 ms. So stacking loses PR 4's
saving (13 back to 36 ms) and doubles the rule's own bill (19 to 33 ms).

## The two places that work against each other

Line numbers are of `BlockPathfinder.java` at `a0a6e9f`.

1. Line 1234, shell gate part 1: `kind == K_NONDESC && depthIn > SHELL_DEPTH` parks open ground.
2. Line 1824, in `Relaxer.skipInside`: `line > here + Traverse.FLAT_COST` keeps the step because the floor's known price is too high;
   and the guard above it (lines 1818 and 1819) keeps the step when the floor is parked.

Of the 37,091 "came from better" answers, 28,300 were for floors that had been priced by coming down from the air. Average known price
47 against 29 for walking (the largest group). The line "a node already known to be interior takes no gated edge" is
**not** part of it (switching it off changes nothing).

| All three, with one piece changed | spots off the ground | rule asked | came from better | ms |
|---|---:|---:|---:|---:|
| unchanged | 9,863 | 114,586 | 37,091 | 71.2 |
| no parking (1) | 8,716 | 107,664 | 304 | 43.5 |
| no parked-floor guard (2) | 9,847 | 112,906 | 48,694 | 67.7 |
| **neither** | **552** | **50,620** | **20** | **39.7** |
| no interior refusal | 9,863 | 114,614 | 36,865 | 74.3 |
| floor at its walking price | 9,167 | 88,876 | 0 | 43.4 * |
| floor at its walking price, no guard | 9,863 | 49,936 | 0 | 25.7 * |
| early look off | | | | 67.3 * |
| string pulling off | | | | 67.0 * |
| 4 alone, for comparison | 552 | 50,620 | 20 | 33.7 |

\* other run, where unchanged was 68.5. "Neither" gives PR 4's own counts exactly: these two pieces are the whole cause of the extra towers.
The guard alone looked innocent before (job 10557) because the parking still spoils the price when only the guard goes.
"Walking price" is a test switch, right on flat ground only.

## Smallest case

A floor of 9 x 9 in the air, limit 3,000: "came from better" 0 with 4 alone, 5,778 with all three. At 7 x 7 the parking
no longer spoils a price (0); at 5 x 5 nothing is parked. One decision: start (8,0,8). The block (8,3,5), stepped to
from (9,2,5), costs 49.08. The floor (8,0,5) is three steps from the start: 13.90 to walk. Shell search stops at two, so
the known price is 26.45, by jumping down from (9,1,5). Tower from there: 58.35 instead of 45.80. The rule keeps the step.

![smallest case](studies/flood-stack/smallest.png)

This is the smallest floor that shows the wrong answer, not the slowdown: on so little ground 4 alone builds towers too
(2,903 of 3,001 spots in the air, against 2,955). The saving, and so its loss, needs ground to spread over: at the full
144 x 144 with the same limit it is 552 against 2,920. It also needs time: up to 400 spots both versions are alike.

## Two prototypes, measured only

- **A, `X_COLUMNS`**: remember each column's floor and ceiling, one scan serves a whole tower. Same answers: route and
  spot count equal in 286 of 286 random searches (143 worlds, stack and 4 alone); the rule's reads fall 94%.
- **B, `X_HANDOVER=300`**: at spot 300, if more than half of the spots so far stand on placed blocks, release the parked
  ground and go on without shell search. Changes routes: 1,000 random worlds, 6 dearer (worst 11%), 59 cheaper, none lost
  or gained, 2.6% fewer spots. The number 300 and the half are first guesses, not tuned.

| ms (spots), same route cost in each row | main | 1+2 | 4 alone | all three | A | B | A+B |
|---|---:|---:|---:|---:|---:|---:|---:|
| FLOOD | 29.1 | 34.0 | 33.7 | 71.2 | 41.5 | 42.0 | 31.4 |
| hanging ladder | 14.8 (3,933) | 13.3 (3,319) | 7.9 (1,261) | 17.7 (2,441) | 11.6 | 8.1 (1,289) | 5.8 |
| high plateau | 29.5 (7,953) | 23.9 (5,619) | 13.4 (2,600) | 31.4 (4,684) | 22.4 | 14.2 (2,718) | 10.0 |
| wall with a gap | 7.3 (2,142) | 9.8 (2,467) | 6.3 (1,278) | 13.1 (2,148) | 9.9 | 7.3 (1,406) | 5.2 |
| cave 0 | 56.9 (14,069) | 63.3 (14,284) | 60.6 (13,080) | 73.8 (14,138) | 65.8 | 73.2 | 65.1 |
| cave 1 | 60.5 (15,537) | 67.9 (15,708) | 66.4 (14,316) | 82.0 (15,480) | 74.2 | 79.7 | 70.3 |
| lake | 201.5 | 19.2 | 197.6 | 19.3 | 19.3 | 19.3 | 19.3 |

FLOOD ends partial (no route); its best end point differs, main and 1+2 stop at 63 up, the versions with PR 4 at 97.
Ladder, plateau and wall share FLOOD's cause, and there it does cost more spots, because no limit hides them. In caves
4 alone already gets "came from better" about 43,000 times: there the main cost is the rule's reading, not the clash.

## Seen on the way

`SurfaceRule.goalUp` lets a tower run to y 97 here, 33 blocks into space that is not loaded, where the plain search
stops at 63: `ceiling` is "no limit" when the column's top is not loaded. Not a cause of the slowdown. Not checked in
the game.

## Repeating it

`FloodCensus`: `-Dorebit.floodcensus=true` counts, `-Dorebit.floodtimers=true` times phases, `-Dorebit.x.columns=true`
and `-Dorebit.x.handover=300` switch the prototypes on, also under JMH. Pictures: `studies/flood-stack/draw.py`.

`studies/flood-stack/harness/` keeps the measuring programs as they were run (not part of the build; they lean on a
scratch kit that is not in the repo) and the raw Kevin timings.
