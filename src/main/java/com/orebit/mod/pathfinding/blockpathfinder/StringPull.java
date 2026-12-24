package com.orebit.mod.pathfinding.blockpathfinder;

import java.util.Arrays;
import java.util.List;

import com.orebit.mod.pathfinding.blockpathfinder.movements.SprintSwim;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse;
import com.orebit.mod.pathfinding.regionpathfinder.RegionCostField;

/**
 * String-pulling: the post-pass that straightens a route the block-tier shell scan
 * ({@link BlockPathfinder#SHELL_SCAN}) found. The scan searches a lake along its surface, so
 * its routes hug that surface; this pass replaces runs of the route by shortcuts across the interior.
 * By KarenTheHuman (PR #2).
 *
 * <h2>What a shortcut is</h2>
 * Never a line of sight. A shortcut from route node {@code i} to route node {@code j} is a small A* of its own
 * ({@link #connect}) over the same {@link MovementRegistry#TIER1} candidates, the same {@link MovementContext}
 * and the same costs as the main search, from the exact node {@code i} to the exact node {@code j}: same cell
 * AND same movement mode. So every step it emits is one the main search could have emitted, hazards, falls,
 * water and slow floors are priced as always, and what follows {@code j} neither knows nor cares how the bot
 * got there. It is taken only when strictly cheaper (by {@link #MIN_GAIN}) than the steps it replaces, so a
 * pulled route never costs more than its input and ties keep the input.
 *
 * <h2>Edits are fixed</h2>
 * A step that carries edits (break, place, door, clutch) is never replaced or jumped over, and a shortcut may
 * carry none. The set of planned edits in force at every remaining step is therefore exactly what the search
 * priced it with, which is what makes it sound to leave the rest of the route alone. The price: wiggles
 * between two edits are straightened, a needless edit is not removed.
 *
 * <h2>Which shortcuts are tried</h2>
 * From an anchor node the far end gallops along the route (2, 4, 8, ... steps on) until a shortcut fails, then
 * the gap is bisected; the furthest success is spliced in and becomes the next anchor. A run whose cost is
 * already the least its length allows ({@link #slack}) counts as a success without a search, which is what makes
 * straight stretches free. The whole route is swept until a sweep gains little ({@link #MAX_SWEEPS}).
 *
 * <p>One reusable instance per thread, like the search's own scratch: no allocation in steady state.
 */
final class StringPull {

    /** A shortcut must save at least this many ticks: clear of float noise in g, far below any real move. */
    static final float MIN_GAIN = 0.05f;

    /** Nodes one pull may expand in all; what is spliced by then stands. (Most seen in the scenes: 1,794.) */
    static final int NODE_CAP = 4096;

    /** Sweeps over the route at most; a sweep that saves under {@link #SWEEP_GAIN} of the cost is the last. */
    static final int MAX_SWEEPS = 3;
    private static final float SWEEP_GAIN = 0.01f;

    /** A run is only worth a shortcut search when it could save at least this many ticks. */
    private static final float MIN_SLACK = 1f;

    /** Node cap of one shortcut search: {@code CAP_BASE + CAP_PER_BLOCK x} its Chebyshev length. */
    private static final int CAP_BASE = 12, CAP_PER_BLOCK = 2;

    /** ... and it is given up after this many nodes without getting nearer its end: it stands at a wall. */
    private static final int PATIENCE = 16;

    /** Cheapest ticks per block the shortcut prune assumes, as a share of the walk-tick octile. Falls and
     *  bubble columns can beat it; pruning too eagerly there only misses a shortcut, never admits a bad one. */
    private static final float PRUNE_RATE = SprintSwim.COST / Traverse.FLAT_COST;

    private static final ThreadLocal<StringPull> SCRATCH = ThreadLocal.withInitial(StringPull::new);

    static StringPull ofThread() {
        return SCRATCH.get();
    }

