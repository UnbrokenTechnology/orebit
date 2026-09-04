package com.orebit.mod.pathfinding.blockpathfinder;

import java.util.List;

import com.orebit.mod.pathfinding.blockpathfinder.movements.Ascend;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Climb;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Descend;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Diagonal;
import com.orebit.mod.pathfinding.blockpathfinder.movements.DiagonalAscend;
import com.orebit.mod.pathfinding.blockpathfinder.movements.DiagonalDescend;
import com.orebit.mod.pathfinding.blockpathfinder.movements.DiagonalParkour;
import com.orebit.mod.pathfinding.blockpathfinder.movements.DiagonalSprintSwim;
import com.orebit.mod.pathfinding.blockpathfinder.movements.EndSprintSwim;
import com.orebit.mod.pathfinding.blockpathfinder.movements.ExitWater;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Fall;
import com.orebit.mod.pathfinding.blockpathfinder.movements.MineDown;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Parkour;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Pillar;
import com.orebit.mod.pathfinding.blockpathfinder.movements.RideBubbleColumn;
import com.orebit.mod.pathfinding.blockpathfinder.movements.SprintSwim;
import com.orebit.mod.pathfinding.blockpathfinder.movements.StartSprintSwim;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Surface;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Swim;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse;
import com.orebit.mod.pathfinding.blockpathfinder.movements.WalkOff;

/**
 * The set of {@link Movement} strategies the block A* expands each node with (MOVEMENT-DESIGN.md §7).
 * Movements are stateless singletons, so one shared, immutable list serves every pathfind. Widening the
 * bot's repertoire (climb, parkour, swim, break/place — Tiers 2–3) is adding an entry here plus its
 * class; the search loop and the existing movements never change — EXCEPT the unrolled per-pop dispatch
 * in {@code BlockPathfinder.findPath}, which calls each singleton below directly (one statically-bound call
 * site per concrete class — the docs/Optimizations/01_block_reading.md §4 anti-megamorphism mechanism — so
 * the fields are typed as their CONCRETE classes, never {@link Movement}) and is pinned to {@link #TIER1}'s
 * order by {@code UnrolledDispatchOrderTest}. Adding a movement = a field here + a TIER1 entry + one unrolled
 * call + one {@code TIER1_UNROLLED} entry; the test fails until all four agree.
 */
public final class MovementRegistry {

    private MovementRegistry() {}

    public static final Traverse TRAVERSE = new Traverse();
    public static final Diagonal DIAGONAL = new Diagonal();
    public static final Ascend ASCEND = new Ascend();
    public static final Descend DESCEND = new Descend();
    public static final Fall FALL = new Fall();
    public static final Pillar PILLAR = new Pillar();
    public static final MineDown MINE_DOWN = new MineDown();
    public static final Swim SWIM = new Swim();
    public static final SprintSwim SPRINT_SWIM = new SprintSwim();
    public static final StartSprintSwim START_SPRINT_SWIM = new StartSprintSwim();
    public static final Surface SURFACE = new Surface();
    public static final Climb CLIMB = new Climb();
    public static final Parkour PARKOUR = new Parkour();
    public static final DiagonalParkour DIAGONAL_PARKOUR = new DiagonalParkour();
    public static final WalkOff WALK_OFF = new WalkOff();
    public static final DiagonalSprintSwim DIAGONAL_SPRINT_SWIM = new DiagonalSprintSwim();
    public static final RideBubbleColumn RIDE_BUBBLE_COLUMN = new RideBubbleColumn();
    public static final EndSprintSwim END_SPRINT_SWIM = new EndSprintSwim();
    /** The UPRIGHT water exit ({@link Surface} is the prone one). Restores the shape {@code Ascend}'s R1 gate
     *  removed from a fluid stance on 2026-08-01 — as its own class, so R1 stays intact. */
    public static final ExitWater EXIT_WATER = new ExitWater();
    /** The dry 3-axis pair (DESIGN-diagonal-vertical-moves.md): Diagonal's corner rule fused with
     *  Ascend's jump / Descend's controlled step-down — the moves that realize the region tier's vertex
     *  corner chain (DESIGN-region-corner-crossing-v2.md §2.1). */
    public static final DiagonalAscend DIAGONAL_ASCEND = new DiagonalAscend();
    public static final DiagonalDescend DIAGONAL_DESCEND = new DiagonalDescend();

    /**
     * Tier 1 (ground + water): walk + step-assist, diagonal walk, jump-up-1, step-down-1, safe drop, the
     * vertical-in-place pair pillar-up / mine-down, the fluid pair upright-swim (six-directional — the
     * MEDIUM move) / prone sprint-swim (fast lateral only), the pose transitions start-sprint-swim /
     * end-sprint-swim (STANDING↔PRONE in place, the stateful sprint-swim rule) plus surface (the prone
     * crawl-out onto a bank, the one exit with no headroom to stand up in), ladder/vine climb, and the
     * gap-jump pair (cardinal parkour — flat/rising/falling landings — and its diagonal counterpart,
     * mirroring the Traverse/Diagonal split).
     * Every move self-gates: the ground moves on {@code MODE_STANDING}, the sprint-swim + surface on
     * {@code MODE_PRONE}, Pillar/MineDown on place/break caps, the swim moves on the presence of water, the
     * climb on a climbable feet/neighbour cell — so a walk-only bot on dry land still gets only the plain
     * ground moves and never changes pose. WalkOff (a no-jump gap-1/descend-1 crossing) is appended last;
     * it self-gates on a jump-REFUSED start cell (honey / cobweb-body / low ceiling), so where a jump is
     * legal Parkour owns the destination and WalkOff stays silent — the honey crosser without a hijack.
     *
     * <p><b>Order matters on cost ties only</b>: relaxation rejects non-strict improvements, so the
     * earlier-listed movement wins an equal-g destination. New movements are appended at the END so the
     * verified moves keep tie priority (Climb's grab ties Traverse's flat step at {@code FLAT_COST}; the
     * plain walk should win the tie); {@code nodes.move[]} stores the per-search list index and is never
     * persisted, so appending is unconditionally safe.
     */
    public static final List<Movement> TIER1 =
            List.of(TRAVERSE, DIAGONAL, ASCEND, DESCEND, FALL, PILLAR, MINE_DOWN, SWIM, SPRINT_SWIM,
                    START_SPRINT_SWIM, SURFACE, CLIMB, PARKOUR, DIAGONAL_PARKOUR, WALK_OFF,
                    DIAGONAL_SPRINT_SWIM, RIDE_BUBBLE_COLUMN, END_SPRINT_SWIM, EXIT_WATER,
                    DIAGONAL_ASCEND, DIAGONAL_DESCEND);
}
