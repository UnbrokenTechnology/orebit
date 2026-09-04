# Measure Everything, Again
*Status: ADOPTED (protocol) — 2026-09-04; two new house rules (one arm per JVM; safepoint-exact sampling on every profile) and one census withdrawn; no search result changed.*

[Measure Everything](08_measure_everything.md) made one argument: your reasoning about
performance is unreliable, so build instruments and believe them over yourself. Eight
chapters later that argument still stands. This chapter is about the fine print — the
three times in one week that the *instruments* were wrong, each in a way that would have
put a confident, false number into one of these pages, and how each was caught.

None of the three was a bug in the code being measured. The pathfinder returned
byte-identical results throughout. What failed was a CPU profiler, a benchmark harness and
a read counter, and in every case the failure was a plausible number that happened to be an
artifact of the way the question was asked. It is a short chapter, and the chapters that
follow it cannot be read without its second rule.

## The profiler that pointed at the wrong line

The [hot-path chapter](05_pathfinding_hot_path.md) closed on a per-read probe: once a
search path carries a planned edit, every cell read first asks the edit diff "is this cell
one the plan changes?" — a six-compare bounding box, then a hash probe inside the box.
When the arc that eventually removed that probe began, it began where a sensible arc
begins: with a CPU profile of the edit-heavy FLOOD scenario, sampling the running call
stacks and booking self-time per method.

The profile was blunt. The probe, `kindAt`, at **36.7%** of self-time on FLOOD and 41.1%
on TOWER; the next largest method 12.8%; the section-resolve step of the read path — the
part that actually touches the grid — at 3.2% (the overlay design note §2.2). A method
that is a third of the search is a mandate, and the arc took it as one.

Then the overlay landed, and the same profile was taken again. The probe was gone from
every read, so its line read **0%**. The section-resolve step, which had been 3.2%, now
read 15.5%. And FLOOD's wall clock had moved about 6% (the overlay design note §2.2).

The method that "was 37%" had cost about six. The mechanism is documented behaviour of
the JDK's sampler, and it is worth knowing by name. A compiled method has debug
information only at *safepoints* — the places where the JIT recorded enough state for the
runtime to stop and inspect a thread. Without the diagnostic flag `DebugNonSafepoints`,
when the sampler interrupts a thread it snaps the program counter to the *nearest* such
point and books the sample there. The expensive part of a read was the section resolve —
several dependent loads — and the safepoint that followed it lived in the inlined probe.
So the resolve's cost was booked to the probe that came after it. The probe was not a third
of the search; it was the safepoint after the expensive part (the overlay design note
§2.2).

The rule that came out of it has two halves. The bench's profiling mode now sets the
diagnostic flag, so future CPU recordings attribute at instruction granularity — with a
comment beside the flag naming the incident: a 37% method whose deletion moved wall clock
6%, never to be set on a timing run (the mc-1.21 bench build script). And the standing
verdict, which holds even with the flag, because inlining still smears self-time across
whatever body a method was inlined into: **profile shares are not a sizing tool on this hot
path. Only A/B wall clock is** (the overlay design note §2.2).

That is a sharpening, not a reversal, of what earlier chapters did with profilers. Chapter 5
said a different question needs a different profiler; [chapter 12](12_field_build.md) took
a 90.8% attribution at face value and was right to. Those attributions were coarse — a
whole phase, a whole build — and coarse survives a safepoint's worth of drift. A per-method
share inside a loop that inlines a dozen methods into one body does not.

## The A/B that ran both arms in one JVM

The [house protocol](08_measure_everything.md) says paired, interleaved runs: baseline and
candidate back-to-back, alternating, in the same session, so that whatever the machine is
doing it is doing to both. The bench runs every scenario inside one shared JVM, and the
natural way to alternate arms inside one JVM is to flip a flag between them.

The first A/B of the edit overlay did exactly that — the flag flipped inside one JVM, run
in both orders — and it showed a **+10…+40% "second arm slower"** effect regardless of
which arm went second. It was not thermal; it did not decay with time. It is JIT profile
pollution: the first arm's type profiles and inlining decisions shape the compiled code the
second arm runs on, and a shared JVM never forgets what its first arm taught it (the
overlay design note §7.3).

The [last chapter](17_splitting_the_fall.md) measured the same defect from the other side,
twice. CLIFFS read −9.2% for the depth nibble in one order and +9.2% in the other, with
the second-run arm costing ~38.1 µs and the first-run arm ~34.8 whichever build it was — a
+9.6% position effect around a true effect of −0.4%. And a nibble-versus-cap table whose
single-order version read −10…−15% on four fixtures flipped all four to positive when the
order was reversed, a swing of about ten points. A single-order run in this suite does not
merely blur a result; it can invert it.

So the protocol is tightened. **One arm per JVM.** Each benchmark invocation is given
exactly one value of the flag under test — one JVM per arm — and the arms are alternated
across invocations in the counterbalanced order `A B C C B A`, so that whatever drifts
across the sequence lands on each arm equally. Flag-in-JVM comparisons are not evidence on
this codebase (the overlay design note §7.3). Chapter 8's "paired, interleaved" survives
intact; it now means paired *across* JVMs, not within one. Every table in the chapters that
follow was measured this way, and their protocol sentence says so.

## The census that counted the wrong run