    // ---- the route: node 0 = the search start; cost/move/edits[k] = the edge into node k ----
    private int n;                              // index of the last node
    private int[] x = new int[256], y = new int[256], z = new int[256], mode = new int[256], move = new int[256];
    private float[] cost = new float[256];
    private float[] cum = new float[256];       // route cost up to and including node k
    private StepEdits[] edits = new StepEdits[256];

    // ---- the last successful shortcut: the steps after its anchor, in travel order ----
    private int cutN;
    private int[] cutX = new int[64], cutY = new int[64], cutZ = new int[64], cutMode = new int[64],
            cutMove = new int[64];
    private float[] cutCost = new float[64];

    private final BlockPathfinder.Nodes nodes = new BlockPathfinder.Nodes(256, 512);
    private final Sink sink = new Sink();

    // ---- shortcuts already refused in this pull, as pairs of node keys (both ends) ----
    private long[] refused = new long[64];
    private int refusedN;

    // ---- one pull's context ----
    private MovementContext ctx;
    private EditSnapshot baseline;
    private RegionBound bound;
    private RegionCostField field;
    private float hWeight;
    private int nodeBudget;                     // expansions left for the whole pull
    private long deadline;                      // nanoTime limit, 0 = none

    // ---- what the last pull did (telemetry) ----
    int expansions, cuts;
    float saved;

    /**
     * Pull the route {@code startRow -> reachedRow} of {@code main} taut. A shorter route is appended to
     * {@code main} as fresh rows (outside its key index) and its last row returned, so the caller
     * reconstructs it like any other; {@code reachedRow} itself comes back when nothing was gained.
     */
    int pull(BlockPathfinder.Nodes main, int startRow, int reachedRow, MovementContext ctx, EditSnapshot baseline,
             RegionBound bound, RegionCostField field, float hWeight, int nodeBudget, long deadline) {
        this.ctx = ctx;
        this.baseline = baseline;
        this.bound = bound;
        this.field = field;
        this.hWeight = hWeight;
        this.nodeBudget = nodeBudget;
        this.deadline = deadline;
        expansions = 0;
        cuts = 0;
        saved = 0f;
        refusedN = 0;
        // Shortcuts use single steps only: the macro view is aimed at the search goal, not at a route node. A
        // macro edge of the route itself (they carry edits) stays whole.
        ctx.setMacro(null, 0, 0, 0, 0);
        try {
            load(main, startRow, reachedRow);
            final float before = cum[n];
            for (int sweep = 0; sweep < MAX_SWEEPS && !spent(); sweep++) {
                final float was = cum[n];
                for (int i = 0; i < n && !spent(); ) i = advance(i);
                if (was - cum[n] < SWEEP_GAIN * was) break;
            }
            if (cuts == 0) return reachedRow;
            saved = before - cum[n];
            return store(main, startRow);
        } finally {
            this.ctx = null;
            this.baseline = null;
            this.bound = null;
            this.field = null;
            Arrays.fill(edits, 0, n + 1, null);
        }
    }

    private boolean spent() {
        return nodeBudget <= 0 || (deadline != 0L && System.nanoTime() - deadline > 0L);
    }

    // ---------------------------------------------------------------------------------------------
    // Route in / route out
    // ---------------------------------------------------------------------------------------------

    private void load(BlockPathfinder.Nodes main, int startRow, int reachedRow) {
        int len = 0;
        for (int r = reachedRow; r != startRow; r = main.parent[r]) len++;
        ensureRoute(len + 1);
        n = len;
        for (int r = reachedRow, k = len; k >= 0; k--) {
            set(k, main.x[r], main.y[r], main.z[r], main.mode[r]);
            if (k > 0) {
                move[k] = main.move[r];
                edits[k] = main.edits[r];
                cost[k] = main.g[r] - main.g[main.parent[r]];
                r = main.parent[r];
            }
        }
        edits[0] = null;
        cost[0] = 0f;
        sum(1);
    }

