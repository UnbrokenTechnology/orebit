A large amount of time, thought, and effort has gone into making Orebit as fast
as possible at runtime with the smallest possible footprint in RAM. These pages
document some of the design decisions and explain the algorithms, data
structures, and techniques used to achieve these goals.

They read best in order — each chapter builds on the ones before it:

1. [Reading Blocks](01_block_reading.md) — getting a single block read from
   milliseconds down to nanoseconds.
2. [Reusing Memory](02_reusing_memory.md) — why allocation is the quiet enemy, and
   the pooling patterns used against it.
3. [Block Fingerprints](03_block_fingerprints.md) — precomputing every answer the
   pathfinder will ever ask about a block into one packed 64-bit value.
4. [A Custom Hash Map](04_custom_hash_map.md) — the ~40-line open-addressed map that
   underpins the allocation-free search.
5. [The Pathfinding Hot Path](05_pathfinding_hot_path.md) — making each search node
   ~10× cheaper and, more importantly, predictable.
6. [Fewer Nodes](06_fewer_nodes.md) — teaching the search to visit less: greed,
   tie-breaks, and honest distance.
7. [Cuboid Macro-Movements](07_cuboid_macro_movements.md) — collapsing uniform runs
   into single big jumps, and the two bugs that froze the game.
8. [Measure Everything](08_measure_everything.md) — the benchmark protocol, and six
   convincing optimization ideas, only one of which survived the benchmark.
9. [Depth Nibbles](09_depth_nibbles.md) — profiling first: the search's time went into
   vertical column scans (falls probing down for a landing, cuboids probing up for a box),
   so two nibbles cache those facts — turning an O(n³) box scan into O(n²) and erasing
   three-quarters of the extraction bill.
10. [Off the Tick Thread](10_background_pathfinding.md) — the pivot from the search's
    algorithm to its surroundings: warming the cold JVM before the first player's tick,
    then moving the search onto background workers so a big flood no longer has to fit
    between two frames — with the epoch trick that makes recycled memory safe to read
    concurrently.
11. [Teaching the Block Search the Map](11_region_heuristic.md) — a primer on HPA\*
    (plan a coarse skeleton, solve short hops), then the real problem: the block search
    still floods "swamps" that are cheap to wade into, so feed the region tier's
    cost-to-goal into the block heuristic — plus the virtual goal node that lets a bot
    dig straight to a buried target.
12. [Paying for the Map](12_field_build.md) — the bill for that heuristic: the profiler
    finds 90% of a full search in the map build, a question answered once per region
    instead of once per cell, and a flood that learns to stop when it knows the way.
13. [Persisting the Map](13_persisting_the_map.md) — saving the coarse map to disk so a
    restart doesn't re-explore: sharding it like Minecraft's own region files, and four
    measured format decisions (store the roll-up, don't pool, drop the gzip, hand-encode
    the repetition) — one of which the benchmark killed.
14. [Catching the Spike](14_catching_the_spike.md) — a 2-second freeze that moved every
    run, a GC theory that was wrong, and the small whole-tick telemetry that named the real
    culprit in one line — then the budget that tamed it.
15. [Batching the Repairs](15_batching_the_repairs.md) — the grid-repair path: a one-line
    compare that un-polluted the "did the world change?" signal, a defer-and-dedup queue
    that collapses piston and TNT bursts, and the identity test that caught the reviewed
    design being subtly wrong.
16. [Scattering the Fluid](16_scattering_the_fluid.md) — two thirds of the nav-grid build
    went on one predicate asking every cell about its neighbours. Turning the question
    around — every fluid source tells its neighbours, folded into a pass already running —
    took a third off cave terrain and over 40% off the surface, fixed a cross-chunk
    correctness bug on the way, and kept the slow version alive on purpose as its oracle.
17. [Splitting the Fall](17_splitting_the_fall.md) — the depth nibble re-measured job by
    job (its four-bit coordinate never won), a design that stopped running the fall scan
    instead of cheapening it, and the seven fixtures that refuted it — one −82% win against
    +4…+53% everywhere else, a premium knob that blew a cliff search up 250×, and the cap
    that would have won for free but costs a capability the suite cannot see.
18. [Measure Everything, Again](18_measure_everything_again.md) — three instruments that
    lied in one week: a CPU profiler that booked 37% to the wrong line, an A/B that ran both
    arms in one JVM and invented a +10…+40% regression, and a read census in which 84% of
    the pops came from 29 searches that failed.
19. [Overlaying the Edits](19_overlaying_the_edits.md) — stop asking the planned-edit diff
    on every cell read: write the diff into a private copy of the map before the pop and
    undo it after; the first attempt regressed plain terrain +14…+19% for one extra branch
    per read, and the fix left the read path shorter than it started — −18…−35% on
    edit-heavy searches.
20. [The Prism](20_the_prism.md) — the pathfinder read its own floor cell twenty times a
    pop; fifteen cells resolved once into registers, not a scratch, cut a flat pop from 176
    resolves to ~60 and plain terrain by a quarter — and the one sharing idea that hoisted
    predicates instead of reads measured +5% and was thrown out.
21. [The Doomed Candidate](21_the_doomed_candidate.md) — three quarters of the candidates a
    flood emits lose the relax comparison after paying their full price; ask the destination
    row first, exactly, and skip the tail — −7% on the flood, with Fall and Parkour declined
    for reasons worth reading.
22. [Straightening the Dispatch](22_straightening_the_dispatch.md) — chapter 1's
    megamorphic-dispatch lesson applied to the search loop itself, plus a diagnostic that had
    been polluting the production type profile; and the arc's close: 40k-node floods measured at
    55–63 ms in the live game, against a recollected ~100–150 ms before the arc.
23. [Four Lenses and a Stack](23_four_lenses_and_a_stack.md) — asking the compiler what it
    did: a 2,500-bytecode search loop that exhausts C2's inline budget, a site-hotness lottery
    frozen at compile time, and an 8% chunk-seam thrash that was never an inlining problem;
    four packages shipped as one stack (−10…−12% on the flood, spiral and cliffs), one
    rejected, one held and one pending on their own numbers, and the attribution the stack
    could not pay for.