The third instrument was not a timer at all. To find out what the search *reads*, a counting
hook was added to every grid accessor — counts only, a static-final gate so the JIT erases
it when off — and the long flagship autotest was run with it armed: a bot walking a
2,700-block corridor across a real, frozen world, for 60,000 ticks (the status record §3).

The headline was clean and it is the read-once ceiling for everything that came after:

| Counter | Value |
| --- | ---: |
| searches | 365 |
| pops | 1,549,400 |
| read calls | 362,089,244 |
| distinct cells read | 71,173,367 |
| calls per pop | **233.70** |
| distinct cells per pop | 45.94 |
| amplification (calls ÷ distinct) | **5.09×** |
| repeat tax — the read-once ceiling | **77.0%** |

Every pop reads each distinct cell five times over; three quarters of all reads are
re-reads (the status record §3.1). The per-movement breakdown was just as clean-looking:
the prone-swimming diagonal alone at 33.2% of all reads, the fluid family at 45.4% against
the parkour family's 11.4% — a four-to-one ratio, and it was drawn as a verdict about which
movements deserved the next optimisation (the status record §3.2).

Then the search log was read against the census. The run's node budget was 40,000 per
search, and **29 of the 299 logged searches hit that cap exactly** — every one of them a
failed, budget-exhausted search that returned nothing usable. Those 29 accounted for
1,160,029 of 1,386,657 logged nodes: **83.7% of all search effort**. And 27 of the 29 fired
inside one three-minute window with the bot in water, on a single crossing — 4,498 water
observations against 17 air over that span (the status record §3.2).

A census answers "what does the *average* pop read". On this run the average pop was a pop
in a drowning bot's failed search. The per-movement shares were withdrawn on exactly that
ground and are recorded only so nobody re-derives them from the same file (the status
record §3.2). Two smaller defects came out of the same reading: the per-pop histogram's
90th, 99th and maximum percentiles were all exactly 511 — the histogram's clamp, so the
tail was hidden (the status record §3.1) — and the terminal wedge that ended the run
produced no searches at all for its last 25 minutes, so it contributed nothing to the
counts, which had to be verified against the search timeline rather than assumed.

What survives is what is structural. Every pop reads its own floor, its body column and its
cardinal neighbours whatever the medium, so the per-*offset* coverage — which cells around
the node are read on what fraction of pops — is medium-independent. Exactly fifteen offsets
sit at ≥97.9% coverage and serve 142.6 of the 233.70 calls per pop, 61% of all reads;
beyond them coverage falls off a cliff. The node's own floor cell is resolved 20.19 times
per pop (the status record §3.3). That shape is the input to [the prism](20_the_prism.md);
the per-movement percentages are not.

And the run answered a question nobody had asked it. The planner spent 84% of its budget on
29 searches that failed; the status record's judgement is that had those searches succeeded
in a few thousand nodes each, the bot would likely have reached its goal. Shaving
nanoseconds off a node in a search that returns nothing is optimising the wrong thing. That
water-crossing pathology is the arc's highest-value open thread, and it is a correctness
question, not a performance one (the status record §4).

## The scoreboard

| Instrument | What it said | What was true | Caught by | Rule |
| --- | --- | --- | --- | --- |
| CPU sampler, no safepoint flag | one method is 36.7% of FLOOD | ~6% of wall clock | deleting the method and re-timing | `DebugNonSafepoints` on every profile; shares never size a change |
| Flag flipped inside one JVM | second arm +10…+40% | JIT profile pollution | running both orders | one arm per JVM, `A B C C B A` |
| Single-order nibble A/B (ch. 17) | CLIFFS −9.2%; four fixtures −10…−15% | −0.4%; four signs flipped | running both orders | the same rule |
| Read census on the flagship | swim family 45.4% of reads | 83.7% of pops from 29 failed searches | reading the search log | per-movement shares withdrawn; per-offset shape kept |

## The lesson

Chapter 8's corollary was that without the paired protocol and the guard scenarios, at least
one regression would have shipped with a confident comment explaining why it was faster.
This chapter's is one level up. Without these three catches, this series would now contain
a chapter attributing a 37% cost to a method that cost six, a "+15% regression" that was
the JIT's memory of the previous arm, and an optimisation aimed by a drowning bot.

An instrument is a claim about what question you are asking. A sampler asks "where was the
program counter", and the answer depends on where the compiler left its bookmarks. A shared
JVM asks "how fast is this code *given everything this process has already learned*". A
census asks about the average pop, so the first question to ask of it is what the average
pop *is*. None of the three lied. They answered precisely the question they were built to
answer, and it was not quite the question we thought we had asked.

The [next chapter](19_overlaying_the_edits.md) is the arc the first instrument set in motion
— measured, from its second table onward, under the second rule.

## Sources

- *the overlay design note* — `internal_docs/DESIGN-edit-overlay.md` §2.2 (the misattribution
  and its numbers), §7.3 (the one-arm-per-JVM rule), §5 (the arms measured under it).
- *the status record* — `internal_docs/PERF-ARC-STATUS.md` §3.1 (headline counters and the
  histogram clamp), §3.2 (the invalidation), §3.3 (the per-offset shape), §4 (the water
  pathology).
- *the mc-1.21 bench build script* — `build.gradle.kts` on branch `mc-1.21`, the `-Pprof`
  block that sets `-XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints`, with the
  incident recorded in its comment.
- The chapter-17 position effects: `PERF-ARC-STATUS.md` §6.2a (CLIFFS, on `core`) and §6.2f
  (the nibble-versus-cap table, on `longfall-arc`).