    private void set(int k, int cx, int cy, int cz, int cmode) {
        x[k] = cx;
        y[k] = cy;
        z[k] = cz;
        mode[k] = cmode;
    }

    private int store(BlockPathfinder.Nodes main, int startRow) {
        int prev = startRow;
        for (int k = 1; k <= n; k++) {
            int row = main.newRow(0L, x[k], y[k], z[k], mode[k]);
            main.g[row] = main.g[prev] + cost[k];
            main.parent[row] = prev;
            main.move[row] = move[k];
            main.edits[row] = edits[k];
            prev = row;
        }
        return prev;
    }

    private void sum(int from) {
        cum[0] = 0f;
        for (int k = from; k <= n; k++) cum[k] = cum[k - 1] + cost[k];
    }

    /** Moves nodes {@code k+1..n} by {@code by} places (either sign). */
    private void openGap(int k, int by) {
        ensureRoute(n + by + 1);
        final int tail = n - k;
        System.arraycopy(x, k + 1, x, k + 1 + by, tail);
        System.arraycopy(y, k + 1, y, k + 1 + by, tail);
        System.arraycopy(z, k + 1, z, k + 1 + by, tail);
        System.arraycopy(mode, k + 1, mode, k + 1 + by, tail);
        System.arraycopy(move, k + 1, move, k + 1 + by, tail);
        System.arraycopy(cost, k + 1, cost, k + 1 + by, tail);
        System.arraycopy(edits, k + 1, edits, k + 1 + by, tail);
        for (int i = n + by + 1; i <= n; i++) edits[i] = null;
        n += by;
    }

    // ---------------------------------------------------------------------------------------------
    // The sweep
    // ---------------------------------------------------------------------------------------------

    /** Splice in the furthest shortcut found from node {@code i}; returns the next anchor. */
    private int advance(int i) {
        int limit = i;                          // last node reachable from i without crossing an edit
        while (limit < n && edits[limit + 1] == null) limit++;
        if (limit - i < 2) return Math.max(limit, i + 1);

        aimEdits(i);
        int good = i + 1, bad = -1, cutEnd = -1;
        for (int span = 2; ; span <<= 1) {
            int j = Math.min(i + span, limit);
            if (slack(i, j) >= MIN_SLACK) {
                if (!connect(i, j)) { bad = j; break; }
                cutEnd = j;
            }
            good = j;
            if (j == limit) break;
        }
        // To within an eighth of the distance: the next anchor, or the next sweep, does the rest.
        while (bad - good > Math.max(1, (good - i) >> 3) && !spent()) {
            int j = (good + bad) >>> 1;
            if (slack(i, j) >= MIN_SLACK) {
                if (!connect(i, j)) { bad = j; continue; }
                cutEnd = j;
            }
            good = j;
        }
        if (cutEnd < 0) return good;
        return splice(i, cutEnd);
    }

    /**
     * How much dearer nodes {@code i..j} are than the straight octile line at the best rate (ticks per
     * block) any of their own steps achieves; 0 = nothing to gain without a faster medium.
     */
    private float slack(int i, int j) {
        float rate = Float.MAX_VALUE;
        for (int k = i + 1; k <= j; k++) {
            float len = BlockPathfinder.octile(x[k - 1], y[k - 1], z[k - 1], x[k], y[k], z[k], 1f);
            if (len > 0f) rate = Math.min(rate, cost[k] / len);
        }
        return cum[j] - cum[i] - BlockPathfinder.octile(x[i], y[i], z[i], x[j], y[j], z[j], 1f) * rate;
    }

    /** Replace nodes {@code i+1..j} by the held shortcut; returns the index of its last node (old {@code j}). */
    private int splice(int i, int j) {
        openGap(j, cutN - (j - i));
        for (int s = 0; s < cutN; s++) {
            set(i + 1 + s, cutX[s], cutY[s], cutZ[s], cutMode[s]);
            move[i + 1 + s] = cutMove[s];
            cost[i + 1 + s] = cutCost[s];
            edits[i + 1 + s] = null;
        }
        sum(i + 1);
        cuts++;
        return i + cutN;
    }

