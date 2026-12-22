package com.orebit.mod.pathfinding.blockpathfinder;

/**
 * STUDY BRANCH ONLY ({@code karen/flood-study}, internal_docs/STUDY-flood-stack.md): counts where a flood's work
 * goes, and switches single pieces of {@link SurfaceRule}'s caller and the shell search on and off.
 *
 * <p>Counters are erased by the JIT unless {@code -Dorebit.floodcensus=true} (same idea as {@link ReadCensus});
 * phase timers need {@code -Dorebit.floodtimers=true} as well. The {@code X_*} switches are plain statics read a
 * few times per pop or landing. All defaults reproduce the branch exactly. Single-threaded use only.
 */
public final class FloodCensus {
    public static final boolean ENABLED = Boolean.getBoolean("orebit.floodcensus");
    public static final boolean TIMERS = Boolean.getBoolean("orebit.floodtimers");

    // ---- switches (ablation) ----
    /** Skip the "the shell search may have parked this floor" guard in skipInside. */
    public static boolean X_NO_PARKED_GUARD;
    /** Skip the "came from somewhere better" test in skipInside (UNSOUND: measures what the test costs). */
    public static boolean X_NO_BETTER_TEST;
    /** Price every floor as an open-ground walk from the start (TRUE on flat ground only): what the rule would
     *  answer if the shell search had not kept the walk from being searched. */
    public static boolean X_WALK_PRICE;
    /** Never let the rule act on a straight tower / on a sideways landing. */
    public static boolean X_NOT_STRAIGHT, X_NOT_SIDEWAYS;
    /** Do all of the rule's reads, then throw the answer away. */
    public static boolean X_IGNORE_ANSWER;
    /** 1 = record every answer of the rule, 2 = replay the recording without the rule's reads. */
    public static int X_REPLAY;
    /** Shell search: do not park open ground / let a known-interior spot take a gated edge after all. */
    public static boolean X_NO_PARKING, X_NO_REFUSAL;
    /** PROTOTYPE A, measured only: remember each column's floor and ceiling. Same answers, fewer reads. */
    public static boolean X_COLUMNS = Boolean.getBoolean("orebit.x.columns");
    /** PROTOTYPE B, measured only, changes routes: at this expansion (0 = never), when most of the search so far
     *  stood on placed blocks, release the parked ground and go on without the shell search. */
    public static int X_HANDOVER = Integer.getInteger("orebit.x.handover", 0);
    /** Where the rule meets a floor it cannot use: the first few, for the minimal case. */
    public static int X_SHOW;
    public static int[] tape = new int[1 << 18];
    public static int tapeAt;

    // ---- counters ----
    public static final int HEAP_POP = 0, STALE = 1, DONE_ROW = 2, NOT_BETTER_THAN_QUICK = 3, ALT_SWAP = 4,
            PARK_KNOWN = 5, PROBE = 6, PROBE_PARK = 7, EXPAND = 8, PUSH = 9, SIFT = 10, NEWROW = 11,
            CHAIN = 12, CHAIN_EDITS = 13, EDIT_CELLS = 14, AIR_POP = 15, EMITTED = 16, PROBE_EMITTED = 17,
            R_ASKED = 18, R_NOFLOOR = 19, R_UNSEEN = 20, R_PARKED = 21, R_TOWER_CHEAPER = 22, R_BETTER = 23,
            R_LOOK = 24, R_DROP = 25, R_KEEP = 26, R_WIDE = 27, MEMO_HIT = 28, LOOKUP = 29, SURFACE = 30,
            NIBBLE = 31, NAVREAD = 32, FAIL_COUNT = 33, R_MAYBE_GATED = 34, N = 35;
    public static final String[] NAME = {"heap pops", "stale", "already done", "cut by quick route", "alternate swapped in",
            "parked (known)", "probe passes", "parked after probe", "full expansions", "pushes", "sift steps", "new rows",
            "chain rows walked", "edits folded", "edit cells", "expansions off the ground", "candidates", "candidates in probes",
            "rule asked", "no clear floor", "floor not reached", "floor parked", "tower is cheaper", "came from better",
            "looked", "look: drop", "look: keep", "look: widen", "look memo hits", "ring scans", "column scans",
            "nibble reads", "cell reads", "-", "floor may be parked"};
    public static final long[] C = new long[N];
    /** [move][outcome: 0 opened, 1 no better, 2 dropped by the rule, 3 refused by the shell search, 4 other]. */
    public static final long[][] MOVE = new long[32][5];
    /** [kind][outcome], kinds: 0 walk level, 1 walk up, 2 down, 3 tower, 4 sideways + block, 5 up a step + block, 6 other edit. */
    public static final long[][] KIND = new long[7][5];
    public static final String[] KIND_NAME = {"walk level", "walk up", "down", "tower", "sideways, placing",
            "step up, placing", "other"};
    /** Expansion log: x,y,z,edit cells, g bits, move. */
    public static int[] log = new int[6 << 14];
    public static int logged;
    public static long tPop, tEdits, tProbe, tMoves, tRule, nRule;

    private FloodCensus() { }

    public static void reset() {
        java.util.Arrays.fill(C, 0);
        for (long[] m : MOVE) java.util.Arrays.fill(m, 0);
        for (long[] m : KIND) java.util.Arrays.fill(m, 0);
        logged = 0;
        FLOOR.clear();
        tPop = tEdits = tProbe = tMoves = tRule = nRule = 0;
    }

    /** For "came from better": how the floor was reached, times, its price, the price of simply walking there. */
    public static final java.util.TreeMap<String, double[]> FLOOR = new java.util.TreeMap<>();

    static void floor(String how, float g, float walk) {
        double[] d = FLOOR.computeIfAbsent(how, k -> new double[3]);
        d[0]++; d[1] += g; d[2] += walk;
    }

    static void expanded(int x, int y, int z, int edits, float g, int move) {
        C[EXPAND]++;
        if (logged + 6 > log.length) log = java.util.Arrays.copyOf(log, log.length * 2);
        log[logged++] = x; log[logged++] = y; log[logged++] = z; log[logged++] = edits;
        log[logged++] = Float.floatToRawIntBits(g); log[logged++] = move;
    }

    static void candidate(int move, int dx, int dy, int dz, EditScratch s, int outcome) {
        MOVE[move][outcome]++;
        boolean e = s != null && s.hasEdits();
        int k = !e ? (dy == 0 ? 0 : dy > 0 ? 1 : 2) : !s.onlyPlaces() ? 6 : dx == 0 && dz == 0 ? 3 : dy == 0 ? 4 : dy > 0 ? 5 : 6;
        KIND[k][outcome]++;
    }
}