    /** The planned edits in force at node {@code i} (and, none being added, along any shortcut from it). */
    private void aimEdits(int i) {
        PathEdits pe = ctx.pathEdits();
        pe.reset();
        for (int k = i; k > 0; k--) pe.add(edits[k]);
        if (baseline != null) pe.addSnapshot(baseline);
    }

    /** Point the movement context at one node, exactly as the main search does per pop. */
    private void at(int cx, int cy, int cz, int cmode) {
        ctx.setMode(cmode);
        ctx.setNode(cx, cy, cz);
        ctx.setCurrentDoorEdge();
    }

    /**
     * A* from node {@code i} to exactly node {@code j} with real, edit-free moves, abandoning anything that
     * cannot beat the present cost. On success the steps are held in the {@code cut*} arrays.
     */
    private boolean connect(int i, int j) {
        // Refused once is refused for good: the run between two nodes only ever gets harder to beat.
        final long from = BlockPathfinder.key(x[i], y[i], z[i], mode[i]);
        final long to = BlockPathfinder.key(x[j], y[j], z[j], mode[j]);
        for (int k = 0; k < refusedN; k += 2) if (refused[k] == from && refused[k + 1] == to) return false;
        final int before = expansions;
        final boolean ok = search(i, j);
        if (!ok) {
            if (refusedN == refused.length) refused = Arrays.copyOf(refused, refusedN << 1);
            refused[refusedN++] = from;
            refused[refusedN++] = to;
        }
        if (BlockPathfinder.TRACE) {
            BlockPathfinder.trace("P " + x[i] + "," + y[i] + "," + z[i] + " -> " + x[j] + "," + y[j] + "," + z[j]
                    + " steps=" + (j - i) + " cost=" + (cum[j] - cum[i]) + (ok ? " cut" : " refused")
                    + " nodes=" + (expansions - before));
        }
        return ok;
    }

    private boolean search(int i, int j) {
        final int tx = x[j], ty = y[j], tz = z[j];
        final int reach = Math.max(Math.abs(tx - x[i]), Math.max(Math.abs(ty - y[i]), Math.abs(tz - z[i])));
        int left = Math.min(nodeBudget, CAP_BASE + CAP_PER_BLOCK * reach);
        final BlockPathfinder.Nodes ns = nodes;
        ns.reset();
        sink.aim(x[i], y[i], z[i], tx, ty, tz, cum[j] - cum[i] - MIN_GAIN);
        final int start = ns.intern(BlockPathfinder.key(x[i], y[i], z[i], mode[i]), x[i], y[i], z[i], mode[i]);
        ns.g[start] = 0f;
        ns.f[start] = 0f;
        ns.push(start);
        final List<Movement> tier1 = MovementRegistry.TIER1;
        float nearest = Float.MAX_VALUE;
        int stalled = 0;
        while (ns.heapSize > 0) {
            final int cur = ns.pop();
            if (ns.poppedF > ns.f[cur]) continue;
            final int cx = ns.x[cur], cy = ns.y[cur], cz = ns.z[cur], cmode = ns.mode[cur];
            if (cx == tx && cy == ty && cz == tz && cmode == mode[j]) {
                hold(cur);
                return true;
            }
            final float togo = BlockPathfinder.octile(cx, cy, cz, tx, ty, tz, 1f);
            if (togo < nearest) {
                nearest = togo;
                stalled = 0;
            } else if (++stalled > PATIENCE) {
                return false;
            }
            if (left-- <= 0) return false;
            nodeBudget--;
            expansions++;
            sink.current = cur;
            sink.currentG = ns.g[cur];
            sink.currentMode = cmode;
            at(cx, cy, cz, cmode);
            for (int mi = 0, mn = tier1.size(); mi < mn; mi++) {
                sink.move = mi;
                tier1.get(mi).candidates(ctx, cx, cy, cz, sink);
            }
        }
        return false;
    }

    private void hold(int end) {
        final BlockPathfinder.Nodes ns = nodes;
        int len = 0;
        for (int r = end; ns.parent[r] >= 0; r = ns.parent[r]) len++;
        if (cutCost.length < len) growCut(len);
        cutN = len;
        for (int r = end, s = len - 1; s >= 0; r = ns.parent[r], s--) {
            cutX[s] = ns.x[r];
            cutY[s] = ns.y[r];
            cutZ[s] = ns.z[r];
            cutMode[s] = ns.mode[r];
            cutMove[s] = ns.move[r];
            cutCost[s] = ns.g[r] - ns.g[ns.parent[r]];
        }
    }

    private void ensureRoute(int need) {
        if (need <= cost.length) return;
        final int cap = Math.max(need, cost.length << 1);
        x = Arrays.copyOf(x, cap);
        y = Arrays.copyOf(y, cap);
        z = Arrays.copyOf(z, cap);
        mode = Arrays.copyOf(mode, cap);
        move = Arrays.copyOf(move, cap);
        cost = Arrays.copyOf(cost, cap);
        cum = Arrays.copyOf(cum, cap);
        edits = Arrays.copyOf(edits, cap);
    }

    private void growCut(int need) {
        final int cap = Math.max(need, cutCost.length << 1);
        cutX = new int[cap];
        cutY = new int[cap];
        cutZ = new int[cap];
        cutMode = new int[cap];
        cutMove = new int[cap];
        cutCost = new float[cap];
    }

    /** Relaxes a shortcut search's candidates. */
    private final class Sink implements CandidateSink {
        int current, currentMode, move;
        float currentG;
        private int sx, sy, sz, tx, ty, tz;     // the shortcut's two ends
        private float invLen;                   // 1 / its straight length, for the stay-on-the-line tie-break
        private float limit;                    // a shortcut must arrive at or under this

        void aim(int sx, int sy, int sz, int tx, int ty, int tz, float limit) {
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.tx = tx;
            this.ty = ty;
            this.tz = tz;
            this.limit = limit;
            float dx = tx - sx, dy = ty - sy, dz = tz - sz;
            float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            invLen = len > 0f ? 1f / len : 0f;
        }

        @Override
        public void accept(int nx, int ny, int nz, float cost, EditScratch scratch) {
            accept(nx, ny, nz, cost, scratch, currentMode);
        }

        @Override
        public void accept(int nx, int ny, int nz, float cost, EditScratch scratch, int destMode) {
            if (scratch != null && scratch.hasEdits()) return;
            final float g = currentG + cost;
            final float oct = BlockPathfinder.octile(nx, ny, nz, tx, ty, tz, 1f);
            if (g + PRUNE_RATE * oct > limit) return;
            if (bound != null && !bound.allows(nx, ny, nz)) return;
            if (field != null && field.isBlocked(nx, ny + 1, nz)) return;
            final BlockPathfinder.Nodes ns = nodes;
            final int row = ns.intern(BlockPathfinder.key(nx, ny, nz, destMode), nx, ny, nz, destMode);
            if (g >= ns.g[row]) return;
            // Distance from the straight line between the ends: orders equal-f nodes only, so open ground is
            // crossed in one file of nodes (the same tie-break as the main heuristic).
            final float px = nx - sx, py = ny - sy, pz = nz - sz, dx = tx - sx, dy = ty - sy, dz = tz - sz;
            final float cx = py * dz - pz * dy, cy = pz * dx - px * dz, cz = px * dy - py * dx;
            ns.g[row] = g;
            ns.f[row] = g + hWeight * oct
                    + BlockPathfinder.H_TIE * invLen * (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
            ns.parent[row] = current;
            ns.move[row] = move;
            ns.push(row);
        }
    }
}
