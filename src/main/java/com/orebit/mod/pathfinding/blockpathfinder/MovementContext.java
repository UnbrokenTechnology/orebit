package com.orebit.mod.pathfinding.blockpathfinder;

import com.orebit.mod.pathfinding.blockpathfinder.cuboid.Axes;
import com.orebit.mod.pathfinding.blockpathfinder.cuboid.Cuboid;
import com.orebit.mod.pathfinding.blockpathfinder.cuboid.NavGridCuboidsView;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Ascend;
import com.orebit.mod.worldmodel.navblock.NavBlock;
import com.orebit.mod.worldmodel.pathing.NavFlags;
import com.orebit.mod.worldmodel.pathing.NavGridView;
import com.orebit.mod.worldmodel.pathing.TraversalGrid;

import net.minecraft.world.level.block.Blocks;

/**
 * The world-and-bot context a {@link Movement} reads while expanding a node: the {@link NavGridView}
 * (the cheap "is it built" gate + live per-cell geometry) and the {@link
 * BotCaps}. It also hosts the small set of geometry <i>predicates</i> every Tier 1 movement shares —
 * {@link #passable}, {@link #standable}, {@link #topYOf} — so each movement reads facts through one
 * vocabulary rather than re-deriving bit extraction. (These live on the context, a per-pathfind smart
 * object, not a static helper class.)
 *
 * <p>Single-threaded per pathfind (the underlying {@link NavGridView} reuses a cursor), matching the
 * search.
 */
public final class MovementContext {

    // ---- Vertical-clearance physics (canon; ALL heights in SIXTEENTHS of a block) ----------------------
    // A floor cell's real surface is its block base plus the NavBlock topY fraction (16 = full block,
    // 8 = bottom slab). Every "can I gain that floor" rule is therefore a RISE test between two real
    // surfaces, not a block-level compare: rise = dyBlocks·16 + destTopY − startTopY (see #rise). The
    // two budgets below are the only two vertical gains vanilla locomotion offers.

    /**
     * Sixteenths of rise ONE vanilla jump clears: the jump apex is 1.25 blocks above the feet
     * ({@code vy₀ = 0.42} with per-tick {@code vy ← (vy − 0.08)·0.98} peaks at ~1.25), and
     * {@code 1.25 × 16 = 20}. A move that must gain more than this between the START floor's top and
     * the DESTINATION floor's top cannot be jumped: e.g. slab → full block one level up is
     * {@code 16 + 16 − 8 = 24 > 20} (you cannot ascend 1.5 blocks), while full → full one up is
     * {@code 16 + 16 − 16 = 16 ≤ 20} (the everyday Ascend).
     */
    public static final int JUMP_RISE = 20;

    /**
     * Sixteenths of rise the vanilla step assist (0.6-block auto-step) clears without a jump:
     * {@code 9/16 = 0.5625 ≤ 0.6 < 10/16 = 0.625}, so 9 is the largest whole-sixteenth lip that fits
     * under the 0.6 threshold. (The historical value here was 10 — {@code 10/16 = 0.625 > 0.6} — which
     * over-admitted exactly-10-sixteenth lips; reconciled to the physics.) Measured between the two
     * floors' real tops via {@link #rise}: onto a slab one level up from a full block is
     * {@code 16 + 8 − 16 = 8 ≤ 9} (auto-step), from a slab onto the same slab-step is
     * {@code 16 + 8 − 8 = 16 > 9} (needs the jump).
     */
    public static final int STEP_ASSIST_MAX_RISE = 9;

    /**
     * Smallest fluid {@code amount} (1&ndash;8, {@link NavBlock#fluidLevel}) whose surface rises above a
     * STANDING bot's eyes, so that vanilla will let it ENTER the prone sprint-swim pose. Derived, not tuned:
     * the eye sits at {@code feetY + 1.62} inside the head cell, so the fluid's surface must clear
     * {@code 1.62 - 1 = 0.62} of that cell, and {@code FlowingFluid.getOwnHeight} is {@code amount / 9F} —
     * {@code 6/9 = 0.667 > 0.62}, while {@code 5/9 = 0.556} falls short.
     * <p>Six also holds on 1.17&ndash;1.20.4, where vanilla probes {@code getEyeY() - 1/9} and the true bar
     * is 5: a stricter threshold can only ever decline a move, never invent one. See
     * {@link #eyesSubmergedWithHeadIn} for the full derivation and the version sweep behind it.
     */
    public static final int EYE_SUBMERGE_MIN_AMOUNT = 6;

    /**
     * The rise (sixteenths, negative = a drop) from standing on a floor with collision top
     * {@code startTopY} to standing on a floor {@code dyBlocks} block-levels away with collision top
     * {@code destTopY}: {@code dyBlocks·16 + destTopY − startTopY}. The single derivation point every
     * height-aware gate ({@link #STEP_ASSIST_MAX_RISE} / {@link #JUMP_RISE}) measures against — static
     * integer math, JIT-inlined, hot-path safe.
     */
    public static int rise(int dyBlocks, int destTopY, int startTopY) {
        return dyBlocks * 16 + destTopY - startTopY;
    }

    /**
     * The height (sixteenths, within the floor cell) of the surface the bot's feet rest on at node
     * {@code (x,y,z)} — the START-side input to every {@link #rise} test. For a {@link #standable}
     * floor this is its real collision top ({@code topY}: 16 full block, 8 slab, 2 repeater plate).
     * For a NON-standable "floor" it is <b>16</b>: the floor-cell convention gives float nodes a
     * non-solid floor (a surface-swim node's floor is the water cell below the feet — Swim decision C —
     * and a climb node's can be the ladder/vine), and such a bot's feet ride at the cell boundary
     * {@code y+1.0}, exactly where a full-block top would put them — so water/climb starts keep their
     * historical rise arithmetic (a shore exit is NOT a 16/16-deficit jump). One path-edit-aware
     * descriptor read (a PLACED floor correctly reads as the full cube).
     */
    public int floorSurface(int x, int y, int z) {
        return floorSurface(descriptorAt(x, y, z));
    }

    /** {@link #floorSurface(int, int, int)} on an already-read floor descriptor (read-once form —
     *  INVENTORY-per-move-cell-reads.md §7.1: the takeoff movements resolved the floor cell 3-5 times). */
    public int floorSurface(long floorDesc) {
        return NavBlock.isStandable(floorDesc) ? NavBlock.topY(floorDesc) : 16;
    }

    // Stair FACING (NavBlock ordinal 0=N 1=E 2=S 3=W) as an (dx,dz) step — the side a BOTTOM stair's HIGH
    // 16/16 half sits on (StairVoxelProbe). N=(0,-1) E=(1,0) S=(0,1) W=(-1,0).
    private static final int[] FACING_DX = {0, 1, 0, -1};
    private static final int[] FACING_DZ = {-1, 0, 1, 0};

    /** No openable (door / open trapdoor) blocks the current node's exit (the value {@link #currentDoorEdge}
     *  holds per pop off any openable). Any cardinal ordinal (0..3) is distinct from this, so a plain field
     *  compare never false-triggers. */
    public static final int EDGE_NONE = -1;

    // ---- Shared exit-openable verdict (the three outcomes of {@link #exitDoorDecision}) ----------------
    /** No intact feet/head openable blocks this horizontal exit — proceed exactly as if there were none. */
    public static final int EXIT_CLEAR = 0;
    /** Every blocking feet/head openable can be soundly toggled — fold the SET(s) to leave
     *  ({@link #foldExitDoorToggle}). */
    public static final int EXIT_TOGGLE = 1;
    /** A blocking feet/head openable cannot be toggled away (iron / flag-off / an unsound close that would
     *  intersect the standing bot) — the direction is skipped. */
    public static final int EXIT_BLOCKED = 2;

    /**
     * The cardinal edge ordinal (0=N 1=E 2=S 3=W) of a pure-cardinal step {@code (dx,dz)} — the inverse of
     * {@link #FACING_DX}/{@link #FACING_DZ}, used by the door edge checks to name the edge a horizontal move
     * crosses. Assumes exactly one of {@code dx}/{@code dz} is non-zero (every Tier-1 horizontal move is cardinal).
     */
    public static int ordinalOf(int dx, int dz) {
        if (dz < 0) return 0; // N
        if (dx > 0) return 1; // E
        if (dz > 0) return 2; // S
        return 3;             // W
    }

    /**
     * The collision top surface (sixteenths) of floor descriptor {@code d} as seen from the horizontal
     * edge {@code (edgeDx,edgeDz)} — the direction from THIS cell toward the neighbour whose transition is
     * being priced. For a BOTTOM stair this is the DIRECTIONAL surface: the raised step spans the cell's
     * FULL WIDTH on its facing side, so only the edge OPPOSITE the facing reads the low {@code 8}; the
     * facing edge and BOTH perpendicular edges read {@code 16}. For a TOP stair (flat 16/16 top) or any
     * non-stair this is simply {@link NavBlock#topY} — so every non-stair call is byte-identical to the old
     * scalar {@code topYOf}, and the stair branch is gated behind one predictable {@link NavBlock#isStair}
     * test on the hot path.
     *
     * <p><b>Corrected 2026-08-14 — the perpendicular edges used to read 8</b>, documented as a conservative
     * "straight-stair approximation, corners ignored per v1 scope". It is not conservative, and
     * {@code StairCollisionTruthTest} measures vanilla saying so:
     * <pre>
     *     facing=north | N=16 E=16 S= 8 W=16
     *     facing=east  | N=16 E=16 S=16 W= 8
     * </pre>
     * Under-reporting a surface is only safe for the START of a move, where it makes the rise look BIGGER.
     * On the DESTINATION it makes the rise look SMALLER and admits a step the bot cannot make: {@code
     * Traverse} asks {@code directionalTopY(dest, −d)}, so a SOUTH-facing stair entered from the WEST
     * reported 8, the rise gate saw {@code 0.5 ≤ STEP_ASSIST_MAX_RISE} instead of a full {@code 1.0}, and
     * the walk was emitted into the SIDE of the step. Convicted on the flagship at {@code (205,-38,57)}:
     * the bot pressed {@code fwd=1.00} into that face with {@code hcol=true} for 3400 ticks, one block below
     * where its own plan believed it stood, with no envelope to catch it (owner-diagnosed).
     */
    // STATIC (2026-08-14): it reads no instance state, and the EXECUTOR needs the identical rule for a LIVE
    // block ({@code AllyBotEntity.surfaceTopYToward}) rather than a second hand-copy of it. Existing
    // {@code ctx.directionalTopY(...)} call sites compile unchanged.
    public static int directionalTopY(long d, int edgeDx, int edgeDz) {
        if (NavBlock.isStair(d) && NavBlock.stairHalf(d) == 0) {
            int f = NavBlock.stairFacing(d);
            // Low only ACROSS FROM the facing; the step's full width keeps both perpendicular edges high.
            return (edgeDx == -FACING_DX[f] && edgeDz == -FACING_DZ[f]) ? 8 : 16;
        }
        return NavBlock.topY(d);
    }

    /**
     * The START-side surface height toward edge {@code (edgeDx,edgeDz)} — {@link #floorSurface} made
     * directional for a stair takeoff cell. Non-standable floors keep the {@code 16} float-node convention
     * (water/climb starts); a standable stair reports its {@link #directionalTopY} toward the move; every
     * other standable floor reports its plain {@code topY} (identical to {@code floorSurface}). One
     * descriptor read (path-edit-aware), same as {@code floorSurface}.
     */
    public int floorSurfaceToward(int x, int y, int z, int edgeDx, int edgeDz) {
        long d = descriptorAt(x, y, z);
        return NavBlock.isStandable(d) ? directionalTopY(d, edgeDx, edgeDz) : 16;
    }

    /**
     * Whether the TAKEOFF FLOOR cell {@code (x,y,z)} is GENUINE SOLID FOOTING a running jump can launch
     * from: {@link #standable} (a real solid top the bot stands ON) <b>AND</b> not a {@link
     * NavBlock#isClimbable climbable} (ladder / scaffolding / vine family). A climbable is a CLIMBING
     * state, not a ground state — vanilla gives NO {@code 0.42} horizontal launch off a ladder/vine: the
     * jump key only climbs UP faster and horizontal input merely EJECTS the bot from the climbable, so a
     * jump whose takeoff cell is a climbable is physically impossible. This is the single "you can only
     * initiate a jump from solid ground" gate the jump-takeoff movements ({@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Parkour}/{@code DiagonalParkour}) test at the
     * top of {@code candidates}. A VINE (empty shape) is caught by {@code standable} (it is not
     * solid-topped); a LADDER is a {@link NavBlock#SHAPE_OTHER} with a full-block collision top, so it
     * reads {@code standable == true} and is caught by the {@link NavBlock#isNarrowTop} term. SCAFFOLDING
     * deliberately PASSES — standing on the deck is standing on solid ground, and the climbable is below
     * the feet rather than in them. Without this gate a mid-vine/-ladder node — which {@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Climb} keeps at {@link #MODE_STANDING} — is
     * silently offered a jump ({@link #floorSurface} even reports the {@code 16} full-block sentinel for a
     * non-standable floor, so the envelope treats a vine takeoff as a full block).
     *
     * <p>Reads the floor descriptor the SAME way {@link #reducesJump} / {@link #floorSurface} do
     * (path-edit-aware, so a PLACED floor reads as solid) — one descriptor read + two bit tests, hot-path
     * lean. A standable NON-climbable floor (stone / slab / stair / farmland / soul sand / honey — honey
     * is refused separately by {@link #reducesJump}) passes unchanged, so ordinary parkour is not
     * narrowed; an UNBUILT floor reads air ⇒ not standable ⇒ {@code false} (never jump from unknown,
     * matching the other takeoff gates).
     */
    public boolean solidFooting(int x, int y, int z) {
        return solidFooting(descriptorAt(x, y, z), x, y, z);
    }

    /**
     * {@link #solidFooting(int, int, int)} with the FLOOR descriptor already in hand (read-once form,
     * §7.1). Only the floor half is supplied: the FEET test below is a different cell and is still read
     * here, so this saves exactly the one duplicate resolve of {@code (x,y,z)} and nothing else.
     */
    public boolean solidFooting(long floorDesc, long feetDesc) {
        if (!parkourLandable(floorDesc)) return false;
        return !NavBlock.isClimbable(feetDesc);
    }

    /**
     * {@link #solidFooting(int, int, int)} with the FLOOR descriptor in hand but the FEET cell still read
     * here (the pre-resident read-once form). Prefer {@link #solidFooting(long, long)} with the node's
     * resident {@link #nodeFeetDesc()} — same two tests, zero reads.
     */
    public boolean solidFooting(long d, int x, int y, int z) {
        // FLOOR: a real, FULL-FACED support. There are exactly two physical reasons a jump can't launch
        // (owner ruling 2026-08-01) — no solid ground under you, or a climbable occupying your FEET cell
        // (which truncates the 0.42 impulse to the 0.2 climb). Being *above* a climbable is neither, so
        // the old "floor must not be climbable" term was too strong: it refused the SCAFFOLD DECK, where
        // the deck IS solid ground and the climbable is below the feet, not in them — a perfectly legal
        // vanilla jump. Corrected to standable-minus-NARROW_TOP (== parkourLandable):
        //   vine        — not standable (empty shape)                      -> refused, no support at all
        //   ladder      — standable but NARROW_TOP (3/16 plate)            -> refused, see below
        //   scaffolding — standable, full-faced                            -> ALLOWED (the fix)
        // The ladder refusal is now carried by the term that actually means it. Vanilla WOULD let you
        // jump off a ladder's plate, but planning it opens the alternating ladder/air/ladder ascent, which
        // is only geometrically real when the ladders swap sides for headroom — and FACING is not packed
        // in the descriptor. Refusing narrow posts as a TAKEOFF is the same ruling that already refuses
        // them as a precision LANDING (parkourLandable), for the same body-overhang reason.
        if (!parkourLandable(d)) return false;
        // FEET: the cell (x,y+1,z) must be non-climbable. Vanilla truncates a grounded jump whose feet
        // START inside a climbable back to the 0.2 climb (the post-move overwrite re-tests onClimbable) —
        // the 0.42 launch never happens, so a takeoff with feet in a floor vine (walk-in stance, reachable
        // since forever) or in a ladder cell above a solid floor (the sink-in hang stance) is physically
        // impossible (NOTES-movement-physics.md §3/§5). One extra descriptor read per takeoff gate; the
        // launch-refusal semantics extend to WalkOff honestly (the ±0.15 climbable clamp kills its
        // momentum-preserving crossing).
        return !NavBlock.isClimbable(descriptorAt(x, y + 1, z));
    }

    /**
     * Whether a jump IMPULSE exists at the node whose floor cell is {@code (x,y,z)} — the gate for
     * jump-requiring moves that must stay legal from a FLUID floor (owner ruling 2026-08-19, the
     * flagship vine-curtain conviction at (196,123,330)). {@link #solidFooting} is the launch gate for
     * the GROUND jumps (Ascend/Parkour/DiagonalParkour/WalkOff): it demands a full-faced standable
     * floor, which also refuses WATER — correct for a horizontal launch, wrong for {@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Pillar}, whose flooded-shaft form (held jump
     * = swim-up, place below) has always been admitted via {@code floorSurface}'s 16-sentinel. This
     * predicate is the ruling's own two-part statement, no more:
     * <ul>
     *   <li><b>FEET in a climbable</b> — refused. The jump input climbs instead of launching (vanilla
     *       truncates the 0.42 impulse to the 0.2 climb); vine, ladder and scaffolding feet alike.</li>
     *   <li><b>A no-collision climbable FLOOR</b> (climbable and NOT standable: vine, ladder) —
     *       refused. That is the crest-float stance ({@code Climb} §3.4 EXIT-TOP): held jump merely
     *       holds altitude at the column top; there is no surface to push off.</li>
     * </ul>
     * A scaffolding DECK passes (standable floor — the climbable is below the feet, not in them), and a
     * water floor passes (not climbable — held jump genuinely lifts). Two descriptor reads, same cost
     * shape as {@link #solidFooting}.
     */
    public boolean canJumpFrom(int x, int y, int z) {
        if (NavBlock.isClimbable(descriptorAt(x, y + 1, z))) return false;
        long floor = descriptorAt(x, y, z);
        return !(NavBlock.isClimbable(floor) && !NavBlock.isStandable(floor));
    }

    /**
     * {@link #canJumpFrom(int, int, int)} with BOTH cells already in hand (read-once form, §7.1): {@code
     * feetDesc} is the FEET cell {@code (x,y+1,z)} and {@code floorDesc} the FLOOR cell {@code (x,y,z)},
     * each read the same path-edit-aware way {@code descriptorAt} would. Same two tests, zero grid reads.
     */
    public boolean canJumpFrom(long feetDesc, long floorDesc) {
        if (NavBlock.isClimbable(feetDesc)) return false;
        return !(NavBlock.isClimbable(floorDesc) && !NavBlock.isStandable(floorDesc));
    }

    /**
     * Whether the TAKEOFF FLOOR cell {@code (x,y,z)} — the standable cell a jump move launches FROM, the
     * same cell {@link #floorSurface} reads — is a {@link NavBlock#reducesJump REDUCED-JUMP} floor (honey
     * block, jump factor 0.5): the jump apex there (~0.384 blocks) clears nothing, so every jump-takeoff
     * movement ({@link com.orebit.mod.pathfinding.blockpathfinder.movements.Ascend}/{@code Pillar}/{@code
     * Parkour}/{@code DiagonalParkour}) refuses at the top of its {@code candidates}. Reads the floor
     * descriptor the SAME way {@link #floorSurface} does (path-edit-aware) so jump-factor and topY agree on
     * the identical cell; an UNBUILT floor reads as air (jump factor 1.0), so this returns {@code false} —
     * never gate on unknown. One descriptor read + bit test.
     */
    public boolean reducesJump(int x, int y, int z) {
        return NavBlock.reducesJump(descriptorAt(x, y, z));
    }

    /** {@link #reducesJump(int, int, int)} on an already-read floor descriptor (read-once form, §7.1). */
    public boolean reducesJump(long floorDesc) {
        return NavBlock.reducesJump(floorDesc);
    }

    /**
     * Whether the bot's TAKEOFF BODY space over floor {@code (x,y,z)} — the feet cell {@code (x,y+1,z)} and
     * head cell {@code (x,y+2,z)} the bot occupies while standing here — holds a {@link NavBlock#TRANSIT_HEAVY
     * HEAVY through-slow} block (cobweb, the only vanilla case). A cobweb the body is INSIDE applies vanilla's
     * {@code stuckSpeedMultiplier} to the WHOLE move vector each tick — the Y component too ({@code
     * Entity.move}: {@code vec3 = vec3.multiply(stuckSpeedMultiplier)}), and cobweb's Y multiplier is {@code
     * 0.05} ({@code WebBlock.entityInside} → {@code new Vec3(0.25, 0.05, 0.25)}), so a jump's {@code 0.42}
     * take-off velocity becomes {@code 0.021} — apex ~0.021 blocks, un-jumpable (owner-verified in-game: only
     * step-assist leaves a cobweb, never a jump). So the jump-takeoff movements ({@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Ascend}/{@code Pillar}/{@code Parkour}/{@code
     * DiagonalParkour}) refuse at the top of their {@code candidates}; the WALKING moves are deliberately not
     * gated (walking / step-assist through cobweb is fine).
     *
     * <p>This is the BODY cell, distinct from {@link #reducesJump}'s FLOOR cell (honey, a solid block you
     * stand ON): honey throttles jump power via {@code getJumpFactor}, cobweb throttles jump velocity via the
     * stuck multiplier of the passable block you stand IN. Only HEAVY qualifies: the LIGHT through-slow blocks
     * (sweet berry bush Y {@code 0.75} → apex ~0.76; powder snow Y {@code 1.5} → boosts) leave a jumpable
     * apex, so this returns {@code false} for them — the existing HEAVY/LIGHT split IS the vertical-jump-kill
     * discriminator, no new descriptor bit needed.
     *
     * <p>Hot-path lean: reads the floor cell's precomputed {@link NavFlags#SLOW_TRANSIT} prefilter first —
     * the common (no through-slow block in the body) case is one bit test with ZERO extra grid reads. Only
     * when that fires (rare) are the two body descriptors read to distinguish HEAVY (gate) from LIGHT (don't).
     * The prefilter is column-local and seam-exact (see {@link #bodyTransitCost(int, int, int, int)}), and an
     * UNBUILT floor reads flags {@code 0} → {@code false} (never gate on unknown), matching {@code
     * reducesJump}.
     */
    public boolean noJumpFromBody(int x, int y, int z) {
        return noJumpFromBody(flagsAt(x, y, z), x, y, z);
    }

    /** {@link #noJumpFromBody(int, int, int)} with the floor cell's {@link NavFlags} word {@code flags}
     *  already read (read-once form, §7.1) — the two body descriptors are still read on the rare prefilter hit. */
    public boolean noJumpFromBody(int flags, int x, int y, int z) {
        if (!NavFlags.slowTransit(flags)) return false;
        return NavBlock.transitSlow(descriptorAt(x, y + 1, z)) == NavBlock.TRANSIT_HEAVY
                || NavBlock.transitSlow(descriptorAt(x, y + 2, z)) == NavBlock.TRANSIT_HEAVY;
    }

    /** {@link #noJumpFromBody(int, int, int)} with the floor flags AND both body descriptors resident
     *  ({@link #nodeFloorFlags()} / {@link #nodeFeetDesc()} / {@link #nodeHeadDesc()}) — same prefilter,
     *  same two tests, zero reads. */
    public boolean noJumpFromBody(int flags, long feetDesc, long headDesc) {
        if (!NavFlags.slowTransit(flags)) return false;
        return NavBlock.transitSlow(feetDesc) == NavBlock.TRANSIT_HEAVY
                || NavBlock.transitSlow(headDesc) == NavBlock.TRANSIT_HEAVY;
    }

    /**
     * Whether the bot's TAKEOFF BODY space over floor {@code (x,y,z)} — the feet cell {@code (x,y+1,z)} and
     * head cell {@code (x,y+2,z)} — holds a {@link NavBlock#TRANSIT_LIGHT LIGHT through-slow} block (sweet
     * berry bush / powder snow): the {@code occBucket} input to {@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.ParkourEnvelope}. A jump launched with a body
     * cell inside a slow block loses horizontal reach (berry's {@code stuckSpeedMultiplier} scales the whole
     * move vector), so the envelope reads a TIGHTER row — this predicate is that row's gate.
     *
     * <p>Prefiltered on the floor's {@link NavFlags#SLOW_TRANSIT} bit exactly like {@link #noJumpFromBody}
     * (one bit test, zero grid reads in the common clear case); an UNBUILT floor reads flags {@code 0} →
     * {@code false} (never gate on unknown). Powder snow is ALSO {@code TRANSIT_LIGHT}; pricing it with the
     * berry row (marginally tighter) is deliberate and safe — a slow body cell may only ever REDUCE reach,
     * never fabricate it (see {@code ParkourEnvelope}'s no-help clamp). {@link #noJumpFromBody} has already
     * refused the HEAVY (cobweb) case before any jump move consults this, so a set prefilter here is LIGHT.
     */
    public boolean bodyTransitLight(int x, int y, int z) {
        return bodyTransitLight(flagsAt(x, y, z), x, y, z);
    }

    /** {@link #bodyTransitLight(int, int, int)} with the floor cell's {@link NavFlags} word {@code flags}
     *  already read (read-once form, §7.1) — same prefilter, same rare body reads, one resolve fewer. */
    public boolean bodyTransitLight(int flags, int x, int y, int z) {
        if (!NavFlags.slowTransit(flags)) return false;
        return NavBlock.transitSlow(descriptorAt(x, y + 1, z)) == NavBlock.TRANSIT_LIGHT
                || NavBlock.transitSlow(descriptorAt(x, y + 2, z)) == NavBlock.TRANSIT_LIGHT;
    }

    /** {@link #bodyTransitLight(int, int, int)} with the floor flags AND both body descriptors resident —
     *  same prefilter, same two tests, zero reads. */
    public boolean bodyTransitLight(int flags, long feetDesc, long headDesc) {
        if (!NavFlags.slowTransit(flags)) return false;
        return NavBlock.transitSlow(feetDesc) == NavBlock.TRANSIT_LIGHT
                || NavBlock.transitSlow(headDesc) == NavBlock.TRANSIT_LIGHT;
    }

    /**
     * Sentinel a {@link #packedAt} read returns for an unbuilt cell — re-exported from {@link
     * NavGridView#UNBUILT} so a movement compares against it without importing the grid view.
     */
    public static final int UNBUILT = NavGridView.UNBUILT;

    /**
     * Quantized hardness value {@link NavBlock} uses for an unbreakable block (bedrock, barrier, …):
     * such a cell can never be folded into a break-set however capable the bot.
     */
    public static final int UNBREAKABLE_HARDNESS = 255;

    // ---- Movement MODE — the hitbox/pose state carried in the search node key (x,y,z,mode) -------------
    // A small dimension so the same cell visited in a different pose is a DISTINCT search row: it lets the
    // search model state moves whose legal continuations depend on how you arrived (sprint-swim must
    // INITIATE in 2-deep water, then RETAINS the prone pose through 1-deep). A movement gates on the current
    // node's mode via {@link #mode()}; the transition moves (StartSprintSwim / Surface) emit a destination in
    // a new mode via the mode-carrying CandidateSink.accept overloads.
    //
    // There are only TWO modes because vanilla has only two relevant POSES: standing and prone. Vanilla has
    // NO separate "crawl" pose — going prone under a 1-tall ceiling on land uses the SAME Pose.SWIMMING
    // (0.6-tall hitbox) as sprint-swimming. So a single PRONE mode covers both sprint-swim and (future)
    // crawl; whether a PRONE node behaves as swim or crawl is decided by the cell's water-ness at expansion
    // time (geometry), NOT a second mode bit. The key reserves 2 bits, leaving room if a third pose ever
    // proves necessary.

    /** Upright (1.8-tall hitbox) — the default/start mode; all ground moves + surface Swim live here. */
    public static final int MODE_STANDING = 0;
    /**
     * Prone (0.6-tall, {@code Pose.SWIMMING}) — entered via StartSprintSwim (2-deep water) or, later,
     * StartCrawl (low ceiling). In water it's sprint-swim; on land in a 1-tall gap it's crawl — same pose,
     * the medium is read from geometry. Left via Surface/StandUp back to {@link #MODE_STANDING}.
     */
    public static final int MODE_PRONE = 1;

    // ---- Break / place cost model (REAL TICKS — PRD §10 Phase 1d, physically-derived-costs) ------------
    // The whole search cost unit is real game ticks (20 = 1 s); break and place costs are the actual time
    // (and, for place, the inventory value) the bot spends, NOT tuned magic numbers. Break cost is the
    // resident mining-tick table (MiningModel); place cost is a tick-to-place plus an inventory premium.

    /**
     * The DEFAULT flat cost (ticks) charged per block placed — NOT a physical placement time. Placing a block
     * in-game is ~1 tick (face, reach, interact); this {@code 6} is a deliberate <b>behavioral "reluctance to
     * place"</b> penalty: the place interaction plus a few ticks of positioning/facing overhead beyond the bare
     * move, plus a bias against needless scaffolding (so A* prefers walking or digging around to building when a
     * comparable route exists). It is intentionally well below the old Baritone-seeded {@code 20} — at {@code 6}
     * against a ~4.6-tick walk the bot is appreciably more build-happy (it will pillar/bridge a short way rather
     * than take a long detour), which is the intended trade.
     *
     * <p>This static value is the DEFAULT and the value the headless/benchmark/trace/test paths use (they pass
     * no live bot). It is also what {@link com.orebit.mod.pathfinding.blockpathfinder.cuboid.GoalForcedCost}
     * derives its anti-flood pillar premium from (the heuristic probe has no per-bot context). A live follower's
     * actual g-cost place base is the configurable {@code placement.placeBaseCost} knob, threaded in via {@link
     * InventoryView#placeBaseCost()} (this constant is the fallback when no snapshot is supplied).
     */
    public static final float PLACE_BASE_COST = 6.0f;

    /**
     * Extra ticks charged when a placement <b>consumes a real carried block</b> ({@code
     * placement.consumesBlocks} on) — Steve's "premium for the cost of the placed block." Spending one of the
     * bot's finite blocks is worth more than the place TIME alone: this surcharge makes A* prefer a route that
     * doesn't burn inventory when a comparable one exists, and biases pillaring/bridging toward the shortest
     * block spend. A flat premium (not a per-item market price) because the feasibility model is a cheap scalar
     * budget, not a per-type valuation (Baritone-style); when {@code consumesBlocks} is off (the default —
     * infinite conjured supply) it is NOT charged, so today's behaviour is unchanged. ~½ a place-time, enough
     * to tilt ties without dominating the real time cost.
     */
    public static final float PLACE_INVENTORY_PREMIUM = 10.0f;

    /**
     * Ticks charged for OPENING or CLOSING a hand-toggleable door once (DOORS P2) — a single right-click plus a
     * little facing/positioning overhead. Sized like {@link #PLACE_BASE_COST} (one deliberate interaction, no
     * travel) but the door is FREE — no block spend, no {@link #PLACE_INVENTORY_PREMIUM} — so a toggle is the
     * cheapest world edit the planner can fold. It is far below breaking even ONE door half (a wood door's ~25–40
     * mining ticks, doubled for both halves), so A* reliably prefers opening a door to smashing it, yet non-zero
     * so an already-open door still on the route (zero toggles) or a genuinely shorter detour wins over needless
     * toggling. Within the design's recommended 4–8 tick band. A constant (not a config knob yet); {@code
     * doors.toggle} gates whether the toggle is offered at all — see {@link BotCaps#mayToggleDoors}.
     */
    public static final float DOOR_TOGGLE_COST = 6.0f;

    /** Geometry a path-placed block reads as — the cobblestone the follower actually places (full cube).
     *  Package-visible so {@link EditScratch#requireFloorOrToggle} can return it as a place-fold's
     *  effective floor descriptor (the §5 within-candidate threading contract). */
    static final long PLACED_DESC = NavBlock.descriptorFor(Blocks.COBBLESTONE.defaultBlockState());
    /** Geometry a path-broken cell reads as — air. Package-visible for the same effective-descriptor
     *  threading (a break-folded body cell reads as air within the folding candidate). */
    static final long AIR_DESC = NavBlock.descriptor(NavBlock.AIR);
    /** Geometry a path-broken cell that FLOODS with water reads as ({@link PathEdits#BROKEN_WATER}, the
     *  {@link EditScratch} funnel's verdict): downstream reads see honest water (swimmable, not standable,
     *  submerged-stance mining) instead of the phantom air that made an underwater shaft price as a dry
     *  dig. Built from {@code defaultBlockState()} — the SOURCE state — <b>deliberately</b>
     *  (DESIGN-fluid-flow-prediction.md §6, owner-ratified 2026-08-17): a diff-flooded cell claims
     *  sourcehood to later tier-1 evaluations on the same path, which errs wet (a source is always
     *  spread-eligible) — the conservative direction, and often literally correct (vanilla's
     *  2-adjacent-sources infinite-water rule). Do not "fix" by swapping in a flowing state. */
    static final long WATER_DESC = NavBlock.descriptorFor(Blocks.WATER.defaultBlockState());
    /** Geometry a path-broken cell that FLOODS with lava reads as ({@link PathEdits#BROKEN_LAVA} —
     *  DESIGN-fluid-flow-prediction.md §4.2: lava is priced, not forbidden): honest lava to every
     *  downstream read — damaging, {@code TRANSIT_FLUID} slow, not standable, never prone. Like
     *  {@link #WATER_DESC} it is the SOURCE state on purpose (§6). */
    static final long LAVA_DESC = NavBlock.descriptorFor(Blocks.LAVA.defaultBlockState());

    private final NavGridView grid;
    private final BotCaps caps;

    /**
     * The per-pathfind inventory feasibility snapshot (PRD §10 Phase 1b/1c) — the cheap, Baritone-style cap
     * read from the bot's REAL inventory ONCE before the search loop (see {@link
     * com.orebit.mod.platform.BotInventory#feasibility}). {@code null} for the legacy / headless / test
     * searches that pass no bot (the benchmarks and {@code /bot trace}), in which case the gates fall back
     * to the historical caps-only behaviour (infinite throwaway blocks, insta-mine within the hardness cap)
     * — so nothing changes until a live bot supplies one. It is plain primitives + a resident-table handle;
     * the gate methods below read it, never the live {@link net.minecraft.world.entity.player.Inventory}, so
     * the hot path stays alloc-free (HOT-PATH-NO-ALLOC).
     */
    private InventoryView inventory;

    /** Reused per-move edit accumulator (single-threaded per pathfind, like the grid cursor). */
    private final EditScratch editScratch = new EditScratch(this);
    /** The planned edits along the path to the node being expanded — a diff over the grid (see below). */
    private final PathEdits pathEdits = new PathEdits();

    // ---- Macro-movement context (MACRO-IMPLEMENTATION.md §8). Null/zero when macros are off (the legacy
    //      micro search, or an unbounded search with no corridor): every macro-aware movement then emits its
    //      plain single micro step. Wired once per pathfind via setMacro(). ----
    /** The per-search cuboid query seam for macro collapse; {@code null} ⇒ macros off (legacy micro search). */
    private NavGridCuboidsView cuboids;
    /** The search goal (absolute world block coords) — a macro jump bounds its length to it (never overshoot). */
    private int goalX, goalY, goalZ;
    /**
     * The search's single <b>primary travel axis</b> {@code P} ({@link Axes#AXIS_X}/{@link Axes#AXIS_Y}/
     * {@link Axes#AXIS_Z}) — the dominant start→goal approach direction, computed once per pathfind. Only a
     * macro-aware movement whose own travel axis equals {@code P} extracts a cuboid and emits a macro jump;
     * a movement travelling any other axis takes its plain micro step (Option B).
     * This pins per-node extraction to ONE axis instead of up to three (Pillar/MineDown → Y, the Traverse
     * cardinals → X and Z), so a uniform region is extracted once per search, not once per axis. Defaults to
     * {@link Axes#AXIS_X}; meaningful only when {@link #cuboids} is non-null.
     */
    private int macroAxis = Axes.AXIS_X;
    /** A reusable {@link Cuboid} a macro movement fills via {@link #cuboids()} — no per-candidate allocation. */
    private final Cuboid cuboidScratch = new Cuboid();

    /**
     * The mode of the node currently being expanded (one of {@link #MODE_STANDING}/{@code MODE_SWIMMING}/
     * {@code MODE_CRAWLING}). Set by {@link BlockPathfinder} per expansion (like the relaxer's current g),
     * read by a movement's {@code candidates} to gate itself. Defaults to {@link #MODE_STANDING}.
     */
    private int currentMode = MODE_STANDING;

    /**
     * The node currently being expanded (its FLOOR cell {@code (x,y,z)} — feet {@code y+1}, head {@code
     * y+2}), held as its OWN three cells, resolved ONCE per pop by {@link #resolveNode} — the "takeoff
     * facts" layer (DESIGN-move-finders.md §4.2): every movement's prologue used to re-resolve the FLOOR
     * {@code (x,y,z)}, FEET {@code (x,y+1,z)} and HEAD {@code (x,y+2,z)} cells independently (46
     * resolves per canonical pop, INVENTORY-per-move-cell-reads.md §3.1). Plain fields, PRIVATE-set:
     * only the per-pop prologue ({@link #setNode} / {@link #resolveNode}) writes them, and the search
     * runs that prologue AFTER the pop's {@link PathEdits} diff rebuild + overlay apply, so the values are
     * exactly what {@link #packedAt} / {@link #flagsAt} / {@link #descriptorAt} would return for the
     * same cell during that pop (edit layering and the UNBUILT semantics included — §4.5 trap 1: the
     * descriptor slot falls back to {@code descriptorAt}'s live-read/AIR answer where the packed slot is
     * {@link #UNBUILT}, never to a {@code descriptorOf} of an unbuilt slot). The lazy {@link
     * #breakStanceMult() mining-stance} derivation reads the floor/head residents too, so a context that
     * never sees {@link #setNode} (grid-less tests, cold diagnostics) keeps the neutral stance below.
     */
    private int nodeFloorPacked = UNBUILT, nodeFeetPacked = UNBUILT, nodeHeadPacked = UNBUILT;
    private long nodeFloorDesc, nodeFeetDesc, nodeHeadDesc;
    private int nodeFloorFlags;
    /**
     * The node's own LIVE depth byte ({@link #depthByteAt} of the floor cell), resolved LAZILY — the
     * {@code -1} sentinel means "not read this pop"; {@link #resolveNode} resets it (one int store per
     * pop, the whole flat-path cost) and the first {@link #nodeJumpClearProves} of the pop reads it, so
     * a pop that never asks (the canonical flat pop: every takeoff's {@code y+3} is flag-proven on 13/16
     * of rows) pays no depth resolve at all. Shared by the takeoff-clearance sites of Ascend / Parkour /
     * DiagonalParkour / DiagonalAscend and by Parkour's rising takeoff {@code y+4}.
     */
    private int nodeDepthByte = -1;
    /**
     * The RING of the read prism (DESIGN-move-finders.md §4.1) — the twelve neighbour cells every ground
     * movement reads at a node-relative offset: the four cardinal FLOOR cells {@code (x±1,y,z)} /
     * {@code (x,y,z±1)}, the four cardinal FEET cells one up, and the four DIAGONAL floor cells
     * {@code (x±1,y,z±1)}. Resolved ONCE per pop by {@link #resolveNode} (twelve offset loads from the
     * node's section row when the prism is section-interior, twelve {@link #packedAt} resolves otherwise)
     * into plain {@code int} fields — the PACKED slot only ({@link #UNBUILT} where unbuilt);
     * flags derive with {@link #flagsFrom} and descriptors with {@link #descriptorFrom} (a table index on
     * a built slot, the {@link #descriptorAt} live-read/AIR fallback on an unbuilt one — §4.5 trap 1 is
     * kept by construction, and no live read is paid until a movement actually asks). Before this layer
     * the same twelve cells cost ~108 resolves on the canonical flat pop (INVENTORY-per-move-cell-reads.md
     * §3.1: 12 per cardinal floor, 12 per cardinal feet, 3 per diagonal floor).
     *
     * <p><b>Direction indexing</b> is the shared {@code CARDINALS} / {@code DIAGONALS} table order every
     * movement iterates — verified identical across all 16 classes that declare one: cardinal
     * {@code 0=(+1,0) 1=(−1,0) 2=(0,+1) 3=(0,−1)}, diagonal {@code 0=(+1,+1) 1=(+1,−1) 2=(−1,+1)
     * 3=(−1,−1)}. A diagonal {@code i}'s two corner columns are cardinals {@code i >> 1} (its X step) and
     * {@code 2 + (i & 1)} (its Z step). Plain fields behind a four-way switch rather than an
     * {@code int[4]}: the accessor is a constant-keyed compare chain on the loop counter with no array
     * load and no bounds check, and it folds to a single field load wherever the JIT unrolls or the
     * caller passes a constant (§4.4 registers-not-scratch).
     */
    private int ringFloor0 = UNBUILT, ringFloor1 = UNBUILT, ringFloor2 = UNBUILT, ringFloor3 = UNBUILT;
    private int ringFeet0 = UNBUILT, ringFeet1 = UNBUILT, ringFeet2 = UNBUILT, ringFeet3 = UNBUILT;
    private int ringDiag0 = UNBUILT, ringDiag1 = UNBUILT, ringDiag2 = UNBUILT, ringDiag3 = UNBUILT;
    /**
     * Lazily-computed vanilla mining-stance multiplier for breaks folded from the current node (see
     * {@link #breakStanceMult()}). {@code stanceKnown} starts TRUE with the neutral 1× so un-seeded
     * contexts never probe cells; {@link #setNode} invalidates it once per pop, and only a pop that
     * actually folds a break pays the three descriptor reads.
     */
    private float stanceMult = 1f;
    private boolean stanceKnown = true;

    /**
     * The blocked-edge ordinal of the intact OPENABLE the bot is STANDING IN at the node being expanded (its
     * feet-body cell {@code (x,y+1,z)}), or {@link #EDGE_NONE} when the feet cell holds none (the overwhelming
     * common case). Two kinds register (DESIGN-trapdoors.md §5): an intact <b>door</b> (OPEN or CLOSED — its
     * {@link NavBlock#doorBlockedEdge state-agnostic blocked edge}), and an <b>OPEN trapdoor</b> (its wall
     * panel's cardinal face, {@link NavBlock#trapdoorBlockedFace} — always 0..3 when open; a CLOSED trapdoor
     * never registers because no standing node can carry one in its feet cell: the §4 clearance rules refuse
     * it, and a plate the bot stands ON is its FLOOR cell, not its feet cell). Set ONCE per popped node by
     * {@link BlockPathfinder} (like {@link #currentMode}), read per candidate by {@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse} / {@code Ascend} / {@code Descend} to
     * refuse (or toggle away) an EXIT through the blocked side (§2b of DESIGN-04). The blocked edge is derived
     * STATE-AGNOSTICALLY — so a bot that CLOSED an initially-open door on ENTRY (and now stands in a closed
     * door whose panel blocks the exit) is handled identically to one standing in a genuinely-open door: the
     * exit gate fires and folds a toggle to the OPPOSITE state (which necessarily clears the blocked edge).
     * Path-edit-aware: an openable the path BROKE reads as air ⇒ {@code EDGE_NONE} (no constraint), and one
     * the path TOGGLED reads its edited state.
     */
    private int currentDoorEdge = EDGE_NONE;

    /**
     * The blocked-face ordinal of an intact OPEN TRAPDOOR panel in the current node's HEAD cell {@code
     * (x,y+2,z)}, or {@link #EDGE_NONE} (the overwhelming common case). The §4 per-cell rule applies
     * independently in EACH body cell, so a head-cell panel hugging the exit-side wall blocks that exit even
     * when the feet cell is clear — without this the crossing was emitted unchecked and the follower walked
     * the bot into a chest-height panel (a permanent HOLD under the no-recovery rule). Only OPEN trapdoors
     * register (a door's upper half rides the feet-cell registration — both halves share one blocked edge;
     * a closed trapdoor in the head cell is a §4 clearance matter, not an exit-face one). Set beside {@link
     * #currentDoorEdge} by {@link #setCurrentDoorEdge}; consumed by {@link #exitDoorDecision} /
     * {@link #foldExitDoorToggle}, which apply the half/floor-top soundness gates on the rare match.
     */
    private int currentHeadEdge = EDGE_NONE;

    public MovementContext(NavGridView grid, BotCaps caps) {
        this.grid = grid;
        this.caps = caps;
    }

    /**
     * Wire the macro-movement search context — the per-search cuboid view, the goal, and the primary travel
     * axis {@code P} — once per pathfind (after construction, before the search loop). Passing
     * {@code cuboids == null} leaves macros off, so every macro-aware movement falls back to its single micro
     * step (legacy parity). {@code macroAxis} (Option B) is the dominant start→goal approach axis the caller
     * computed; only a movement travelling that axis emits a macro jump (see {@link #macroAxis()}).
     */
    public void setMacro(NavGridCuboidsView cuboids, int goalX, int goalY, int goalZ, int macroAxis) {
        this.cuboids = cuboids;
        this.goalX = goalX;
        this.goalY = goalY;
        this.goalZ = goalZ;
        this.macroAxis = macroAxis;
    }

    /** The per-search cuboid query seam, or {@code null} when macro collapse is off (legacy / unbounded). */
    public NavGridCuboidsView cuboids() {
        return cuboids;
    }

    /**
     * The search's primary travel axis {@code P} ({@link Axes#AXIS_X}/{@link Axes#AXIS_Y}/{@link Axes#AXIS_Z})
     * — a macro-aware movement extracts a cuboid only when its own travel axis equals this, else it emits its
     * plain micro step (Option B, off-axis extraction elimination). Wired by {@link #setMacro}.
     */
    public int macroAxis() {
        return macroAxis;
    }

    /** The mode of the node being expanded — a movement gates on this (see {@link #MODE_STANDING} etc.). */
    public int mode() {
        return currentMode;
    }

    /** Set the current node's mode before its expansion (called by {@link BlockPathfinder} per popped node). */
    public void setMode(int mode) {
        this.currentMode = mode;
    }

    /**
     * Seed the node (FLOOR cell) about to be expanded — called once per popped node by
     * {@link BlockPathfinder} beside {@link #setMode}, AFTER the per-pop {@link PathEdits} rebuild (the
     * resident reads are diff-aware). {@link #resolveNode Resolves} the node's own floor/feet/head cells
     * into the residents every movement reads, and invalidates the lazy {@link #breakStanceMult()
     * mining-stance} so it is re-derived (from those residents, zero reads) at most once per pop, and only
     * on the (rare) pops that fold a break.
     */
    public void setNode(int x, int y, int z) {
        resolveNode(x, y, z);
        stanceKnown = false;
    }

    /**
     * Resolve the node's OWN three cells (FLOOR {@code (x,y,z)}, FEET {@code (x,y+1,z)}, HEAD {@code
     * (x,y+2,z)}) into the resident {@link #nodeFloorDesc()}-family fields — ONCE per pop, before any
     * movement runs (the search reaches it through {@link #setNode}; a direct {@code candidates} caller —
     * tests, diagnostics — calls it itself, hence the fluent return). Three section resolves ({@link
     * #packedAt} per cell); flags derive from the packed slot exactly as {@link #flagsAt} does ({@code 0}
     * where unbuilt), and the descriptor is {@link #descriptorOf} on a BUILT slot (bit-identical to
     * {@link #descriptorAt} there under both read paths — same navtype→descriptor table, same diff fold)
     * or {@link #descriptorAt} itself where the slot is {@link #UNBUILT} (the live-read/AIR fallback).
     * Must run AFTER the pop's diff rebuild / overlay apply / {@link #setLayered}: the residents are a
     * snapshot of that read state, which nothing mutates until the next pop.
     *
     * <p><b>Single-section prism fill.</b> When the whole fifteen-cell prism lies inside ONE nav section
     * ({@code 1 ≤ x&15 ≤ 14}, {@code 1 ≤ z&15 ≤ 14}, {@code y&15 ≤ 13} — about two thirds of the pops of a
     * flat walk) and that section is built, {@link NavGridView#prismRowAt} hands back the section's READ
     * array once (the overlay-installed array, exactly what each {@link #packedAt} would have indexed) and
     * the fifteen residents are fifteen offset loads from it: one chunk resolve and one range compare for
     * the pop instead of fifteen. Every cell of a built section is built, so no resident can be
     * {@link #UNBUILT} on that path and the descriptors take the {@link #descriptorOf} branch, as they
     * would have. The per-read fallback below is taken otherwise, and unconditionally under
     * {@link ReadCensus#ENABLED} (a {@code static final}, so the test folds away in a shipped build) so a
     * census session counts the fifteen reads exactly as before.
     *
     * <p>Fallback read order is <b>chunk-grouped</b>: each cardinal's floor and feet cell back to back,
     * then the four diagonals. Both cells of a cardinal share a chunk column, so a prism that straddles one
     * chunk seam alternates chunks at most ~3 times in this order (5 in the old floor-ring-then-feet-ring
     * order); the reads are pure, so the order is free to choose.
     */
    public MovementContext resolveNode(int x, int y, int z) {
        nodeDepthByte = -1; // the lazily-read node depth byte (see the field) — one store per pop
        if (!ReadCensus.ENABLED) {
            short[] a = grid.prismRowAt(x, y, z);
            if (a != null) {
                int i0 = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
                int p = a[i0] & 0xFFFF;
                nodeFloorPacked = p;
                nodeFloorFlags = flagsOf(p);
                nodeFloorDesc = descriptorOf(x, y, z, p);
                p = a[i0 + 256] & 0xFFFF;
                nodeFeetPacked = p;
                nodeFeetDesc = descriptorOf(x, y + 1, z, p);
                p = a[i0 + 512] & 0xFFFF;
                nodeHeadPacked = p;
                nodeHeadDesc = descriptorOf(x, y + 2, z, p);
                // Ring: linear index = (y<<8)|(z<<4)|x, so ±1 = ±x, ±16 = ±z, +256 = the feet row.
                ringFloor0 = a[i0 + 1] & 0xFFFF;
                ringFeet0 = a[i0 + 257] & 0xFFFF;
                ringFloor1 = a[i0 - 1] & 0xFFFF;
                ringFeet1 = a[i0 + 255] & 0xFFFF;
                ringFloor2 = a[i0 + 16] & 0xFFFF;
                ringFeet2 = a[i0 + 272] & 0xFFFF;
                ringFloor3 = a[i0 - 16] & 0xFFFF;
                ringFeet3 = a[i0 + 240] & 0xFFFF;
                ringDiag0 = a[i0 + 17] & 0xFFFF;
                ringDiag1 = a[i0 - 15] & 0xFFFF;
                ringDiag2 = a[i0 + 15] & 0xFFFF;
                ringDiag3 = a[i0 - 17] & 0xFFFF;
                return this;
            }
        }
        int p = packedAt(x, y, z);
        nodeFloorPacked = p;
        nodeFloorFlags = p == UNBUILT ? 0 : flagsOf(p);
        nodeFloorDesc = p == UNBUILT ? descriptorAt(x, y, z) : descriptorOf(x, y, z, p);
        p = packedAt(x, y + 1, z);
        nodeFeetPacked = p;
        nodeFeetDesc = p == UNBUILT ? descriptorAt(x, y + 1, z) : descriptorOf(x, y + 1, z, p);
        p = packedAt(x, y + 2, z);
        nodeHeadPacked = p;
        nodeHeadDesc = p == UNBUILT ? descriptorAt(x, y + 2, z) : descriptorOf(x, y + 2, z, p);
        // The prism RING (twelve packed slots, CARDINALS / DIAGONALS order — see the field Javadoc). Packed
        // only: no descriptor is derived here, so an unbuilt ring cell costs nothing until a movement asks.
        // Chunk-grouped read order (see above): cardinal by cardinal, floor then feet, then the diagonals.
        int fy = y + 1;
        ringFloor0 = packedAt(x + 1, y, z);
        ringFeet0 = packedAt(x + 1, fy, z);
        ringFloor1 = packedAt(x - 1, y, z);
        ringFeet1 = packedAt(x - 1, fy, z);
        ringFloor2 = packedAt(x, y, z + 1);
        ringFeet2 = packedAt(x, fy, z + 1);
        ringFloor3 = packedAt(x, y, z - 1);
        ringFeet3 = packedAt(x, fy, z - 1);
        ringDiag0 = packedAt(x + 1, y, z + 1);
        ringDiag1 = packedAt(x + 1, y, z - 1);
        ringDiag2 = packedAt(x - 1, y, z + 1);
        ringDiag3 = packedAt(x - 1, y, z - 1);
        return this;
    }

    /**
     * The packed slot of the cardinal FLOOR ring cell {@code (x+dx, y, z+dz)} for cardinal index {@code dir}
     * ({@code 0=(+1,0) 1=(−1,0) 2=(0,+1) 3=(0,−1)} — the shared {@code CARDINALS} order), {@link #UNBUILT}
     * where unbuilt — exactly {@link #packedAt} of that cell during this pop (see {@link #resolveNode}).
     */
    public int ringFloorPacked(int dir) {
        switch (dir) {
            case 0: return ringFloor0;
            case 1: return ringFloor1;
            case 2: return ringFloor2;
            default: return ringFloor3;
        }
    }

    /** The packed slot of the cardinal FEET ring cell {@code (x+dx, y+1, z+dz)} — see {@link #ringFloorPacked}. */
    public int ringFeetPacked(int dir) {
        switch (dir) {
            case 0: return ringFeet0;
            case 1: return ringFeet1;
            case 2: return ringFeet2;
            default: return ringFeet3;
        }
    }

    /**
     * The packed slot of the DIAGONAL floor ring cell {@code (x+dx, y, z+dz)} for diagonal index {@code dir}
     * ({@code 0=(+1,+1) 1=(+1,−1) 2=(−1,+1) 3=(−1,−1)} — the shared {@code DIAGONALS} order).
     */
    public int ringDiagFloorPacked(int dir) {
        switch (dir) {
            case 0: return ringDiag0;
            case 1: return ringDiag1;
            case 2: return ringDiag2;
            default: return ringDiag3;
        }
    }

    /**
     * The zero-read PROOF that a floor cell's two body cells {@code (x,y+1,z)} and {@code (x,y+2,z)} are
     * both {@link #passable(long) passable} AND both carry a {@link #cellTransitCost} of exactly
     * {@code 0f} — from the floor's {@link NavFlags} word alone. Used by the diagonal walks for their
     * corner columns (the corner column IS the cardinal neighbour's body, whose floor slot is a prism-ring
     * resident), exactly as Traverse's {@code requireBodyClearToward} / {@link #bodyTransitCost(int, int,
     * int, int)} already trust the same bits for the destination body. The proof, term by term:
     * <ul>
     *   <li>{@link #headroomProves} at {@link #HEADROOM_WALK}: {@code NavFlags.walkClear} IS
     *       {@code passable(long)} (passable ∧ fluid-free ∧ not a portal), evaluated on exactly {@code a1,a2};
     *       the place-box coherence gate refuses when a PLACE could sit in the column, and a SET or BROKEN
     *       fold can never flip a proven cell — a SET lands only on a door/trapdoor (never passable in the
     *       bit, so never proven) and a BROKEN fold lands only on a non-passable or slow/hazard cell.</li>
     *   <li>{@code !SLOW_TRANSIT}: computed as {@code transitSlow(a1|a2) != NONE} — a superset of every
     *       through-slow term {@code cellTransitCost} charges.</li>
     *   <li>{@code !(CLEARABLE_HAZARD ∧ takesDamage)}: computed as {@code isDamaging(a1)||isDamaging(a2)} —
     *       a superset of the damage term; an immune bot pays it nothing either way (the
     *       {@code bodyTransitCost} rule).</li>
     * </ul>
     * Not proven ⇒ the caller runs its per-cell reads unchanged. Never a wrong ACCEPT, never a wrong price.
     */
    public boolean bodyProvesClearAndFree(int flags, int x, int y, int z) {
        boolean hazard = NavFlags.clearableHazard(flags) && caps.takesDamage();
        return !hazard && !NavFlags.slowTransit(flags) && headroomProves(flags, x, y, z, HEADROOM_WALK);
    }

    /**
     * {@link #flagsAt}'s answer for a cell whose packed slot is already in hand: the {@link NavFlags} word
     * of a built slot, {@code 0} where {@code packed} is {@link #UNBUILT} — bit-identical to
     * {@code flagsAt} of the same cell (which derives from the same slot the same way), zero resolves.
     */
    public static int flagsFrom(int packed) {
        return packed == UNBUILT ? 0 : flagsOf(packed);
    }

    /**
     * {@link #descriptorAt}'s answer for a cell whose packed slot is already in hand: {@link #descriptorOf}
     * (a table index + the same path-edit fold) on a built slot, and {@code descriptorAt} itself — the
     * live-read / AIR fallback — where {@code packed} is {@link #UNBUILT}. This is the §4.5 trap-1 rule
     * in one place: a resident ring slot may stand in for a {@code descriptorAt} read only through this,
     * never through a bare {@code descriptorOf} of an unbuilt slot.
     */
    public long descriptorFrom(int x, int y, int z, int packed) {
        return packed == UNBUILT ? descriptorAt(x, y, z) : descriptorOf(x, y, z, packed);
    }

    /** The current node's FLOOR cell {@code (x,y,z)} packed slot ({@link #UNBUILT} if unbuilt) — see {@link #resolveNode}. */
    public int nodeFloorPacked() { return nodeFloorPacked; }
    /** The current node's FLOOR cell descriptor, as {@link #descriptorAt} would return it — see {@link #resolveNode}. */
    public long nodeFloorDesc() { return nodeFloorDesc; }
    /** The current node's FLOOR cell {@link NavFlags} word, as {@link #flagsAt} would return it (0 unbuilt). */
    public int nodeFloorFlags() { return nodeFloorFlags; }
    /** The current node's FEET cell {@code (x,y+1,z)} packed slot ({@link #UNBUILT} if unbuilt). */
    public int nodeFeetPacked() { return nodeFeetPacked; }
    /** The current node's FEET cell descriptor, as {@link #descriptorAt} would return it. */
    public long nodeFeetDesc() { return nodeFeetDesc; }
    /** The current node's HEAD cell {@code (x,y+2,z)} packed slot ({@link #UNBUILT} if unbuilt). */
    public int nodeHeadPacked() { return nodeHeadPacked; }
    /** The current node's HEAD cell descriptor, as {@link #descriptorAt} would return it. */
    public long nodeHeadDesc() { return nodeHeadDesc; }

    /** The blocked-edge ordinal of an intact open door in the current node's feet cell, or {@link #EDGE_NONE}. */
    public int currentDoorEdge() {
        return currentDoorEdge;
    }

    /**
     * Compute the current node's exit-openable constraint from its feet-body cell {@code (x,y+1,z)} and stash
     * it — called ONCE per popped node by {@link BlockPathfinder}, immediately after {@link #setMode}. Reads
     * one path-edit-aware descriptor: an intact door (OPEN <b>or</b> CLOSED) registers its {@link
     * NavBlock#doorBlockedEdge blocked edge}; an OPEN trapdoor registers its panel's cardinal face ({@link
     * NavBlock#trapdoorBlockedFace} — DESIGN-trapdoors.md §5); otherwise {@link #EDGE_NONE}. The door CLOSED
     * case is real, not vestigial: entering an initially-OPEN door whose panel blocks the ENTRY edge folds a
     * SET_CLOSED (see {@link #doorSetClears}), so the bot can END UP standing in a door the diff reads CLOSED,
     * its panel now blocking a different (the exit) edge — which this must register so the exit can re-toggle
     * it.
     *
     * <p><b>These reads are UNCONDITIONAL — the old {@code sectionHasNoDoor}/{@code anyDoor} section
     * prefilter is REMOVED</b> (ratified §8 cleanup: it was measured useless by on/off isolation, and it
     * reflected DOORS only — an open-trapdoor feet cell in a door-free section would have been silently
     * missed). No anyTrapdoor/anyOpenable section bit may replace it (hard rule); the per-pop cost is two
     * path-edit-aware descriptor reads (feet + head — the head read is the §4 per-cell blocked-face rule
     * applied to the cell the bot's head occupies), A/B-benched with the §8 cleanup.
     */
    public void setCurrentDoorEdge(int x, int y, int z) {
        resolveNode(x, y, z);
        setCurrentDoorEdge();
    }

    /**
     * {@link #setCurrentDoorEdge(int, int, int)} from the RESIDENT feet/head descriptors ({@link
     * #resolveNode} — the search's per-pop form, after {@link #setNode}): the same two derivations, zero
     * grid reads.
     */
    public void setCurrentDoorEdge() {
        long feet = nodeFeetDesc;
        if (NavBlock.openable(feet | nodeHeadDesc) == 0) { // no door, trapdoor or gate around the body
            currentDoorEdge = currentHeadEdge = EDGE_NONE;
            return;
        }
        // State-agnostic: ANY intact door in the feet cell registers its blocked edge (doorBlockedEdge already
        // encodes open/closed); an OPEN trapdoor registers its panel face (always a cardinal when open — a
        // closed trapdoor's UP/DOWN face never constrains a horizontal exit and no standing node carries one
        // in its feet cell anyway). Whether the exit direction actually crosses the edge — and whether the
        // openable is hand-toggleable — is decided per candidate (currentDoorEdge() + exitDoorDecision).
        if (NavBlock.isDoor(feet)) {
            currentDoorEdge = NavBlock.doorBlockedEdge(feet);
        } else {
            currentDoorEdge = NavBlock.openTrapdoor(feet) ? NavBlock.trapdoorBlockedFace(feet) : EDGE_NONE;
        }
        // HEAD cell (y+2): only an OPEN trapdoor panel registers (see currentHeadEdge — a door's upper half
        // is covered by the feet registration, and any other occupant is a §4 clearance matter). The
        // half/floor-top soundness gates run per candidate on the rare edge match, not here.
        long head = nodeHeadDesc;
        // A door here without one in the feet cell is a door the path dug the floor from under: never toggled.
        currentHeadEdge = NavBlock.openTrapdoor(head) ? NavBlock.trapdoorBlockedFace(head)
                : NavBlock.isDoor(head) && !NavBlock.isDoor(feet) ? NavBlock.doorBlockedEdge(head) : EDGE_NONE;
    }

    /**
     * Whether a blocked body cell {@code d} is a door the bot may cross FREE when ENTERING it across {@code
     * entryEdge} (the cardinal ordinal of the edge the move crosses to get in) — the state-agnostic model: a door
     * cell is passable (air) in every direction EXCEPT across its single {@link NavBlock#doorBlockedEdge blocked
     * edge}, regardless of open/closed state. So a door (OPEN <b>or</b> CLOSED) whose blocked edge is NOT the entry
     * edge is a free, no-edit passage; the swung panel only ever fills one edge, so entering from any other side
     * walks into air. This mirrors the EXIT side exactly ({@link #setCurrentDoorEdge}/{@link #foldExitDoorToggle}):
     * both entry and exit are FREE across a non-blocked edge and TOGGLE/break across the blocked edge. The prior
     * open-only gate was the bug — a CLOSED door NOT blocking the entry edge (its panel on a side wall, ⊥ travel)
     * failed here, folded no toggle (it does not block the entry edge either), and was mined/routed as an obstacle;
     * the bot could not walk past a non-blocking closed door.
     *
     * <p>One predictable branch on the common blocked cell (leaf / wall): {@link NavBlock#isDoor} is almost always
     * false, so the door arithmetic is reached only for the rare door cell (mirrors the {@code openable == NONE}
     * early-out) — the non-door hot path stays byte-identical (isDoor short-circuits before any door query). A door
     * whose blocked edge IS the entry edge returns {@code false} (you cannot walk into the panel): the caller then
     * folds a toggle-to-clear ({@link #doorSetClears}, wooden-gated) or falls through to break/route (iron / no
     * toggle) — the entry counterpart of the exit toggle. Path-edit-aware via {@code d} (a TOGGLED door reads its
     * edited state, so its blocked edge follows).
     */
    public boolean doorEntryClear(long d, int entryEdge) {
        return NavBlock.isDoor(d) && NavBlock.doorBlockedEdge(d) != entryEdge;
    }

    /** Whether this bot may OPEN/CLOSE hand-toggleable doors ({@code doors.toggle}, default ON since the DOORS P3
     *  executor). When false (the config kill-switch) every door SET fold below is disabled and behaviour is
     *  byte-identical to P1 (open doors passable, closed doors mined). */
    public boolean mayToggleDoors() {
        return caps.mayToggleDoors();
    }

    /**
     * Whether a blocked door cell {@code d} should fold a cheap OPEN/CLOSE SET (prefer over smashing) to clear a
     * crossing across {@code edge} (DOORS P2). True iff {@code doors.toggle} is on, the cell is a HAND-toggleable
     * door (wood/copper — not iron), and the door <b>currently blocks {@code edge}</b>. Toggling always swings the
     * blocked panel to the perpendicular edge, so the OTHER state ({@link #doorToggledOpen}) necessarily frees
     * {@code edge} — hence a single SET suffices. One predictable {@link NavBlock#isDoor} bit test on the common
     * blocked cell (leaf/wall) short-circuits before any door arithmetic, and the whole thing is gated OFF by
     * default so a non-toggle bot's requireAir path is unchanged.
     */
    public boolean doorSetClears(long d, int edge) {
        return caps.mayToggleDoors() && NavBlock.isDoor(d) && NavBlock.doorToggleable(d)
                && NavBlock.doorBlockedEdge(d) == edge;
    }

    /** The target OPEN state a SET should drive openable {@code d} to — its TOGGLED state (closed→open,
     *  open→closed). Kind-neutral by construction: doors and trapdoors pack OPEN into the SAME shared bit 43,
     *  so this one read serves both (DESIGN-trapdoors.md §2 — the door-symmetric widening; the name keeps its
     *  door heritage). Used to pick {@code SET_OPEN} vs {@code SET_CLOSED} when folding a crossing (see
     *  {@link #doorSetClears} / {@link #trapdoorSetClears}). */
    public boolean doorToggledOpen(long d) {
        return !NavBlock.doorOpen(d);
    }

    /**
     * Whether a blocked trapdoor cell {@code d} is an OPEN trapdoor the bot may cross FREE when entering it
     * across {@code face} — the trapdoor twin of {@link #doorEntryClear} (DESIGN-trapdoors.md §4–§5): an open
     * panel is body-passable in every direction EXCEPT across its single {@link NavBlock#trapdoorBlockedFace
     * blocked face} (the wall strip it hugs). {@code face} uses the 6-way encoding (0..3 cardinal entry edge,
     * {@link NavBlock#FACE_UP} entering from above, {@link NavBlock#FACE_DOWN} from below). A CLOSED trapdoor
     * is never entry-clear through this — its horizontal plate bisects a body/transit cell (the upper-body
     * ceiling arm, {@link #ceilingAdmits}, is the one separate admit). One predictable almost-always-false
     * {@link NavBlock#openTrapdoor} test on the common blocked cell — reached only behind the passable/door
     * failure branches, so trapdoor-free worlds pay two bit tests on cells that were already blocked.
     */
    public boolean trapdoorEntryClear(long d, int face) {
        return NavBlock.openTrapdoor(d) && NavBlock.trapdoorBlockedFace(d) != face;
    }

    /**
     * Whether the body can share the ladder cell {@code d} when it comes in across {@code face} (the encoding of
     * {@link #trapdoorEntryClear}). A ladder is the same 3/16 plate on one wall as an open trapdoor: it stops only
     * what crosses that wall. Whether the bot is centred well enough to get past the plate is the servo's business.
     *
     * <p>No check of the cells above and below is needed. Everything the search lets the body share a cell with is
     * such a plate (ladder, open trapdoor, open door) and is 3/16 deep, so even two on opposite walls, one at the feet
     * and one at the head, leave 10/16 for a body of 9.6/16. A deeper block (a cocoa pod, say) must NOT be let in
     * this way: two of those do close the cell between them ({@code WallPlateFitTest}).
     *
     * <p>Falls are not included ({@link #bodyPassable}): a fast fall can catch the plate's top edge.
     */
    public boolean ladderEntryClear(long d, int face) {
        return NavBlock.isLadder(d) && NavBlock.fluid(d) == 0 && ((NavBlock.ladderFacing(d) + 2) & 3) != face;
    }

    /**
     * Whether a running or diagonal jump from the popped node would rise into a ladder. The climbable takes over as soon
     * as the feet reach it and ends the flight, so those jumps are refused.
     */
    public boolean ladderAtHead() {
        return NavBlock.isLadder(nodeHeadDesc);
    }

    /**
     * Whether a blocked trapdoor cell {@code d} should fold a cheap OPEN/CLOSE SET to clear a crossing across
     * {@code face} — the trapdoor twin of {@link #doorSetClears} (DESIGN-trapdoors.md §5). True iff {@code
     * doors.toggle} is on (the owner-ratified single family key governs trapdoors too), the cell is a
     * HAND-toggleable trapdoor (wood/copper — not iron, shared bit 50), and the trapdoor <b>currently blocks
     * {@code face}</b>. Toggling always swaps the blocked face to a perpendicular set (closed UP/DOWN ↔ open
     * cardinal — §3), so the toggled state necessarily frees {@code face} — a single SET suffices. The caller
     * must still re-check the TOGGLED geometry against its own body/ceiling rules (closing a panel creates a
     * plate — see {@link EditScratch#requireAirToward}); iron ({@code toggleable=0}) falls through to the
     * break fold, which the default config's PROTECTED trapdoors then refuse — routed around, per §3.
     */
    public boolean trapdoorSetClears(long d, int face) {
        return caps.mayToggleDoors() && NavBlock.isTrapdoor(d) && NavBlock.handToggleable(d)
                && !NavBlock.isFluid(d)
                && NavBlock.trapdoorBlockedFace(d) == face;
    }

    /**
     * Whether a blocked body cell {@code d} is a toggleable CLOSED trapdoor a {@code SET_OPEN} <i>might</i>
     * clear — the shared capability core of the two closed-plate folds (DESIGN-trapdoors.md §5): the
     * TOGGLE-FOR-CLEARANCE trigger (b) on the horizontal family ({@link EditScratch#requireAirToward} /
     * {@link EditScratch#requireUpperBodyToward} — a bisecting plate is a CLEARANCE failure, not a face
     * crossing: its blocked face is UP/DOWN while travel is horizontal, so the face rule alone never fires)
     * and the vertical family's {@link #trapdoorSetClearsVertical}. True iff {@code doors.toggle} is on, the
     * cell is a hand-toggleable CLOSED trapdoor, and it holds no fluid (§10: waterlogged trapdoor cells stay
     * conservative walls). The horizontal caller must still check that the OPENED panel stays off the entry
     * wall ({@link #openPanelClears}).
     */
    public boolean toggleableClosedTrapdoor(long d) {
        return caps.mayToggleDoors() && NavBlock.isTrapdoor(d) && !NavBlock.trapdoorOpen(d)
                && NavBlock.handToggleable(d) && !NavBlock.isFluid(d);
    }

    /**
     * Whether an OPENED panel leaves the crossed face {@code face} (0..3) free: true unless the panel hugs the very
     * wall the body comes in through. A panel on a SIDE wall is a guide rail (§4); one on the FAR wall lets the bot in
     * and is the next step's business ({@link #exitDoorDecision}), which turns away from it or closes it again while
     * standing in the cell.
     */
    public static boolean openPanelClears(long openDesc, int face) {
        return NavBlock.trapdoorBlockedFace(openDesc) != face;
    }

    /** Whether openable {@code d} (a door in either state, or an open trapdoor) has its panel on cardinal {@code face}. */
    public static boolean panelOn(long d, int face) {
        if (NavBlock.isDoor(d)) return NavBlock.doorBlockedEdge(d) == face;
        return NavBlock.openTrapdoor(d) && NavBlock.trapdoorBlockedFace(d) == face;
    }

    /**
     * Whether a non-standable dest-floor cell {@code d} is an OPEN toggleable trapdoor a SET_CLOSED would turn
     * INTO a floor (DESIGN-trapdoors.md §5, {@code requireFloorOrToggle}): the closed state (a 3/16 plate or a
     * flush 16/16 hatch, per its half) is standable by construction. Gated on {@code doors.toggle} + the
     * hand-toggleable bit exactly like the crossing folds; the movement's own rise/topY gates then judge the
     * toggled geometry ({@link EditScratch#requireFloorOrToggle} returns it).
     */
    public boolean trapdoorSetFloors(long d) {
        return caps.mayToggleDoors() && NavBlock.openTrapdoor(d) && NavBlock.handToggleable(d);
    }

    /**
     * Whether a blocked cell {@code d} is a toggleable CLOSED trapdoor a {@code SET_OPEN} would clear for the
     * VERTICAL family (DESIGN-trapdoors.md §5 — Pillar's overhead jump cell, MineDown's own floor cell): a
     * closed trapdoor's blocked face is always vertical ({@link NavBlock#FACE_UP} / {@link NavBlock#FACE_DOWN}
     * per its half — §3), and a vertical pass-through / jump crosses BOTH vertical faces of the cell, so
     * either half blocks intact — while the OPEN state (a wall-hugging vertical panel, cardinal blocked face)
     * clears the whole 0.6 shaft (§4). Gated on {@code doors.toggle} + the shared hand-toggleable bit exactly
     * like the other SET folds; iron ({@code toggleable=0}) falls through to the break path. Consumed by
     * {@link EditScratch#requireAirVertical}.
     */
    public boolean trapdoorSetClearsVertical(long d) {
        return toggleableClosedTrapdoor(d);
    }

    /**
     * Whether a blocked cell {@code d} is a toggleable CLOSED fence gate a {@code SET_OPEN} clears — the
     * gate member of the SET-fold family (DESIGN-fence-gates.md §3), and by design the degenerate one:
     * <b>FACE-AGNOSTIC</b>, no {@code face} parameter. A closed gate's centered 4/16 plate leaves 6/16 on
     * each side — under the 0.6 body width from EVERY approach, so it blocks every crossing — and the open
     * state is {@code Shapes.empty()} (zero hitbox), so a single {@code SET_OPEN} clears them all and the
     * toggled descriptor is passable <b>by construction</b> (no post-toggle re-evaluation, no blocked-face
     * model, no residual clearance — see {@link EditScratch#requireAirToward}). Gated on {@code
     * doors.toggle} + the shared hand-toggleable bit (set unconditionally for gates — no iron gate exists)
     * exactly like {@link #doorSetClears}/{@link #trapdoorSetClears}; gates cannot be waterlogged (§1), so
     * no fluid conjunct. One predictable almost-always-false {@link NavBlock#isGate} test on the common
     * blocked cell, reached only behind the passable/door/trapdoor failure branches.
     */
    public boolean gateSetClears(long d) {
        return caps.mayToggleDoors() && NavBlock.isGate(d) && NavBlock.handToggleable(d)
                && !NavBlock.gateOpen(d);
    }

    /**
     * Fold the SET(s) that free this exit onto the candidate's edit set (DOORS P2 §2b; trapdoors
     * DESIGN-trapdoors.md §4–§5) — the exit toggle, now per-cell like the decision that approved it
     * ({@link #exitDoorDecision} returned {@link #EXIT_TOGGLE} for this same {@code (dx,dz)}):
     * <ul>
     *   <li><b>Feet cell</b> ({@link #currentDoorEdge} matches): the target is {@link #doorToggledOpen} of
     *       the current (path-edit-aware) state — an OPEN feet door is closed, a CLOSED one (entry toggled
     *       it shut) re-opened; an OPEN feet trapdoor is closed, through the body standing in it ({@link
     *       #exitDoorDecision}). A door sets
     *       BOTH its body cells so downstream {@code descriptorAt} reads consistently ({@link
     *       EditScratch#setDoor} charges {@link #DOOR_TOGGLE_COST} once); a trapdoor is SINGLE-CELL
     *       ({@link EditScratch#setTrapdoor} — never the two-half dedup, §5).</li>
     *   <li><b>Head cell</b> ({@link #currentHeadEdge} matches, start floor top &gt; 3): the open head panel
     *       is closed: a TOP half into a flush overhead hatch, a BOTTOM half through the neck.</li>
     * </ul>
     * Both may fold on one candidate (a feet panel AND a head panel blocking the same exit = two SETs, two
     * toggle costs). Called only after {@link #exitDoorDecision} returned {@link #EXIT_TOGGLE} for this
     * direction.
     */
    public void foldExitDoorToggle(EditScratch e, int x, int y, int z) {
        if (exitFeetToggle) {
            long feet = descriptorAt(x, y + 1, z);
            boolean targetOpen = doorToggledOpen(feet);
            if (NavBlock.isTrapdoor(feet)) {
                e.setTrapdoor(x, y + 1, z, targetOpen);
            } else {
                e.setDoor(x, y + 1, z, targetOpen);
                e.setDoor(x, y + 2, z, targetOpen);
            }
        }
        if (exitHeadToggle) e.setTrapdoor(x, y + 2, z, false);
    }

    /**
     * The shared EXIT-openable verdict (§2b of DESIGN-04; trapdoors DESIGN-trapdoors.md §5) for a horizontal
     * move leaving the current node across the cardinal step {@code (dx,dz)} — the factored-out gate {@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse}, {@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Ascend} and {@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Descend} all consult (a raised/lowered doorway
     * crosses the SAME feet cell as a flat one, so all three share one decision rather than three drifting
     * copies). A feet-cell OPEN trapdoor's panel face rides the identical surface (registered by {@link
     * #setCurrentDoorEdge}, toggled single-cell by {@link #foldExitDoorToggle}), and a HEAD-cell open panel
     * ({@link #currentHeadEdge}) is checked independently per the §4 per-cell blocked-face rule. Returns:
     * <ul>
     *   <li>{@link #EXIT_CLEAR} — no registered openable blocks this exit edge (both edge fields are {@link
     *       #EDGE_NONE} off any openable, so the overwhelming common case is two field compares that never
     *       match). Also returned for a head-cell panel over a ≤3/16 plate floor (body top &lt; 2.0 — the
     *       head cell is never entered, so its panel cannot block). Proceed normally.
     *   <li>{@link #EXIT_TOGGLE} — every blocking panel is hand-toggleable under {@code doors.toggle}. The bot
     *       operates it from INSIDE the cell, so the panel may swing through its body, and vanilla allows that: a
     *       box that already overlaps the player never stops a horizontal move ({@code VoxelShape.collideX} only
     *       looks beyond the player's own box). What a closed plate does limit is how far the bot can RISE on the
     *       way out, see {@link #exitLiftLimit}. The caller folds {@link #foldExitDoorToggle} through {@link
     *       #leaveCell}, which applies that limit.
     *   <li>{@link #EXIT_BLOCKED} — a blocking panel is iron, or toggling is off: the caller skips the direction.
     * </ul>
     * State-agnostic on doors: {@link #currentDoorEdge} already encodes open/closed, so a door the bot CLOSED
     * on entry is re-opened here identically to a genuinely-open one. Called once per direction; the toggle is
     * folded per candidate arm (each arm resets its own {@link EditScratch}). Off any openable this is
     * byte-identical to the historical door-only decision.
     */
    public int exitDoorDecision(int x, int y, int z, int dx, int dz) {
        // Off every panel (both edges -1), nearly always: one compare, small enough to inline into every move.
        return (currentDoorEdge & currentHeadEdge) == EDGE_NONE ? EXIT_CLEAR : exitDoorDecision(x, y, z, dx, dz, 0);
    }

    /**
     * {@link #exitDoorDecision(int, int, int, int, int)} for a move that crosses at height {@code over} (sixteenths
     * above the floor cell's base): a trapdoor panel in the feet cell ends at 32, so a jump onto a full block goes over
     * it. The verdict also settles what the next {@link #foldExitDoorToggle} operates.
     */
    public int exitDoorDecision(int x, int y, int z, int dx, int dz, int over) {
        int edge = ordinalOf(dx, dz);
        if (currentDoorEdge != edge && currentHeadEdge != edge) return EXIT_CLEAR;
        int t = floorSurface(x, y, z);
        exitLiftLimit = NO_LIFT_LIMIT;
        exitFeetToggle = exitHeadToggle = false;
        long feet = currentDoorEdge == edge ? descriptorAt(x, y + 1, z) : AIR_DESC;
        if (currentDoorEdge == edge && !(over >= 32 && NavBlock.isTrapdoor(feet))) {
            if (!caps.mayToggleDoors() || !NavBlock.handToggleable(feet)) return EXIT_BLOCKED;
            if (NavBlock.isTrapdoor(feet)) {
                exitLiftLimit = liftUnderPlate(16 + (NavBlock.trapdoorHalfTop(feet) ? 13 : 0), t);
            }
            exitFeetToggle = true;
        }
        if (currentHeadEdge == edge && Math.max(t, over) > 3) { // at ≤3/16 the body never enters the head cell
            long head = descriptorAt(x, y + 2, z);
            if (!caps.mayToggleDoors() || !NavBlock.handToggleable(head) || NavBlock.isDoor(head)) return EXIT_BLOCKED;
            exitLiftLimit = Math.min(exitLiftLimit, liftUnderPlate(32 + (NavBlock.trapdoorHalfTop(head) ? 13 : 0), t));
            exitHeadToggle = true;
        }
        return exitFeetToggle || exitHeadToggle ? EXIT_TOGGLE : EXIT_CLEAR;
    }

    /** The top (sixteenths) of the floor the bot stands on; 16 when it stands on none. */
    public int nodeTopY() {
        return standable(nodeFloorDesc) ? topYOf(nodeFloorDesc) : 16;
    }

    private static final int NO_LIFT_LIMIT = Integer.MAX_VALUE;
    /** Body heights in sixteenths, rounded up: standing 1.8, crouching 1.5, crawling 0.6. */
    private static final int STANDING = 29, CROUCHING = 24, CRAWLING = 10;

    /** After {@link #exitDoorDecision} said {@link #EXIT_TOGGLE}: how high above the floor cell's base (sixteenths) the
     *  feet may rise on the way out, given the plates that close. */
    private int exitLiftLimit = NO_LIFT_LIMIT;
    /** Which of the two panels that verdict operates. */
    private boolean exitFeetToggle, exitHeadToggle;

    /**
     * How high the feet (sixteenths above the floor cell's base) may rise under a plate whose underside is at {@code
     * plate}, for a bot standing at {@code feet} while the plate closes. Vanilla ({@code Player.updatePlayerPose}) puts
     * the player into the tallest pose that fits below the plate, down to a crawl. If not even a crawl fits, the pose is
     * left alone, the body keeps overlapping the plate, and an overlapping plate does not hold it back.
     */
    private static int liftUnderPlate(int plate, int feet) {
        int gap = plate - feet;
        if (gap >= STANDING) return plate - STANDING;
        if (gap >= CROUCHING) return plate - CROUCHING;
        return gap >= CRAWLING ? plate - CRAWLING : NO_LIFT_LIMIT;
    }

    /**
     * Fold what the bot's OWN column needs before a horizontal move leaves it across {@code (dx,dz)}: the exit toggle
     * ({@code exitToggle}) and, when the move ends higher than it starts, headroom for the rise. The body only gets
     * across the boundary at the height of the HIGHER of the two floors, and it is still in this column while it rises,
     * so a ceiling that fits a standing bot can stop it from stepping up. {@code from} and {@code to} are the two floor
     * tops in sixteenths above this floor cell's base; {@code aboveClear} says cell {@code y+3} is known to be free. A
     * jump needs no more room than a step: a ceiling that lets the body reach {@code to} only cuts off the rest of the
     * arc. A step that does not rise costs two compares.
     */
    public void leaveCell(EditScratch e, int x, int y, int z, int dx, int dz, int from, int to,
                          boolean aboveClear, boolean exitToggle) {
        if (to > from || exitToggle) riseAndLeave(e, x, y, z, dx, dz, from, to, aboveClear, exitToggle);
    }

    /** {@link #leaveCell}'s rare part, kept apart so that the check in front of it inlines. */
    private void riseAndLeave(EditScratch e, int x, int y, int z, int dx, int dz, int from, int to,
                              boolean aboveClear, boolean exitToggle) {
        if (exitToggle) foldExitDoorToggle(e, x, y, z);
        if (to <= from) return;
        if (exitToggle && to > exitLiftLimit) {
            e.refuse();
            return;
        }
        int exit = ordinalOf(dx, dz);
        boolean headToggled = exitToggle && exitHeadToggle; // the limit above covers it
        if (to > 3 && !headToggled && !passable(nodeHeadDesc)) e.requireUpperBodyToward(x, y + 2, z, exit, to);
        if (to > 19 && !aboveClear && !headroomProves(nodeFloorFlags, x, y, z, HEADROOM_JUMP)
                && !(Ascend.JUMP_CLEAR_TAKEOFF && nodeJumpClearProves(x, y, z))) {
            e.requireUpperBodyToward(x, y + 3, z, exit, to - 16);
        }
    }

    private boolean panelOnCorner(int dx, int dz) {
        int ex = ordinalOf(dx, 0), ez = ordinalOf(0, dz);
        return currentDoorEdge == ex || currentDoorEdge == ez || currentHeadEdge == ex || currentHeadEdge == ez;
    }

    /**
     * The height (sixteenths above this floor row's base) at which a diagonal walk from floor top {@code from} to floor
     * top {@code to} crosses. From a full block that is the higher of the two. From a lower floor the feet are inside
     * the floor row, so the two corner cells of that row, which the body brushes, count as well: a low one is stepped
     * over, anything else ({@link #NO_LIFT_LIMIT}) is a wall. {@code i} is the prism-ring diagonal index.
     */
    public int diagonalCrossing(int i, int x, int y, int z, int dx, int dz, int from, int to) {
        int top = Math.max(from, to);
        if (from >= 16) return top;
        top = Math.max(top, cornerTop(descriptorFrom(x + dx, y, z, ringFloorPacked(i >> 1))));
        return Math.max(top, cornerTop(descriptorFrom(x, y, z + dz, ringFloorPacked(2 + (i & 1)))));
    }

    private int cornerTop(long d) {
        return passable(d) ? 0 : standable(d) ? topYOf(d) : NO_LIFT_LIMIT;
    }

    /**
     * {@link #leaveCell} for the diagonal moves, which fold no toggles and no breaks: whether the body can leave this
     * column over the corner {@code (dx,dz)}. A panel on either of the two edges it crosses stops it.
     */
    public boolean leavesDiagonally(int dx, int dz, int from, int to) {
        if ((currentDoorEdge & currentHeadEdge) != EDGE_NONE && panelOnCorner(dx, dz)) return false;
        return to <= from || to <= 3 || bodyPassable(nodeHeadDesc) || NavBlock.isDoor(nodeHeadDesc)
                || ceilingAdmits(nodeHeadDesc, to);
    }

    /** Goal X (absolute world block coord) — a macro jump never overshoots it. */
    public int goalX() {
        return goalX;
    }

    /** Goal Y (absolute world block coord). */
    public int goalY() {
        return goalY;
    }

    /** Goal Z (absolute world block coord). */
    public int goalZ() {
        return goalZ;
    }

    /** A reusable {@link Cuboid} out-param for a macro movement's {@link #cuboids()} query (no per-call alloc). */
    public Cuboid cuboidScratch() {
        return cuboidScratch;
    }

    /**
     * The per-path planned-edit diff. The search refills it from the current node's {@code cameFrom}
     * chain before expanding (so reads reflect the placed/broken blocks the moves so far made). See
     * {@link PathEdits}.
     */
    public PathEdits pathEdits() {
        return pathEdits;
    }

    /** The shared, reusable edit accumulator a movement fills while folding in breaks/places. */
    public EditScratch edits() {
        return editScratch;
    }

    public BotCaps caps() {
        return caps;
    }

    /**
     * The per-pathfind inventory feasibility snapshot a live bot supplies — read once from its REAL
     * inventory before the search (the decided cheap cap, NOT a per-node depleting budget). Carries:
     * <ul>
     *   <li><b>{@code mining}</b> — the {@link MiningModel.Snapshot}: the bot's per-tool-category best tier
     *       (so {@link #breakable} can gate on "this bot can actually mine this block") + the resident
     *       per-(navtype × tier) tick table handle stage 1d reads;</li>
     *   <li><b>{@code consumesBlocks}</b> — whether placement draws from inventory ({@code
     *       placement.consumesBlocks});</li>
     *   <li><b>{@code placeableBlocks}</b> — the snapshotted count of carried placeable blocks (the scalar
     *       throwaway budget the placement cap reads when {@code consumesBlocks}). When {@code consumesBlocks}
     *       is off this is ignored (infinite conjured supply).</li>
     *   <li><b>{@code placeRemovalPremium}</b> — the precomputed removal-premium (ticks) {@link #placeCost}
     *       adds to every placement: the block's mine-out time × the {@code placement.removalCostWeight}
     *       config weight (Steve's "cost of potentially having to mine this block out later"), so placing a
     *       hard-to-remove block (obsidian) costs more than a soft one (dirt). Computed ONCE in {@link
     *       com.orebit.mod.platform.BotInventory#feasibility} (cold) over the representative placed block, then
     *       read on the hot path as a plain field add. {@code 0} when there's no snapshot or the weight is 0.</li>
     *   <li><b>{@code placeBaseCost}</b> — the configured flat per-placement base cost (ticks) the live bot's
     *       {@code placement.placeBaseCost} knob supplies, used in place of the static {@link #PLACE_BASE_COST}
     *       default by {@link #placeCost}. A behavioral "reluctance to place" penalty, not a physical time (see
     *       {@link #PLACE_BASE_COST}); {@code >= 0}. With no snapshot the static default is used instead.</li>
     *   <li><b>{@code breakBaseCost}</b> — the configured flat surcharge (ticks) added to <b>every folded
     *       break</b> ({@code mining.breakBaseCost}, the mining-side mirror of {@code placeBaseCost}): a
     *       behavioral "reluctance to edit the world" penalty on top of the real mining ticks {@link
     *       #breakCost} charges, letting an owner discourage gratuitous digging/punching without forbidding
     *       it. {@code >= 0}, default {@code 0} (and {@code 0} with no snapshot), so the all-defaults and
     *       headless searches price breaks exactly as before.</li>
     *   <li><b>{@code clutchMask}</b> — the set of {@link ClutchModel} fall-clutch kinds the bot CARRIES and
     *       that actually function in the dimension it is standing in, packed one bit per kind ({@link
     *       ClutchModel#bit}). A clutch is a block/fluid the bot drops into the landing cell mid-fall to blunt
     *       the impact (water, powder snow, slime, hay, bed), so a drop the fall model would otherwise price as
     *       lethal becomes a survivable one at the cost of one item plus the residual damage {@link
     *       ClutchModel#damageBlocks} quotes. Kept as a MASK, not a list, because the consumer is a per-
     *       candidate test on the search's hot path: {@code (clutchMask & bit) != 0} is one AND + one branch,
     *       no iteration and no allocation, and {@link ClutchModel#best} picks the cheapest qualifying kind
     *       out of it with pure integer/float math. Snapshotted ONCE per pathfind alongside {@code
     *       placeableBlocks} and under the same cheap-cap discipline: it is a "does the bot own one at all"
     *       precheck, NOT a depleting per-node budget — a path that spends two buckets against one carried
     *       bucket is netted by the mid-path replan, exactly as an over-spent placeable count already is.
     *       {@code 0} means no clutch is available, which is also what {@link #clutchMask()} reports when no
     *       snapshot was wired, so headless / benchmark / caps-only searches keep the historical
     *       refuse-the-lethal-drop behaviour bit-for-bit.</li>
     * </ul>
     * A plain record of primitives + the (resident, read-only) {@link MiningModel.Snapshot}; passing it to
     * {@link #setInventory} costs the hot path nothing (the gates do a field load + array index).
     */
    public record InventoryView(MiningModel.Snapshot mining, boolean consumesBlocks, int placeableBlocks,
            float placeRemovalPremium, float placeBaseCost, float breakBaseCost, int clutchMask) { }

    /**
     * Wire the per-pathfind inventory feasibility snapshot (once, after construction, before the search
     * loop) — see {@link #inventory}. Passing {@code null} leaves the gates in their historical caps-only
     * mode (headless / trace / tests). The live follower's plan path supplies one built from the bot's REAL
     * inventory via {@link com.orebit.mod.platform.BotInventory#feasibility}.
     */
    /**
     * This search's mining snapshot — the bot's best carried tier per tool category — or {@code null} for the
     * headless / benchmark / caps-only searches that supplied no {@link InventoryView}. Read ONCE per search
     * by {@link com.orebit.mod.pathfinding.blockpathfinder.cuboid.GoalForcedCost#probe}, never per node.
     */
    public MiningModel.Snapshot miningSnapshot() {
        InventoryView inv = inventory;
        return inv != null ? inv.mining() : null;
    }

    /**
     * This search's carried, dimension-usable fall-clutch set as a {@link ClutchModel} bitmask — see the
     * {@code clutchMask} component of {@link InventoryView}. {@code 0} for the headless / benchmark /
     * caps-only searches that supplied no {@link InventoryView}, so a clutch is offered ONLY when a live
     * bot's real inventory said it owns one; the no-snapshot mode keeps its historical fall pricing
     * unchanged. One field load + one record accessor — safe to call per candidate drop.
     */
    public int clutchMask() {
        InventoryView inv = inventory;
        return inv != null ? inv.clutchMask() : 0;
    }

    public void setInventory(InventoryView inventory) {
        this.inventory = inventory;
    }

    // ---- Edit-overlay mode switch ----------------------------------------------------------------------
    // The per-pop PathEdits diff reaches a movement's reads one of two ways. NORMAL (layered == false): the
    // search has written the diff INTO the grid view's per-search overlay copies of the touched sections
    // (EditOverlay), so descriptorAt/descriptorOf are raw grid reads that already show the planned
    // cobblestone/air/water/lava/toggled-openable -- no per-read PathEdits.kindAt probe at all (that probe
    // was 37-41% of an edit-heavy search's CPU, purely by call count: ~290 probes per pop, 86-99% of them
    // bounding-box rejects). LAYERED (layered == true): the historical per-read kindAt fold, kept for the
    // pops whose diff the overlay cannot represent (an edit on an unbuilt section, a toggled-openable
    // descriptor with no interned navtype, a saturated chunk cache) and for post-search diagnostic reads.
    // Both paths return byte-identical descriptors; the switch is one predictable branch per read. Defaults
    // to LAYERED so a context used outside the search loop (tests, the HPA* leaf mini-searches' own reads,
    // diagnostics) folds its diff per read exactly as before; only the search flips it off, per pop, after
    // the overlay apply succeeded.
    private boolean layered = true;

    /** Select the read path for the current pop -- see {@link #layered}. Set by the search per pop. */
    public void setLayered(boolean layered) {
        this.layered = layered;
    }

    /** Whether reads currently layer the diff per read (true) or trust the grid's edit overlay (false). */
    public boolean layered() {
        return layered;
    }

    /** The wired inventory feasibility snapshot, or {@code null} when none was supplied (caps-only mode). */
    public InventoryView inventory() {
        return inventory;
    }

    /**
     * Whether cell {@code (x,y,z)} has built nav data — the cheap gate that keeps the search inside the
     * loaded radius (so the bot never plans into chunks it can't see). The precise checks below read
     * live geometry; this only answers "is it loaded enough to trust."
     */
    public boolean built(int x, int y, int z) {
        if (ReadCensus.ENABLED) ReadCensus.readBuilt(x, y, z);
        return grid.built(x, y, z);
    }

    /**
     * Packed {@link NavBlock} descriptor for the cell (fine geometry) — a flat read from the resident
     * navtype grid (a live block read only as a fallback outside the built area).
     */
    public long descriptorAt(int x, int y, int z) {
        if (ReadCensus.ENABLED) ReadCensus.readDescriptorAt(x, y, z,
                ReadCensus.editOutcome(pathEdits, x, y, z, pathEdits.kindAt(x, y, z)));
        if (layered) {
            int kind = pathEdits.kindAt(x, y, z);
            if (kind == PathEdits.PLACED) return PLACED_DESC;
            if (kind == PathEdits.BROKEN) return AIR_DESC;
            if (kind == PathEdits.BROKEN_WATER) return WATER_DESC; // the predicted flood follows the dig (§6)
            if (kind == PathEdits.BROKEN_LAVA) return LAVA_DESC;   // same, lava-flavoured (§4.2)
            // An openable-set resolves against THIS cell's own descriptor (unlike PLACED's universal
            // constant): read the grid cell and force it into the target OPEN/CLOSED state via the unified
            // resolver — a door is a bare bit-43 flip (blocked edge follows its own facing/hinge), a
            // trapdoor RE-DERIVES its toggled geometry (topY/shape/NARROW_TOP — DESIGN-trapdoors.md §2).
            if (kind == PathEdits.SET_OPEN)   return NavBlock.withOpenableOpen(grid.descriptorAt(x, y, z), true);
            if (kind == PathEdits.SET_CLOSED) return NavBlock.withOpenableOpen(grid.descriptorAt(x, y, z), false);
        }
        return grid.descriptorAt(x, y, z);
    }

    // ---- Read-once seam: resolve a cell's grid slot ONCE, derive flags + descriptor from it -----------
    // The movement prologue reads a candidate cell three ways today (built / flagsAt / descriptorAt — each
    // its own section resolve of the same slot). packedAt collapses those to one resolve; flagsOf and
    // descriptorOf turn the returned slot into the same facts the separate reads gave.

    /**
     * The cell's whole packed grid slot in one section resolve, or {@link #UNBUILT} if it isn't built —
     * the read-once replacement for a {@link #built} gate followed by {@link #flagsAt}/{@link
     * #descriptorAt} on the same cell. Derive flags with {@link #flagsOf} and the descriptor with {@link
     * #descriptorOf} (which still layers the path-edit diff).
     */
    public int packedAt(int x, int y, int z) {
        if (ReadCensus.ENABLED) ReadCensus.readPacked(x, y, z);
        return grid.packedAt(x, y, z);
    }

    /** The {@link NavFlags} bitmask of a slot already read via {@link #packedAt} (caller ensures built). */
    public static int flagsOf(int packed) {
        return TraversalGrid.flagsOf(packed);
    }

    /**
     * The packed {@link NavBlock} descriptor for a slot already read via {@link #packedAt} — the read-once
     * form of {@link #descriptorAt} for a known-built cell. Layers the same path-edit diff (a placed/broken
     * cell reads as cobblestone/air) and otherwise turns the slot's navtype into its descriptor, with no
     * second section resolve and no live-block fallback ({@code packed} is already proven built).
     */
    public long descriptorOf(int x, int y, int z, int packed) {
        if (ReadCensus.ENABLED) ReadCensus.readDescriptorOf(x, y, z,
                ReadCensus.editOutcome(pathEdits, x, y, z, pathEdits.kindAt(x, y, z)));
        if (layered) {
            int kind = pathEdits.kindAt(x, y, z);
            if (kind == PathEdits.PLACED) return PLACED_DESC;
            if (kind == PathEdits.BROKEN) return AIR_DESC;
            if (kind == PathEdits.BROKEN_WATER) return WATER_DESC; // the predicted flood follows the dig (§6)
            if (kind == PathEdits.BROKEN_LAVA) return LAVA_DESC;   // same, lava-flavoured (§4.2)
            // Openable-set: resolve the built navtype forced into its target state (see descriptorAt —
            // door = bit flip, trapdoor = geometry re-derivation, dispatched by the unified resolver).
            if (kind == PathEdits.SET_OPEN || kind == PathEdits.SET_CLOSED)
                return NavBlock.withOpenableOpen(NavBlock.descriptor((short) TraversalGrid.navtypeOf(packed)),
                        kind == PathEdits.SET_OPEN);
        }
        return NavBlock.descriptor((short) TraversalGrid.navtypeOf(packed));
    }

    // ---- Neighbour-property flags (the precomputed NavFlags bitmask) --------------------------
    // These let a movement read multi-cell facts (body clearance, edit-hazard) in ONE grid access
    // instead of probing each cell with descriptorAt. Read the raw bitmask once per cell, decode both.

    /** {@code HEADROOM} level: ≥1 clear body cell (the cell directly above the floor is walk-clear). */
    public static final int HEADROOM_CRAWL = NavFlags.HEADROOM_CRAWL;
    /** {@code HEADROOM} level: ≥2 clear body cells (room to stand). */
    public static final int HEADROOM_WALK = NavFlags.HEADROOM_WALK;
    /** {@code HEADROOM} level: ≥3 clear body cells (room to jump up). */
    public static final int HEADROOM_JUMP = NavFlags.HEADROOM_JUMP;

    /** The raw 6-bit {@link NavFlags} bitmask at floor cell {@code (x,y,z)} (0 where unbuilt). */
    public int flagsAt(int x, int y, int z) {
        if (ReadCensus.ENABLED) ReadCensus.readFlags(x, y, z);
        return grid.flagsAt(x, y, z);
    }

    /**
     * NIBBLE layout ({@link TraversalGrid#DEPTH_LAYOUT_BITS} false): the E3 floorGap nibble at cell
     * {@code (x,y,z)} ({@link TraversalGrid#floorGap}) — {@link TraversalGrid#DEPTH_UNKNOWN} where unbuilt
     * or unmaintained, in which case the caller legacy-scans.
     *
     * <p><b>Four consumers</b> — {@code Fall} (jobs 1/2/3), {@code WalkOff} (the {@code fg == 0} reject),
     * {@code Parkour} (the falling down-scan's {@code fg >= capsDrop} reject) and {@code Climb} (the
     * {@code fg <= 1} standability guard); this Javadoc said two until 2026-09-17 — and the
     * free-second-resolve argument holds for only some. {@code Fall} reads it right after
     * {@link #flagsAt} on the SAME cell, so its resolve really is a cache-key compare plus an array index.
     * {@code WalkOff} reads it as the FIRST touch of that cell in each direction — deliberately, since on
     * flat ground the nibble alone ends the direction and is the whole per-direction cost — so it pays a
     * full resolve. All are correct; only the cost reasoning differs. Under the BITS layout the same four
     * read {@link #depthByteAt}.
     */
    public int floorGapAt(int x, int y, int z) {
        if (ReadCensus.ENABLED) ReadCensus.readFloorGap(x, y, z);
        return grid.floorGapAt(x, y, z);
    }

    /**
     * BITS layout ({@link TraversalGrid#DEPTH_LAYOUT_BITS} true): the whole LIVE depth byte at cell
     * {@code (x,y,z)} as an unsigned int ({@link com.orebit.mod.worldmodel.pathing.NavGridView#depthByteAt});
     * {@code 0xFF} where unbuilt. The caller tests {@link TraversalGrid#depthUnknown} FIRST (the pair test
     * is what makes the 0xFF fill read as "no claim"), then the bit it needs, and keeps the
     * {@link #editsDisjointFromColumn} trust gate over exactly the rows that bit summarises — the byte is
     * committed state and never sees the path's own edits. Same resolve cost as {@link #floorGapAt}.
     */
    public int depthByteAt(int x, int y, int z) {
        if (ReadCensus.ENABLED) ReadCensus.readDepthByte(x, y, z);
        return grid.depthByteAt(x, y, z);
    }

    /**
     * Whether the path's speculative edit diff is provably DISJOINT from the vertical column
     * {@code (x, yLo..yHi, z)} — the E3 nibble's trust gate: the floorGap memoizes COMMITTED state, so it
     * may replace a scan's reads only when no path edit can intersect the scanned column (a placed block is
     * a standable landing the nibble can't see; a broken one, a floor it wrongly reports). One empty test
     * plus at most six compares against the {@link PathEdits} bounding box — over-conservative only (a
     * false "relevant" costs the caller its legacy scan, never a wrong answer).
     */
    public boolean editsDisjointFromColumn(int x, int yLo, int yHi, int z) {
        PathEdits e = pathEdits;
        return e.isEmpty()
                || x < e.editMinX() || x > e.editMaxX()
                || z < e.editMinZ() || z > e.editMaxZ()
                || yHi < e.editMinY() || yLo > e.editMaxY();
    }

    /**
     * The box form of {@link #editsDisjointFromColumn}: whether the path's speculative edit diff is provably
     * DISJOINT from the inclusive box {@code (x0..x1, y0..y1, z0..z1)} — one empty test plus at most six
     * compares against the {@link PathEdits} bounding box, over-conservative only. The SHELL bit's trust gate
     * is the 3×3×3 box around the feet cell: the bit summarises the six orthogonal neighbours, and the box
     * is the cheapest superset with one compare per axis end.
     */
    public boolean editsDisjointFromBox(int x0, int y0, int z0, int x1, int y1, int z1) {
        PathEdits e = pathEdits;
        return e.isEmpty()
                || x1 < e.editMinX() || x0 > e.editMaxX()
                || z1 < e.editMinZ() || z0 > e.editMaxZ()
                || y1 < e.editMinY() || y0 > e.editMaxY();
    }

    /**
     * BITS layout, gate 3: {@link com.orebit.mod.worldmodel.pathing.NavGridView#shellAt} through the census
     * hook — {@code true} unless the depth byte at {@code (x,y,z)} is KNOWN with {@link TraversalGrid#SHELL}
     * clear. A {@code false} says "a maintained swimmable-water cell whose six neighbours were all water";
     * it is still committed state, so a consumer pairs it with {@link #editsDisjointFromBox}
     * (or uses {@link #sourceInterior}, which does both).
     */
    public boolean shellAt(int x, int y, int z) {
        int b = depthByteAt(x, y, z);
        return TraversalGrid.depthUnknown(b) || TraversalGrid.shell(b);
    }

    /**
     * <b>The gate-4 seam</b> (DESIGN-water-surface-flood.md §4, ruling R-SUPPRESS): is the FEET cell
     * {@code (x,y,z)}, whose descriptor {@code feetDesc} the caller already holds resident
     * ({@link #nodeFeetDesc} — the resident-descriptor form is the hot-path shape), provably INTERIOR
     * water: swimmable water, its LIVE depth byte KNOWN with {@link TraversalGrid#SHELL} clear, and the
     * path's edits disjoint from the 3×3×3 box around it (the byte is committed state and never sees the
     * path's own edits: a block the plan PLACED beside the cell would make it a shell cell the byte still
     * calls interior — the unsafe direction — so any edit in the box refuses the claim; a BREAK errs the safe
     * way, but the box test does not distinguish and need not). Zero reads on a non-water cell (the resident
     * mask test fails first); one depth read plus at most six compares otherwise. {@code false} is always
     * safe: it only ever declines a prune.
     */
    public boolean sourceInterior(long feetDesc, int x, int y, int z) {
        if (!water(feetDesc)) return false;
        int b = depthByteAt(x, y, z);
        return !TraversalGrid.depthUnknown(b) && !TraversalGrid.shell(b)
                && editsDisjointFromBox(x - 1, y - 1, z - 1, x + 1, y + 1, z + 1);
    }

    /** {@link #sourceInterior(long, int, int, int)} reading the feet descriptor itself
     *  ({@link #descriptorAt}, edit-aware — one extra read; diagnostics and tests). */
    public boolean sourceInterior(int x, int y, int z) {
        return sourceInterior(descriptorAt(x, y, z), x, y, z);
    }

    /**
     * BITS layout, gate 2 (DESIGN-jump-clear-bit.md §1.2/§5): whether the LIVE
     * {@link TraversalGrid#JUMP_CLEAR} bit at cell {@code (x,y,z)} PROVES that the four cells
     * {@code (x, y+1..y+4, z)} are all built, {@link #arcPassable} and carry a {@link #cellTransitCost} of
     * exactly {@code 0f} under this search's caps — so a jump-arc consumer may ACCEPT that prism (adding
     * {@code +0f} to its transit sum) without reading it. Four conditions, in order:
     * <ol>
     *   <li>{@link TraversalGrid#DEPTH_LAYOUT_BITS} — under the nibble layout bit 1 is part of the floorGap
     *       COUNT and proves nothing; every consumer is inert there (one static load).</li>
     *   <li>not {@link TraversalGrid#depthUnknown UNKNOWN} — the 0xFF fill (unbuilt / unswept) reads the
     *       bit SET, so the pair test must come first.</li>
     *   <li>the bit is set — the builder's {@code NavSectionBuilder.uninterrupted} over all four cells.</li>
     *   <li>{@link #editsDisjointFromColumn} over exactly {@code y+1..y+4}: the byte is committed state
     *       and never sees this path's edits. A PLACED cell in the column would wrong-admit (the live
     *       cell is air, the path's fold makes it solid); a BROKEN / SET cell is fail-safe on its own (the
     *       live cell was not uninterrupted, so the bit is clear), but the ALL-edits box is one gate for
     *       both and is over-conservative only.</li>
     * </ol>
     * A {@code false} answer proves nothing: the caller runs its per-cell walk unchanged, so emission is
     * byte-identical either way (the HEADROOM contract). One depth resolve ({@link #depthByteAt}) plus
     * the bbox compares.
     */
    public boolean jumpClearProves(int x, int y, int z) {
        if (!TraversalGrid.DEPTH_LAYOUT_BITS) return false;
        int b = depthByteAt(x, y, z);
        return !TraversalGrid.depthUnknown(b) && TraversalGrid.jumpClear(b)
                && editsDisjointFromColumn(x, y + 1, y + TraversalGrid.JUMP_CLEAR_ROWS, z);
    }

    /**
     * {@link #jumpClearProves} for the NODE's own floor cell — {@code (x,y,z)} MUST be the node handed to
     * {@link #resolveNode} for this pop (every {@code candidates} caller passes exactly that). The depth
     * byte is read at most once per pop and cached in {@link #nodeDepthByte}, so the four takeoff sites
     * that share it (Ascend's {@code srcClear}, the three jump takeoffs' {@code y+3}, Parkour's rising
     * takeoff {@code y+4}) cost one resolve between them, and a pop that never asks costs nothing.
     */
    public boolean nodeJumpClearProves(int x, int y, int z) {
        if (!TraversalGrid.DEPTH_LAYOUT_BITS) return false;
        int b = nodeDepthByte;
        if (b < 0) {
            b = depthByteAt(x, y, z);
            nodeDepthByte = b;
        }
        return !TraversalGrid.depthUnknown(b) && TraversalGrid.jumpClear(b)
                && editsDisjointFromColumn(x, y + 1, y + TraversalGrid.JUMP_CLEAR_ROWS, z);
    }

    /** Walkable clearance above the floor encoded in {@code flags} (none/crawl/walk/jump). */
    public static int headroom(int flags) {
        return NavFlags.headroom(flags);
    }

    /**
     * Whether EDITING cell {@code (x,y,z)} — breaking OR placing — would drop a gravity block onto the bot
     * ({@link NavFlags#RISKS_GRAVITY} at that cell: a gravity block resting directly on it, or an
     * unsupported one orthogonally adjacent). ONE grid read, and the entire implementation of
     * {@link EditScratch}'s fold-sited edit gate.
     *
     * <p><b>Read AT THE CELL BEING EDITED — never at a floor frame.</b> This replaces the static
     * {@code risksEdit(int flags)} predicate the movements used to call on a floor cell's stored bitmask
     * and then hand to {@code reset(boolean)}; that shape is what let {@code Pillar} fold ungated
     * landing-body breaks three cells from the cell it had tested (owner ruling 2026-08-21).
     */
    public boolean risksGravityAt(int x, int y, int z) {
        return NavFlags.risksGravity(flagsAt(x, y, z));
    }

    /**
     * Whether the resident HEADROOM bit <b>proves</b> floor {@code (.,y,.)} has at least {@code need}
     * walkable clearance ({@link #HEADROOM_WALK} / {@link #HEADROOM_JUMP}) — letting the caller skip the
     * per-cell {@code descriptorAt} probes entirely.
     *
     * <p>Two facts make this exact (MOVEMENT-DESIGN §8). (1) <b>The OOB bias is one-directional:</b>
     * out-of-section cells read as air, so a missing neighbour can only <i>inflate</i> the clearance
     * count, never hide a block — hence a {@code < need} reading is always trustworthy and is handled by
     * the {@code requireAir} fallback (which short-circuits on the first blocked in-section cell, so a
     * non-breaking bot rejects with no cross-section read; a breaking bot reads on to fold its breaks).
     * (2) <b>The trust threshold is per level:</b> clearance {@code N} is read from cells {@code y+1..y+N},
     * so the top cell needed is {@code y+need}; it stays inside the floor's own 16-tall section exactly
     * when {@code (y&15) + need <= 15}. So a WALK proof is exact up to {@code (y&15) <= 13} and only a JUMP
     * proof tightens to {@code <= 12} — verifying one fewer layer for the common walk case. A claims-clear
     * reading nearer the top face returns {@code false} here, so the caller verifies the real cells.
     *
     * <p>(The COLUMN build/patch path now computes near-seam bits against the section above — vertical
     * overscan, see {@code NavFlags} — so a live grid's top-row bits are honest, not just one-directional.
     * The per-level guard here is KEPT anyway: single-section producers without column context
     * ({@code classifyInto} — documented as the headless/test entry — and the neighbour-less 5-arg
     * {@code patchCell}) remain air-optimistic above. Do not relax it while those paths exist.)
     *
     * <p><b>The guard is one compare, but a guard that FIRES is not cheap</b> (recorded 2026-08-11 — the
     * old "costs one compare" note read as though the whole thing were free). A refused proof falls the
     * caller back to the per-cell {@code descriptorAt} probes, and the refusal is purely positional:
     * {@link #HEADROOM_WALK} is refused for {@code y&15 ∈ {14,15}} (12.5% of floor cells) and
     * {@link #HEADROOM_JUMP} for {@code y&15 ∈ {13,14,15}} (18.75%) — on a LIVE grid whose bits are
     * already exact there. Closing that gap means making the remaining producers seam-exact (or letting
     * the consumer learn the grid had column context), NOT deleting the guard: on a headless/test grid it
     * is the only thing standing between a trusted proof and an optimistic bit.
     *
     * <p><b>SELF-EDIT COHERENCE (owner-ratified 2026-07-30 — the place-box gate).</b> The resident flags
     * cannot see the current path's edits. For BREAKS that is fail-safe: the flags read the cell solid,
     * the proof fails, and the per-cell fallback is edit-aware. For PLACES it wrong-ADMITS: over open
     * terrain the flags prove clear, the per-cell reads are skipped, and a plank an EARLIER STEP of this
     * very path placed is invisible — the scaffold-treadmill bug (a support-chained bridge-down ladder
     * whose Descend zigzag re-entered the just-vacated column THROUGH its own plank, brk=0; pinned by
     * {@code SelfEditCoherenceTest}). So a proof is refused whenever the clearance COLUMN
     * {@code (x, y+1..y+need, z)} intersects the path's PLACE-only bounding box
     * ({@link PathEdits#placesIntersectColumn}) — those columns take the per-cell edit-aware path, which
     * either folds the honest break of the path's own plank or (a protected placed descriptor) refuses
     * the candidate. Place-free searches (the overwhelming common case) pay one predicted-false test;
     * place-carrying searches keep the prefilter everywhere their columns cannot touch the scaffold (the
     * wholesale any-places form of this gate measured FLOOD +8.8% / BRIDGE +17.6% — the box scoping is
     * what makes the coherence rule affordable).
     */
    public boolean headroomProves(int flags, int x, int y, int z, int need) {
        return !pathEdits.placesIntersectColumn(x, y + 1, y + need, z)
                && headroom(flags) >= need && (y & 15) + need <= 15;
    }

    // ---- Residual body clearance (DESIGN-trapdoors.md §4 — the generalized exact-fit rules) ------------
    // The HEADROOM grid flags stay whole-cell conservative (the strong fast path: flags may only
    // SHORT-CIRCUIT ACCEPT); when they fail, the exact fallback applies the residual rules, all in integer
    // sixteenths of the node's floor topY t:
    //   * c1 (lower body cell, floor+1) admits: passable OR open-trapdoor (a 3/16 wall-hugging panel
    //     coexists with the centered 0.6 body — worst case opposite panels leave 10/16 > 0.6). ANY closed
    //     trapdoor in c1 bisects → blocked.
    //   * c2 (upper body cell, floor+2) is NOT consulted at all when t ≤ 3 (body top = t/16 + 1.8 ≤
    //     1.9875 < 2.0 — this admits standing on a floor plate/carpet in a 2-tall hallway with a hard
    //     ceiling). Otherwise c2 admits: passable, OR open-trapdoor, OR a uniform high ceiling —
    //     ceilingMinY(c2) ≥ t − 3 (the integer-conservative form of −3.2; closed-TOP trapdoor 13, top slab
    //     8, everything else 0 — see NavBlock.ceilingMinY).
    // Cells containing trapdoors/top-slabs never had the HEADROOM flag, so flag-proven paths are
    // byte-identical; the residual tests ride BEHIND the passable-failure branch, so clear cells pay
    // nothing new.

    /**
     * Whether the bot's body can occupy transit/lower-body cell {@code d} — {@link #passable} <b>or</b> an
     * {@link NavBlock#openTrapdoor OPEN trapdoor} (the §4 residual: the wall panel coexists with the 0.6
     * body). The face-blind occupancy form (Fall/Climb columns, Pillar shafts, the face-blind {@code
     * requireBodyClear}); a face-aware crossing uses {@link #trapdoorEntryClear} so a panel is never crossed
     * through its own wall strip. One extra almost-always-false bit test behind the passable failure.
     */
    public boolean bodyPassable(long d) {
        return passable(d) || NavBlock.openTrapdoor(d);
    }

    /**
     * The §4 uniform-high-ceiling arm for an UPPER body cell {@code d} over a floor of top {@code floorTopY}:
     * {@code ceilingMinY(d) ≥ floorTopY − 3}. Admits a full-footprint collision band flush with the cell top
     * (closed-TOP trapdoor 13/16, {@link NavBlock#SHAPE_SLAB_TOP top slab} 8/16) exactly when the body top
     * ({@code floorTopY/16 + 1.8}) stays below its underside; everything else reports band 0 and never
     * admits. Meaningful only for {@code floorTopY > 3} — at {@code t ≤ 3} the upper cell is not consulted at
     * all (the exact-fit rule; callers gate before calling, and at {@code t ≤ 3} the 0-band would spuriously
     * pass {@code 0 ≥ t−3}).
     */
    public boolean ceilingAdmits(long d, int floorTopY) {
        return NavBlock.ceilingMinY(d) >= floorTopY - 3;
    }

    /**
     * Ensure floor {@code (fx,fy,fz)}'s two body cells (feet + head) are clear for a walker, recording any
     * needed breaks on {@code e}. Fast path: the HEADROOM bit {@link #headroomProves proves} ≥ WALK
     * clearance in one grid read — no per-cell probes, no edits. Otherwise read the real cells under the §4
     * residual rules (see the section comment above), folding breaks under {@code e}'s edit gate or
     * invalidating where blocked. This historical signature assumes a FULL-block floor ({@code floorTopY =
     * 16}) — door/plain-cell behavior is bit-identical to the pre-trapdoor form; callers that know the real
     * floor top thread it via the overload below.
     */
    public void requireBodyClear(EditScratch e, int fx, int fy, int fz, int flags) {
        requireBodyClear(e, fx, fy, fz, flags, 16);
    }

    /**
     * {@link #requireBodyClear} with the node's real floor top {@code floorTopY} (sixteenths — the value the
     * caller's rise math already holds) threaded in for the §4 exact-fit rules: the upper body cell is
     * skipped entirely at {@code floorTopY ≤ 3}, and otherwise gains the {@link #ceilingAdmits uniform
     * top-band} admit. Face-blind (the door-blind movements' form; the toward variant below is the crossing-
     * aware one).
     */
    public void requireBodyClear(EditScratch e, int fx, int fy, int fz, int flags, int floorTopY) {
        if (headroomProves(flags, fx, fy, fz, HEADROOM_WALK)) return;
        e.requireBodyCell(fx, fy + 1, fz);
        if (floorTopY > 3) e.requireUpperBody(fx, fy + 2, fz, floorTopY);
    }

    /**
     * {@link #requireBodyClear} made OPENABLE-AWARE for a horizontal crossing (P1 doors; DESIGN-trapdoors.md
     * §4–§5 trapdoors) — the variant the door-aware ground moves ({@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse} / {@code Ascend}) use. Identical to
     * {@code requireBodyClear} (same HEADROOM fast path) except each body cell is cleared via the face-aware
     * {@link EditScratch#requireAirToward} / {@link EditScratch#requireUpperBodyToward}, so an intact door not
     * blocking the ENTRY edge (derived from the move's {@code (dx,dz)}) or an open trapdoor panel parallel to
     * travel is passed FREE, and one blocking the crossed face folds its toggle SET. Byte-identical for every
     * non-openable cell. This historical signature assumes a full-block floor ({@code floorTopY = 16}).
     */
    public void requireBodyClearToward(EditScratch e, int fx, int fy, int fz, int flags, int dx, int dz) {
        requireBodyClearToward(e, fx, fy, fz, flags, dx, dz, 16);
    }

    /**
     * {@link #requireBodyClearToward} with the destination floor's real top {@code floorTopY} threaded in
     * (§4 exact-fit): the upper body cell is skipped at {@code floorTopY ≤ 3} (a plate/carpet floor under a
     * 2-tall ceiling walks), and otherwise gains the {@link #ceilingAdmits} arm (slab floor under a top-slab
     * ceiling walks; full floor under one still refuses). {@code floorTopY} is the height the body comes IN at: the
     * higher of the two floors, because a bot stepping down only drops once it has left its own floor. The call sites
     * pass plain {@code topY} values (a stair's 16, conservative).
     */
    public void requireBodyClearToward(EditScratch e, int fx, int fy, int fz, int flags, int dx, int dz,
                                       int floorTopY) {
        if (headroomProves(flags, fx, fy, fz, HEADROOM_WALK)) return;
        int entryEdge = ordinalOf(-dx, -dz); // the edge of the destination column the move crosses to enter
        e.requireAirToward(fx, fy + 1, fz, entryEdge);
        if (floorTopY > 3) e.requireUpperBodyToward(fx, fy + 2, fz, entryEdge, floorTopY);
    }

    /**
     * Can the bot's body occupy this cell? True only for non-colliding cells (air / plants) that hold
     * no fluid. Excludes water/lava (swimming is Tier 2) and any partial collision, so it's the
     * conservative "this cell is genuinely clear for feet or head" test the Tier 1 moves need.
     */
    public boolean passable(int x, int y, int z) {
        return passable(descriptorAt(x, y, z));
    }

    /**
     * {@link #passable(int, int, int)} on an already-read descriptor — the read-once form callers use
     * when they've already fetched the cell's descriptor (each {@code descriptorAt} still costs a section
     * lookup + array read — a live palette read outside the built grid — so re-reading the same cell
     * across predicates is wasteful).
     */
    public boolean passable(long d) {
        // Geometric "nothing collides" (the precomputed bit) AND no fluid AND not a teleport portal. The fluid
        // exclusion lives HERE, at the movement layer, not in the bit: water is geometrically passable (you can
        // float-walk it), but the WALK moves have no water cost, so a walker still treats a fluid cell as
        // non-clear. The SWIM moves use water() (below) for the cells passable() rejects for being water. The
        // portal exclusion (mirroring isSwimmableWater subtracting isBubble) keeps the bot's body — feet, head,
        // and every swept jump-arc prism cell — out of ALL teleport portals (nether/end/gateway), so the walker
        // routes AROUND them and never grazes one mid-path; the nether follower enters via a manual walk-in that
        // bypasses A*. This is the hottest predicate (read per node) — one branch-free AND on the loaded long.
        return NavBlock.isPassable(d) && NavBlock.fluid(d) == 0 && !NavBlock.isPortal(d);
    }

    /**
     * Can a running jump arc safely OVER this cell when it sits at the FLOOR level of a gap — the
     * "arced over like flat ground" rule shared by the aligned, offset and diagonal parkour scans. True
     * whenever the cell's collision top is no taller than a full block ({@code topY <= 16}): that covers
     * every {@link #passable} cell (empty shape ⇒ {@code topY == 0}) PLUS the non-passable-but-short
     * cells a sprint arc still clears — a fluid (a 1-wide lava/water pool has no collision box, {@code
     * topY == 0}; the arc keeps the hitbox above it, zero contact), décor, and full-block / slab tops
     * (jumped over like flat ground). A fence / wall (collision top ≈ 24) pokes above a full block into
     * the feet path and is NOT jumpable.
     *
     * <p>This is deliberately LOOSER than {@link #passable} in exactly one way — it admits fluids — so it
     * is correct for the floor OBSTACLE cell ONLY. The body-arc prism ({@code y+1..y+4} since the apex-head-row fix, the cells the
     * hitbox actually flies through) must still be proven strictly {@link #passable} by the caller, or a
     * tall lava/water column would read as jumpable and the bot would path through it and take damage.
     * The collision-first / hazard-second rule: a floor cell blocks a jump only when its collision top
     * clips the arc; a no-collision hazard (fluid, fire) is cleared by the arc and priced only on contact.
     */
    public boolean overJumpable(long d) {
        return NavBlock.topY(d) <= 16; // full-block top; a fence/wall (~24) clips the feet path
    }

    /**
     * Can the bot's body occupy this cell <b>while swimming</b> — a full water cell (no collision, holds
     * water)? The swim counterpart to {@link #passable}, which deliberately EXCLUDES fluids: surface- and
     * submerged-swim need exactly the cells {@code passable} rejects for being water. Lava (fluid 3) is
     * excluded — never swimmable. A <i>waterlogged solid</i> (a waterlogged slab/stair: water fluid
     * <b>plus</b> collision geometry) is also excluded — the bot's feet can't enter it — by the
     * {@link NavBlock#isPassable empty-shape} requirement, so this is "full water you can float in," not
     * merely "water is present." Reads the path-edit diff like the other predicates (a placed block reads
     * as cobblestone, a broken cell as air — neither is water).
     */
    public boolean water(int x, int y, int z) {
        return water(descriptorAt(x, y, z));
    }

    /**
     * Is the FLOOR cell {@code (x,y,z)} a climbable the bot can walk the TOP of — climbable, NOT standable,
     * and with a non-climbable cell above it? (Owner-ratified 2026-08-21.)
     *
     * <p>The three clauses are each load-bearing. <b>Climbable</b> is what makes the cell hold the bot at
     * all: it has no collision, so the only footing is vanilla's {@code onClimbable()} grab, which the
     * follower sustains by holding jump through the dip. <b>Not standable</b> keeps this off ordinary
     * floors (a waterlogged ladder-in-a-slab is standable and takes the normal flat walk). <b>Nothing
     * climbable above</b> is the boundary with {@link com.orebit.mod.pathfinding.blockpathfinder.movements.Climb}:
     * a climbable in the bot's FEET cell is a CURTAIN, which Climb owns as a sneak-speed lateral cling —
     * two movements must never compete for one geometry.
     */
    public boolean climbableFloorAt(int x, int y, int z) {
        return climbableFloorAt(descriptorAt(x, y, z), x, y, z);
    }

    /** {@link #climbableFloorAt(int, int, int)} with the FLOOR cell {@code (x,y,z)}'s descriptor already in
     *  hand (read-once form, §7.1); the feet cell above is still read, and only past the floor test. */
    public boolean climbableFloorAt(long floor, int x, int y, int z) {
        if (!NavBlock.isClimbable(floor) || NavBlock.isStandable(floor)) return false;
        return !NavBlock.isClimbable(descriptorAt(x, y + 1, z));
    }

    /**
     * {@link #climbableFloorAt(long, int, int, int)} with the FEET cell {@code (x,y+1,z)}'s packed slot
     * already resident too ({@link #ringFeetPacked}): the same two-stage test, and the feet descriptor is
     * derived through {@link #descriptorFrom} only AFTER the floor gate passes — so an unbuilt feet slot
     * pays its live-read fallback exactly where the read-through form would have, and nowhere else.
     */
    public boolean climbableFloorAt(long floor, int feetPacked, int x, int y, int z) {
        if (!NavBlock.isClimbable(floor) || NavBlock.isStandable(floor)) return false;
        return !NavBlock.isClimbable(descriptorFrom(x, y + 1, z, feetPacked));
    }

    /** {@link #water(int, int, int)} on an already-read descriptor (read-once form). */
    public boolean water(long d) {
        // Swimmable = full water cell, no collision (not a waterlogged solid). Single source of truth in
        // NavBlock so the swim movements and the region-tier window-target agree on what "water" means.
        return NavBlock.isSwimmableWater(d);
    }

    /**
     * <b>Would a STANDING bot whose head occupies {@code (hx,hy,hz)} have its EYES in water?</b> — the exact
     * vanilla precondition for <i>entering</i> the prone sprint-swim pose, and a strictly stronger test than
     * "the head cell holds water".
     * <p>Vanilla, {@code Entity.updateFluidOnEyes} → {@code Entity.isUnderWater} → {@code
     * Entity.updateSwimming}: swimming STARTS only while {@code isUnderWater()}, which requires the fluid
     * SURFACE in the cell containing {@code getEyeY()} to sit strictly above the eyes. Continuing to swim
     * needs merely {@code isInWater()} — which is why a bot can hold a swim through shallows it could never
     * have started in, and why this gate belongs on the START move alone.
     * <p>The arithmetic, all constants javap/source-verified against the shipped range:
     * <pre>
     *   standing eye  = feetY + 1.62          (Avatar.STANDING_DIMENSIONS, stable 1.17.1 -> 26.x)
     *   probe cell    = the HEAD cell         (floor(feetY + 1.62) == feetY + 1)
     *   submerged iff cellY + height &gt; eyeY  =&gt;  height &gt; 0.62  =&gt;  amount &gt;= 6   (6/9 = 0.667)
     *   height        = hasSameAbove ? 1.0 : amount / 9F      (FlowingFluid.getHeight)
     * </pre>
     * Hence the two-term test below: the amount threshold, OR water directly above (which forces the
     * surface to a full 1.0 no matter how little water is in this cell — a stacked column or the middle of
     * a waterfall).
     * <p><b>Why 6 across every version.</b> Versions 1.17&ndash;1.20.4 probe at {@code getEyeY() - 1/9}
     * instead of {@code getEyeY()}, which lowers the bar to {@code amount >= 5}; the offset was dropped at
     * 1.20.5 (verified by a constant-pool sweep of every cached jar in the range: the literal appears in
     * exactly one class up to 1.20.4 and nowhere at all from 1.20.5). Six is therefore a strict SUBSET of
     * what every supported version permits — it can never emit a move the physics will refuse, at the price
     * of declining amount-5 entry on the older half. That is a deliberate conservative choice (owner-ratified
     * 2026-08-20) and the reason this needs no {@code platform/} seam.
     * <p>An UNBUILT cell above reads as not-water, so the fallback is the amount threshold — refusing rather
     * than assuming, the safe direction for a move whose failure mode is a wedge.
     */
    public boolean eyesSubmergedWithHeadIn(int hx, int hy, int hz) {
        long head = descriptorAt(hx, hy, hz);
        if (!water(head)) return false;
        if (NavBlock.fluidLevel(head) >= EYE_SUBMERGE_MIN_AMOUNT) return true;
        // hasSameAbove: same fluid directly above forces this cell's surface height to a full 1.0.
        return built(hx, hy + 1, hz) && NavBlock.fluid(descriptorAt(hx, hy + 1, hz)) == NavBlock.fluid(head);
    }

    /**
     * Smallest fluid {@code amount} (1&ndash;8, {@link NavBlock#fluidLevel}) at which holding jump produces a
     * SWIM RISE rather than a ground jump. Derived from vanilla, not tuned: {@code LivingEntity.aiStep} routes
     * a held jump on {@code getFluidJumpThreshold()}, which is {@code 0.4} for a player —
     * <pre>
     *   fluidHeight &gt;  0.4              -&gt; jumpInLiquid()    (+0.04/tick swim rise, needs NO footing)
     *   fluidHeight &lt;= 0.4 &amp;&amp; onGround   -&gt; jumpFromGround()  (the 0.42 impulse, REQUIRES onGround)
     * </pre>
     * and {@code getOwnHeight} is {@code amount / 9F}, so {@code 4/9 = 0.444 > 0.4} while {@code 3/9 = 0.333}
     * falls short. Four is the first amount that floats a jump.
     */
    public static final int SWIM_RISE_MIN_AMOUNT = 4;

    /**
     * <b>Can a bot standing on floor {@code (x,y,z)} gain height out of the fluid at its feet?</b> — the exact
     * vanilla precondition for {@link com.orebit.mod.pathfinding.blockpathfinder.movements.ExitWater}, and the
     * gate that keeps it off the one state where NEITHER branch of the jump can fire.
     *
     * <p>Owner-measured in-game 2026-09-01 by sweeping a 1-deep stream and then digging the floor out from
     * under it, which separates the two variables cleanly:
     * <ul>
     *   <li><b>Amount 1&ndash;3 WITH solid footing</b> — the bot does not float; a plain ground jump fires and
     *       clears the lip. Fine.</li>
     *   <li><b>Amount 4+ (footing irrelevant)</b> — holding jump performs a swim rise. At exactly 4 the rise
     *       alone does not clear a full block, but vanilla's horizontal-collision boost
     *       ({@code jumpOutOfFluid}, {@code vy = 0.3F} while pressing the bank) finishes it. Fine.</li>
     *   <li><b>Amount 1&ndash;3 WITHOUT solid footing</b> — <b>IMPOSSIBLE.</b> Too shallow for
     *       {@code jumpInLiquid}, and {@code jumpFromGround} is gated on {@code onGround}, which is false. The
     *       bot has no way to gain height at all; measured, it became permanently trapped.</li>
     * </ul>
     * Amount 3 without footing was escapable only intermittently, on lucky collision-boost timing after
     * seconds of bobbing, so the owner's conservative ruling is to treat the whole {@code <= 3} band as
     * unavailable rather than emit an edge whose execution is a coin flip.
     *
     * <p>Same defect family as the {@code MODE_AUTO} pose seed fixed the same day: a LEVEL-AGNOSTIC water test
     * ({@code isSwimmableWater} — fluid type plus empty shape) standing in for physics that depends on fluid
     * HEIGHT. {@code ExitWater.candidates} asked only "is the feet cell fluid", so it emitted exits out of
     * one-ninth-deep puddles.
     */
    public boolean canRiseOutOfFluid(int x, int y, int z, long feetDesc) {
        return NavBlock.fluidLevel(feetDesc) >= SWIM_RISE_MIN_AMOUNT || solidFooting(x, y, z);
    }

    /**
     * Whether cell {@code (x,y,z)} is an <b>UP bubble column</b> ({@link NavBlock#BUBBLE_UP} — a soul-sand
     * column, {@code DRAG_DOWN=false}, that pushes an entity upward). Bubble cells are walled off from the
     * ordinary swim/walk vocabulary ({@link #water}/{@link #passable} both reject them — a bubble is water
     * fluid + empty shape but {@link NavBlock#isSwimmableWater} subtracts {@link NavBlock#isBubble}), so the
     * ONLY movement that enters one is {@link com.orebit.mod.pathfinding.blockpathfinder.movements.RideBubbleColumn}.
     * This is that move's self-gate + ride-scan probe. DOWN columns ({@link NavBlock#BUBBLE_DOWN} — magma) read
     * {@code false} here (the UP-only scope). One descriptor read + a bit compare; path-edit-aware like the
     * other predicates (a placed/broken cell is not a bubble). An UNBUILT cell reads air ⇒ {@code false}
     * (never ride into unknown).
     */
    public boolean bubbleUp(int x, int y, int z) {
        return NavBlock.bubbleDir(descriptorAt(x, y, z)) == NavBlock.BUBBLE_UP;
    }

    /** {@link #bubbleUp(int, int, int)} on an already-read descriptor (read-once form). */
    public boolean bubbleUp(long d) {
        return NavBlock.bubbleDir(d) == NavBlock.BUBBLE_UP;
    }

    /**
     * Whether {@code d} is a climbable block (ladder / scaffolding / the vine family — the {@link
     * NavBlock#isClimbable CLIMB} fingerprint bit) on an already-read descriptor (read-once form; {@code
     * Climb} resolves its cells via {@link #packedAt}/{@link #descriptorOf} — though NOT "exactly once"
     * as this said before 2026-08-11: it re-resolves its own floor cell {@code (x,y,z)} in the climb-down
     * arm and again in the hang test, and a third time in the trapdoor-stance branch, and its top-entry
     * and grab loops both touch the same four cardinal columns). Note the
     * climbable shapes diverge (bytecode-adjudicated 2026-07-31, NOTES-movement-physics.md §3): ladder
     * classifies {@code SHAPE_OTHER} and scaffolding {@code SHAPE_FULL} (the empty-context query returns
     * its stand-on-top stable shape) — both NOT {@link #passable}; scaffolding is genuinely
     * {@link #standable} (full-height collision top) while the LADDER is NOT (NARROW_TOP strips
     * STANDABLE in {@code withDerived} — this line claimed both standable before 2026-08-19; the code
     * is stricter), and both read as <i>blocked</i> by the resident HEADROOM bit — while
     * vines are empty-shape and passable. Climb predicates must therefore never go through
     * {@link #requireBodyClear} (it would fold a break of the ladder itself); they read cells directly
     * against {@link #passableOrClimbable}.
     */
    public boolean isClimbable(long d) {
        return NavBlock.isClimbable(d);
    }

    /**
     * Body-cell test along a climb column, on an already-read descriptor (read-once form): the bot's feet
     * or head can occupy this cell while climbing — genuinely clear ({@link #passable}), an <b>OPEN
     * trapdoor</b> ({@link #bodyPassable} — DESIGN-trapdoors.md §4/§6: a climb column is vertical occupancy
     * and an open panel's cardinal blocked face is never a vertical crossing's, so climbing through an open
     * hatch above a ladder shaft plans naturally where the ladder continues), <b>or</b> itself climbable
     * (the ladder/vine holds the body). VERTICAL-column cells only: {@code Climb}'s two LATERAL head-cell
     * consumers (grab/dismount) test face-aware instead ({@code passable || isClimbable ||}
     * {@link #trapdoorEntryClear} — a panel across the lateral entry face refuses, per the §4 per-cell
     * blocked-face rule). The one predicate that unifies the wall-shaped (ladder/scaffolding) and
     * empty-shaped (vine) climbables.
     */
    public boolean passableOrClimbable(long d) {
        return bodyPassable(d) || NavBlock.isClimbable(d);
    }

    /**
     * The vanilla trapdoor-over-ladder climb rule as a NEIGHBOR predicate (DESIGN-trapdoor-ladder-climb.md
     * §1/§3 — {@code LivingEntity.trapdoorUsableAsLadder}, bytecode-pinned 1.17.1→26.2): feet cell
     * {@code dFeet} is an OPEN trapdoor AND the cell below it {@code dBelow} is a ladder with EQUAL facing
     * (HALF and waterlogging are not consulted by vanilla; the {@link NavBlock#openTrapdoor} conjunct keeps
     * the §10 waterlogged-cells-stay-walls conservatism). Climbability of the trapdoor cell is
     * neighbor-dependent, so this can never be a descriptor bit — callers hold both descriptors. The
     * almost-always-false {@code openTrapdoor} bit test leads the conjunction, so trapdoor-free worlds pay
     * one predictable test.
     */
    public boolean trapdoorClimbable(long dFeet, long dBelow) {
        return NavBlock.openTrapdoor(dFeet) && NavBlock.isLadder(dBelow)
                && NavBlock.trapdoorFacing(dFeet) == NavBlock.ladderFacing(dBelow);
    }

    /**
     * Whether a CLOSED trapdoor mouth {@code dMouth} would become {@link #trapdoorClimbable trapdoor-climbable}
     * under a {@code SET_OPEN} the bot may fold (DESIGN-trapdoor-ladder-climb.md §4): a hand-toggleable
     * closed trapdoor ({@code doors.toggle} on, not iron — an IRON closed mouth refuses here and the climb
     * routes around/gives up, while an iron OPEN mouth climbs fine via {@link #trapdoorClimbable}) over a
     * ladder {@code dBelow} with EQUAL facing — the facing test uses the CLOSED trapdoor's packed facing,
     * which a toggle never changes. The almost-always-false {@link NavBlock#isTrapdoor} kind test leads the
     * conjunction. Callers fold the SET via {@link EditScratch#openClimbMouth} only after this returns true.
     */
    public boolean trapdoorMouthOpensForClimb(long dMouth, long dBelow) {
        return NavBlock.isTrapdoor(dMouth) && !NavBlock.trapdoorOpen(dMouth)
                && caps.mayToggleDoors() && NavBlock.handToggleable(dMouth) && !NavBlock.isFluid(dMouth)
                && NavBlock.isLadder(dBelow)
                && NavBlock.trapdoorFacing(dMouth) == NavBlock.ladderFacing(dBelow);
    }

    /**
     * Can the bot stand on top of this cell? True for any solid-topped shape (full / slab / stair /
     * layer / low partial) that isn't a fluid. Damaging floors (magma, cactus tops) ARE standable since
     * s52b — the damage is priced by {@link #floorHazardCost}, not walled off. Excludes
     * {@link NavBlock#SHAPE_OTHER} (fences/walls/panes — you don't get a clean footing on those) and
     * {@link NavBlock#SHAPE_EMPTY} (no floor at all).
     */
    public boolean standable(int x, int y, int z) {
        return standable(descriptorAt(x, y, z));
    }

    /** {@link #standable(int, int, int)} on an already-read descriptor (read-once form). */
    public boolean standable(long d) {
        return NavBlock.isStandable(d); // precomputed: solid-topped, no fluid, not damaging
    }

    /**
     * Can a precision-landing move (Parkour/DiagonalParkour) TARGET this cell as its landing floor?
     * {@link #standable(long)} minus {@link NavBlock#isNarrowTop narrow posts} (bamboo/chain/rod/
     * dripstone — either XZ support extent under the bot's 0.6 body width): a narrow top is a real floor
     * for every walking/grid purpose, but landing a jump square on a post the whole body overhangs is
     * shaolin parkour a human can't reasonably follow (owner ruling 2026-07-31). One extra mask on the
     * already-loaded long — never a new grid read.
     */
    public boolean parkourLandable(long d) {
        return NavBlock.isStandable(d) && !NavBlock.isNarrowTop(d);
    }

    /**
     * May a BALLISTIC landing rest on this floor descriptor — the TRAMPLE gate (owner ruling 2026-08-31,
     * the flagship (1194,63,1256) latch): {@code false} iff the floor is {@link NavBlock#isTrampleUnsafe
     * trample-unsafe} (farmland — {@code fallOn} tramples it to full dirt at chance {@code fallDistance −
     * 0.5} and lifts the lander +1/16 out of every cell-quantized landing acceptance — or a turtle egg,
     * which breaks) and the {@code pathing.allowTrampleLandings} lever ({@link BotCaps#mayTrampleLand})
     * is off. Consulted by every movement whose landing arrives with fall distance — Parkour,
     * DiagonalParkour, WalkOff, Descend, DiagonalDescend, Fall, MineDown. Deliberately NOT folded into
     * {@link #parkourLandable}: that predicate also serves {@link #solidFooting} (takeoffs never
     * trample) and Climb's arrest-deck checks. One mask test on the already-loaded long.
     */
    public boolean ballisticLandable(long d) {
        return caps.mayTrampleLand() || !NavBlock.isTrampleUnsafe(d);
    }

    /**
     * Is this cell safe for a jump ARC to fly through — {@link #passable(long)} AND not climbable?
     * Vanilla clamps motion to ±0.15 b/t while the FEET block is climbable (the {@code Climb} model's
     * documented physics), so a sprint arc whose flight path enters a vine/ladder cell is ARRESTED
     * mid-air and drops into the gap — while the planner sees the cell as free passable air, folds no
     * break for it (break-folding clears solid OBSTRUCTIONS; a passable cell never needs clearing —
     * the vine itself is perfectly vanilla-breakable, hardness 1 in the packed field, and merely
     * protected-by-default in the owner config), and prices no transit for it. Owner ruling
     * 2026-07-31: reject ANY climb block in the prism — the simple uniform rule, falling descent
     * columns included ({@code Climb}-down owns descending a vine; an arc must not fly through one).
     * The {@link #solidFooting} takeoff gate is the same bit for the same physics. One extra mask on
     * the already-loaded long — never a new grid read.
     */
    public boolean arcPassable(long d) {
        return passable(d) && !NavBlock.isClimbable(d);
    }

    /**
     * Can a FALL be arrested IN this cell — {@link #passable(long)} AND climbable (the vine family:
     * empty collision, so the arrest position within the cell is exact)? The solid climbables are
     * deliberately excluded: scaffolding's top catches a faller ON TOP (never inside), and a ladder cell
     * entered from above is a 0.0125-block knife-edge between hanging inside and standing on the 3/16
     * plate — a nondeterministic landing the planner must not emit (NOTES-movement-physics.md §3/§4).
     *
     * <p><b>Scope: BALLISTIC arrival only.</b> The knife-edge is a property of arriving at SPEED with no
     * control over where in that 0.0125 the feet land — miss the hang and the plate does not stop the drop,
     * so a ladder-arrested fall is a coin-flip on a death. It is emphatically NOT a rule about entering a
     * ladder from above in general: {@code Climb}'s §3.5 sink-in enters the same cell from the same side
     * from REST, grounded and servo-positioned, and is a supported move. Said explicitly because the phrase
     * was once quoted in {@code Climb} as a general refusal and cost a live stall its diagnosis (2026-08-27).
     * One extra mask on the already-loaded long — never a new grid read.
     */
    public boolean hangable(long d) {
        return passable(d) && NavBlock.isClimbable(d);
    }

    /** The collision top of the cell in sixteenths (0..31); 16 = full block, 8 = slab. */
    public int topYOf(int x, int y, int z) {
        return NavBlock.topY(descriptorAt(x, y, z));
    }

    /** {@link #topYOf(int, int, int)} on an already-read descriptor (read-once form). */
    public int topYOf(long d) {
        return NavBlock.topY(d);
    }

    /** Whether an already-read descriptor is a stair — the one predictable gate the ground moves test before
     *  taking the {@link #directionalTopY} branch (the common non-stair case is this single bit compare). */
    public boolean isStair(long d) {
        return NavBlock.isStair(d);
    }

    /** True if standing on the cell incurs a slow surface (soul sand / honey / cobweb / slime). */
    public boolean isSlow(int x, int y, int z) {
        return NavBlock.surface(descriptorAt(x, y, z)) == 1; // SURFACE_SLOW
    }

    /** {@link #isSlow(int, int, int)} on an already-read descriptor (read-once form). */
    public boolean isSlow(long d) {
        return NavBlock.surface(d) == 1; // SURFACE_SLOW
    }

    // ---- Pass-through hazard + through-slow costs (per body cell transited) -------------------
    // Two per-cell g-side surcharges for PASSABLE cells the bot's body moves through, both keyed off the
    // precomputed NavFlags prefilter bits so the common (hazard-free) candidate pays ONE bit test and zero
    // extra grid reads; the exact per-cell magnitude is resolved from the two body descriptors only when a
    // prefilter bit is set (rare). Caps-honest like Fall's damage penalty: the DAMAGE term is zero for an
    // invulnerable bot; the SLOW terms apply to everyone (physics slows an immune bot just the same).

    // ---- Damage pricing: ONE currency, caps.costPerHitpoint() (ticks per HP) -----------------------
    // Each damaging-but-passable body cell transited (fire, soul fire, sweet berry bush, wither rose,
    // powder snow — lava is unreachable: never passable) is priced as 1 HP × BotCaps.costPerHitpoint()
    // (the pathing.costPerHitpoint config knob, default 100). The whole damaging set shares the flat 1-HP
    // charge (the descriptor has a single damaging bit): a berry-bush cell is over-charged relative to
    // its real ~0.5–1 damage, which is the safe direction (route around when a comparable route exists).
    //
    // TUNING / BREAK-EVEN (why the old hardcoded DAMAGE_TRANSIT_COST = 40 was replaced): the detour a
    // hazard cell can buy is  costPerHitpoint / Traverse.FLAT_COST  walk-blocks per cell (the surcharge
    // divided by the 4.633-tick per-block ruler). At 40 that was only ~8.6 blocks — fine for the
    // SINGLE-BUSH regime (one hazard cell vs a short detour: the bot routes around), but in the MAZE
    // regime (N hazard cells between bot and goal, detour length growing with N) each cell's share of the
    // detour soon exceeded its ~9-block allowance and the planner rationally plowed a berry-bush maze
    // LETHALLY — cumulative death was never priced. At the default 100 each cell buys ≈ 21.6 blocks, so a
    // handful of cells justifies a 30–80-block detour. This scalar conversion is the ratified SHORT-TERM
    // fix; the ratified successor (NOT yet built) is a cumulative health-aware damage BUDGET — a per-path
    // HP ledger measured against the bot's remaining health, so N cells price superlinearly as they
    // approach lethality — which will replace the flat per-cell term when it lands.

    /**
     * Ticks added per HEAVY through-slow body cell ({@link NavBlock#TRANSIT_HEAVY} — cobweb). A cobweb
     * cuts movement to ~5% of walk speed, so traversing one webbed block takes {@code FLAT_COST / 0.05 ≈
     * 92.7} ticks; the surcharge is that minus the base walk already charged ({@code ≈ 92.7 − 4.6 = 88},
     * i.e. {@code FLAT_COST × (1/0.05 − 1)}). Large enough (~19 walk-blocks) that the planner mines or
     * routes around a web unless it is genuinely the only way.
     */
    public static final float WEB_TRANSIT_COST =
            com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse.FLAT_COST * (1f / 0.05f - 1f);

    /**
     * Ticks added per LIGHT through-slow body cell ({@link NavBlock#TRANSIT_LIGHT} — sweet berry bush,
     * powder snow, ~0.75× speed): {@code FLAT_COST × (1/0.75 − 1) ≈ 1.54} ticks. Small — a mild nudge that
     * charges an invulnerable bot too (the damage surcharge above prices the bush's pricks separately,
     * only for a mortal bot).
     */
    public static final float LIGHT_TRANSIT_COST =
            com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse.FLAT_COST * (1f / 0.75f - 1f);

    /**
     * Ticks added per FLUID through-slow body cell ({@link NavBlock#TRANSIT_FLUID} — lava, ~0.4× speed):
     * {@code FLAT_COST × (1/0.4 − 1) ≈ 6.95} ticks. Same construction as the two above, and the {@code 0.4}
     * is the reciprocal of {@link #LAVA_SWIM_COST_FACTOR} — one number, stated once, now carried in the
     * descriptor (owner ruling 2026-08-07).
     *
     * <p><b>Scope today:</b> this prices a GROUND move's body cells passing through lava (a {@code Fall}'s
     * drop column, a {@code Diagonal}'s corner columns) — which previously charged lava's damage but treated
     * it as no slower than air. It is deliberately NOT consulted by the swim rungs: those price lava through
     * {@link #lavaSwimCellCost}, whose {@code 2.5×} is a MULTIPLIER on the swim rate, and adding a flat
     * walk-derived surcharge on top would double-charge the same physics. Unifying the two is the
     * dwell-scaled cost-model arc (NOTES-vanilla-fluid-physics.md §5), not this constant.
     */
    public static final float FLUID_TRANSIT_COST =
            com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse.FLAT_COST * (1f / 0.4f - 1f);

    /**
     * The pass-through surcharge (ticks) for the two body cells above floor {@code (fx,fy,fz)}, gated by
     * the cell's already-read {@link NavFlags} bitmask {@code flags} — the g-side price of walking a body
     * through fire / a berry bush / powder snow (damage, mortal bots only) or a cobweb / bush / powder
     * snow (through-slow, every bot). Fast path: neither prefilter bit set (or the hazard bit set on an
     * invulnerable bot with no slow bit) → {@code 0f} with ZERO grid reads — the common case for every
     * candidate everywhere. Only when a bit fires are the two body descriptors read (path-edit-aware, so a
     * planned break of the hazard clears the charge) and priced per cell via {@link #cellTransitCost}.
     *
     * <p>Boundary: the hazard/slow prefilter bits are column-local (they read only the cells straight
     * above the floor) and the nav build/patch now overscans the vertical seam (the top rows of every
     * section read the section above — see {@code NavFlags} "Boundary handling"), so the prefilter is
     * EXACT for this method: a hazard just across a section's top face IS flagged and charged. (The old
     * within-section computation left the top ~3 floor rows of every section stale-CLEAR — this zero-read
     * fast path then transited a seam-row berry-bush maze for free, lethally. The one LATERALLY-read bit,
     * {@code HAS_FLUID_NEIGHBOR}, is folded across chunk faces by {@code EdgeScatter} and is not
     * read here.) Solid damaging blocks (cactus / magma / campfire) in the body space also set the
     * hazard bit, but {@link #cellTransitCost} charges only passable cells, so a folded BREAK of such a
     * block is priced by its mining ticks alone.
     *
     * <p>The swim family deliberately does not consult this: a swimmable cell ({@link
     * NavBlock#isSwimmableWater}: water fluid + empty shape) can never be damaging — fire cannot coexist
     * with water, a waterlogged campfire is extinguished, and the solid damaging blocks fail the
     * empty-shape test — and no through-slow block is a water cell.
     */
    /**
     * Flat 1-HP contact charge for a move that ENDS standing on a damaging floor (magma, campfire —
     * standable since the s52b hazard-media change), in the ONE damage currency
     * ({@code caps.costPerHitpoint}, 0 for an immune bot). The same safe flat-HP convention as the
     * pass-through hazard charge above (magma's real cost ≈0.5 HP/cell walked with i-frames — the flat
     * 1 HP over-charge is the safe direction). Descriptor form: one bit test on a descriptor already in
     * hand (the ground moves all hold their destination floor descriptor).
     */
    public float floorHazardCost(long floorDesc) {
        return (caps.takesDamage() && NavBlock.isDamaging(floorDesc)) ? caps.costPerHitpoint() : 0f;
    }

    /** Coordinate form of {@link #floorHazardCost(long)} for callers without the floor descriptor in hand
     *  (Fall's landing). Reads the descriptor ONLY for a mortal bot — an immune bot pays zero reads. */
    public float floorHazardCost(int x, int y, int z) {
        if (!caps.takesDamage()) return 0f;
        return NavBlock.isDamaging(descriptorAt(x, y, z)) ? caps.costPerHitpoint() : 0f;
    }

    /**
     * The per-cell cost of swimming through LAVA (s52b hazard-media, owner-ratified hard-coded lava
     * adjustments — lava's magnitude derives from BEING lava, no stored data): the water swim cost ×
     * {@link #LAVA_SWIM_COST_FACTOR} (vanilla lava locomotion is far slower than water) plus
     * {@link #LAVA_HP_PER_CELL} × {@code costPerHitpoint} immersion damage for a mortal bot (≈4 HP per
     * 10-tick i-frame window over the ~23 ticks a lava cell takes, plus burn aftermath). At the default
     * 100 ticks/HP one lava cell prices ≈ 1000+ ticks (~220 walk-blocks of detour) — A* crosses lava only
     * when nothing else exists; an immune bot pays only the slow factor.
     */
    public float lavaSwimCellCost(float waterCellCost) {
        return waterCellCost * LAVA_SWIM_COST_FACTOR
                + (caps.takesDamage() ? LAVA_HP_PER_CELL * caps.costPerHitpoint() : 0f);
    }

    /** Lava locomotion slow factor vs water swimming (~0.02 vs ~0.05 travel acceleration ⇒ ~2.5×). */
    public static final float LAVA_SWIM_COST_FACTOR = 2.5f;
    /** Flat HP charged per lava cell swum by a mortal bot (immersion + burn; derivation on
     *  {@link #lavaSwimCellCost}). */
    public static final float LAVA_HP_PER_CELL = 10f;

    /**
     * HP per <b>tick</b> of lava immersion for a mortal bot — the per-tick rate underlying
     * {@link #LAVA_HP_PER_CELL}: vanilla lava contact ({@code Entity.lavaHurt}) deals 4 HP per hurt
     * event, and the entity's ~10-tick post-hurt invulnerability window paces events while immersed, so
     * sustained immersion runs at {@code 4 HP / 10 ticks = 0.4 HP/tick}. Consistency with the per-cell
     * flat charge: {@code LAVA_HP_PER_CELL (10) ≈ 0.4 × ~23} ticks-per-lava-cell {@code (9.2) + burn
     * aftermath} — one physical rate, two integration windows. The burn tail is deliberately NOT added
     * here: it is a bounded few-seconds aftermath already amortised into the per-cell constant, and
     * against a multi-hundred-tick mining exposure it is noise in the conservative direction that
     * matters least (the immersion term already prices the dig as ruinous).
     */
    public static final float LAVA_HP_PER_TICK = 0.4f;

    /**
     * The <b>lava-exposure</b> term (DESIGN-fluid-flow-prediction.md §6, the 2026-08-17
     * adversarial-review correction): the damage cost of spending {@code exposedTicks} with the bot's
     * occupied cell reading lava — {@code exposedTicks × }{@link #LAVA_HP_PER_TICK}{@code ×
     * costPerHitpoint}, zero for an immune bot ({@link BotCaps#takesDamage} off — the §4.2
     * priced-not-forbidden split preserved: an immune bot's costs stay bit-identical to a world with no
     * lava at all). The one currency ({@code pathing.costPerHitpoint}) and the one physical rate above;
     * no new unit is invented.
     *
     * <p><b>Why it exists:</b> transit through COMMITTED lava is already priced (the swim family's
     * {@link #lavaSwimCellCost}, the ground moves' {@link #cellTransitCost} damage term), but
     * DIFF-CREATED lava — a {@link PathEdits#BROKEN_LAVA} fold — is invisible to the flags-based transit
     * prefilters ({@code flagsAt} never layers {@code PathEdits}), and {@code MineDown} calls no transit
     * pricing at all. Without this term a {@code BROKEN_LAVA} verdict would choose the edit <i>kind</i>
     * while adding <b>zero</b> cost, and a mortal bot would price a lava-flooding shaft identically to a
     * dry one — a free lethal offer. {@code MineDown} charges it per dig level whose feet cell reads
     * lava through scratch+diff, {@code exposedTicks} = that level's real mining ticks (the time the bot
     * genuinely stands burning while it digs).
     */
    public float lavaExposureCost(float exposedTicks) {
        return caps.takesDamage() ? exposedTicks * LAVA_HP_PER_TICK * caps.costPerHitpoint() : 0f;
    }

    /** A swimmable LAVA cell ({@link NavBlock#isSwimmableLava}) — read-once descriptor form. */
    public boolean lava(long d) {
        return NavBlock.isSwimmableLava(d);
    }

    public float bodyTransitCost(int flags, int fx, int fy, int fz) {
        boolean hazard = NavFlags.clearableHazard(flags) && caps.takesDamage();
        if (!hazard && !NavFlags.slowTransit(flags)) return 0f;
        return cellTransitCost(descriptorAt(fx, fy + 1, fz))
                + cellTransitCost(descriptorAt(fx, fy + 2, fz));
    }

    /**
     * The <b>edit-folding</b> form of {@link #bodyTransitCost(int, int, int, int)} for the ground moves
     * that carry an {@link EditScratch} (Traverse / Ascend / Descend — the moves whose folded edits the
     * follower's one-shot {@code applyEdits} replays before steering the step): where transiting a
     * passable hazard / through-slow body cell <i>intact</i> would cost more than <b>punching it out</b>
     * ({@link #breakableThrough}: real mining ticks + the {@code mining.breakBaseCost} surcharge, via
     * {@link #breakCost}), a break of that cell is folded onto {@code e} and the transit charge for it is
     * dropped — the "punch the berry bush / cobweb and walk through" option. This is exact same-node
     * arbitration, not tuning: both options land the identical search node, cost is the only relaxation
     * criterion, and a broken cell reads at least as good as the intact one downstream (it becomes air in
     * the path diff), so folding the cheaper of the two per cell yields the same relaxed g as emitting
     * both candidates — without a second sink call.
     *
     * <p>Same zero-read fast path as the non-folding form: no prefilter bit (or the hazard bit on an
     * invulnerable bot with no slow bit) → {@code 0f}, no grid reads, no fold — ordinary cells pay the
     * one predictable branch and nothing else. The fold honours the fold-sited {@code RISKS_GRAVITY} gate
     * inside {@link EditScratch}: a cell whose break would drop gravity transits INTACT at full price
     * (never invalidates — walking through is always legal). Note the gate's flags read now happens only
     * when a fold is actually about to occur, off the arbitration path.
     * Movements that fold no edits by design (Diagonal's corners, Fall's drop column, the airborne
     * Parkour family — nothing can usefully break mid-flight, and their executors have no break slot)
     * keep the non-folding form.
     */
    public float bodyTransitCost(EditScratch e, int flags, int fx, int fy, int fz) {
        boolean hazard = NavFlags.clearableHazard(flags) && caps.takesDamage();
        if (!hazard && !NavFlags.slowTransit(flags)) return 0f;
        return transitOrBreak(e, fx, fy + 1, fz) + transitOrBreak(e, fx, fy + 2, fz);
    }

    /**
     * One body cell of the folding transit read: charge {@link #cellTransitCost} for moving through it
     * intact, or — when the bot may break through it and that is strictly cheaper — fold the break onto
     * {@code e} (at {@link #breakCost}: real mining ticks + {@code mining.breakBaseCost}) and charge
     * nothing here (the break's own cost rides {@link EditScratch#extraCost}). Reached only when a
     * prefilter bit fired (rare); a zero-transit cell (the common case even then — one hazard cell of the
     * two) exits on the first compare with no further work.
     */
    private float transitOrBreak(EditScratch e, int x, int y, int z) {
        long d = descriptorAt(x, y, z);
        float transit = cellTransitCost(d);
        if (transit <= 0f) return 0f;
        if (breakableThrough(d)) {
            float bt = breakCost(d);
            // A refused fold (the fold-sited gravity gate) falls THROUGH to the intact transit charge —
            // punching the bush was only ever the cheaper of two legal options.
            if (bt < transit && e.breakThrough(x, y, z, bt)) return 0f;
        }
        return transit;
    }

    /**
     * Can the bot clear a <b>passable</b> hazard / through-slow cell by punching it out (the break-through
     * counterpart to {@link #breakable}, which deliberately requires real collision)? True only for an
     * empty-shape cell that actually charges a transit surcharge (damaging, or {@link NavBlock#transitSlow}
     * — a bush / cobweb / powder snow / fire), holds no fluid (water/lava aren't "broken"), when the bot
     * {@link BotCaps#canBreak may break}, the cell is not owner-{@link NavBlock#isProtected protected}
     * (never broken), and it is within the bot's {@link BotCaps#maxBreakHardness} cap — or is the
     * unbreakable sentinel with {@link BotCaps#allowUnbreakable} opted in (its own axis, priced at the
     * stand-in). No tool gate, matching {@link MiningModel.Snapshot#canMine}'s
     * stone-bare-hand rule: a missing tool only inflates the mining TIME ({@link #breakCost}), so the
     * cost comparison in {@link #transitOrBreak} arbitrates it (a bare-handed cobweb dig is ~400 ticks —
     * dearer than wading through — while a sword cuts it in ~20). Pure bit tests + caps field loads.
     */
    public boolean breakableThrough(long d) {
        if (!caps.canBreak()) return false;
        if (!NavBlock.isPassable(d) || NavBlock.fluid(d) != 0) return false;
        if (!NavBlock.isDamaging(d) && NavBlock.transitSlow(d) == NavBlock.TRANSIT_NONE) return false;
        // Owner-protected cells are never broken — this gate doesn't ride the BREAKABLE bit (passable
        // cells aren't "breakable geometry"), so the PROTECTED bit is tested explicitly here.
        if (NavBlock.isProtected(d)) return false;
        int h = NavBlock.hardness(d);
        // The unbreakable sentinel is its OWN axis (mining.allowUnbreakable), not ordered against the
        // maxBreakHardness cap — the stand-in breakCost is so large the transit comparison rejects it in
        // practice, but the gate stays parity-honest with the executor's grind path.
        if (h == UNBREAKABLE_HARDNESS) return caps.allowUnbreakable();
        return h <= caps.maxBreakHardness();
    }

    /**
     * The pass-through surcharge (ticks) for ONE already-read body-cell descriptor — the per-cell form for
     * movements that read the transited cells themselves ({@code Fall}'s drop column, {@code Diagonal}'s
     * corner columns), where no flags prefilter applies. {@code 1 HP ×} {@link BotCaps#costPerHitpoint}
     * for a damaging-but-passable cell when the bot {@link BotCaps#takesDamage takes damage} (the unified
     * damage currency — see the damage-pricing section comment above), plus the through-slow term ({@link
     * #WEB_TRANSIT_COST} / {@link #LIGHT_TRANSIT_COST}) for every bot. Pure bit tests on the descriptor
     * plus a caps field load — no reads, no allocation.
     */
    public float cellTransitCost(long d) {
        float c = 0f;
        if (caps.takesDamage() && NavBlock.isDamaging(d) && NavBlock.isPassable(d)) {
            c += caps.costPerHitpoint(); // 1 HP per damaging cell transited, in ticks-per-HP
        }
        int t = NavBlock.transitSlow(d);
        if (t == NavBlock.TRANSIT_HEAVY) c += WEB_TRANSIT_COST;
        else if (t == NavBlock.TRANSIT_LIGHT) c += LIGHT_TRANSIT_COST;
        else if (t == NavBlock.TRANSIT_FLUID) c += FLUID_TRANSIT_COST;
        return c;
    }

    // ---- Break / place (MOVEMENT-DESIGN.md §1, decision 1) ------------------------------------

    /**
     * Can the bot clear a body-blocking cell by mining it? True only when the bot {@link
     * BotCaps#canBreak may break}, the cell has real collision worth removing (not air/plant, which is
     * already passable), isn't a fluid (water/lava aren't "broken" — swim/avoid handle those), isn't
     * unbreakable (bedrock/barrier), <b>and is no harder than the bot's {@link BotCaps#maxBreakHardness}
     * mining cap</b> (the config knob: a soft-tool / no-tool bot can be limited to mining up to a given
     * hardness, while the default 255 means "mine anything breakable"). Reuses the existing {@code
     * shape}/{@code fluid}/{@code hardness} facts — no new NavBlock bit. (Tool / durability gating beyond
     * this hardness cap arrives with the inventory subsystem.)
     */
    public boolean breakable(int x, int y, int z) {
        return breakable(descriptorAt(x, y, z));
    }

    /** {@link #breakable(int, int, int)} on an already-read descriptor (read-once form). */
    public boolean breakable(long d) {
        // Precomputed geometry (solid, no fluid, not unbreakable, not owner-PROTECTED — the derived
        // BREAKABLE bit folds all four) AND the bot may break AND the block is within the bot's configured
        // mining-hardness cap. The cap is read straight off caps (a field load), so a movement still pays
        // one comparison, not a derivation. This fast path is byte-identical to the historical gate.
        if (caps.canBreak()
                && NavBlock.isBreakable(d)
                && NavBlock.hardness(d) <= caps.maxBreakHardness()) {
            // Phase 1c tool-feasibility gate: when a live bot supplied an inventory snapshot, additionally
            // require that the bot actually carries a tool able to mine this block (a tool-required block —
            // ore, obsidian — is un-minable without the correct tool category; a non-tool-required block is
            // always mineable bare-handed, only slower). The snapshot read is a field load + a couple of bit
            // extracts + one array index — no live Inventory access, hot-path safe. With no snapshot
            // (headless / trace / tests) this stays the historical caps-only gate.
            InventoryView inv = inventory;
            return inv == null || inv.mining().canMine(d);
        }
        // Slow tail (reached only where the historical gate said NO): the mining.allowUnbreakable opt-in.
        // A vanilla-unbreakable solid (hardness sentinel 255 — bedrock, barrier, portal frame) fails the
        // BREAKABLE bit above but may be ground out at the fixed stand-in cost when the owner opted in.
        // Its OWN axis: deliberately NOT subject to maxBreakHardness (the sentinel doesn't order against
        // real hardness) and NOT the tool gate (no tool mines bedrock; the stand-in is tool-independent).
        // PROTECTED always wins. With the flag off (the default) this is one predictable field-load branch
        // on the already-false path — behaviour unchanged.
        return caps.allowUnbreakable() && caps.canBreak()
                && NavBlock.hasCollision(d)
                && NavBlock.hardness(d) == UNBREAKABLE_HARDNESS
                && !NavBlock.isProtected(d);
    }

    /**
     * <b>Cold-path diagnostic only</b> (the failed-search column dump, {@code BlockPathfinder.dumpColumn}):
     * the reason {@link #breakable} is false for an already-read descriptor of a cell with collision, or
     * {@code null} when the cell is breakable (or is air/fluid — nothing to break). Maps each of the
     * {@link #breakable} gates to a short tag so a "solid wall the search won't dig through" reports WHY:
     * <ul>
     *   <li>{@code unbreakable} — quantized {@link #UNBREAKABLE_HARDNESS hardness 255} (vanilla {@code
     *       destroyTime < 0}: bedrock/barrier — or a mis-classified block reading negative destroy time);</li>
     *   <li>{@code tooHard(h=N>cap=M)} — real hardness {@code N} exceeds the bot's {@link
     *       BotCaps#maxBreakHardness} cap {@code M};</li>
     *   <li>{@code noTool} — a live inventory snapshot reports no carried tool can mine this block;</li>
     *   <li>{@code noBreakCap} — the bot {@link BotCaps#canBreak cannot break} at all.</li>
     * </ul>
     * Allocates a String (and concatenates) — acceptable because it runs only on a search FAILURE, once per
     * dumped cell, never in the search loop.
     */
    public String breakBlockedReason(long d) {
        if (!NavBlock.hasCollision(d)) return null; // air / plant / fluid: nothing to break, not a wall
        if (breakable(d)) return null;              // it IS breakable — the dump's 'k' tag already says so
        if (!caps.canBreak()) return "noBreakCap";
        if (NavBlock.isProtected(d)) return "protected"; // mining.protectedBlocks — never broken
        int h = NavBlock.hardness(d);
        if (h == UNBREAKABLE_HARDNESS) return "unbreakable"; // opt in via mining.allowUnbreakable
        if (h > caps.maxBreakHardness()) return "tooHard(h=" + h + ">cap=" + caps.maxBreakHardness() + ")";
        InventoryView inv = inventory;
        if (inv != null && !inv.mining().canMine(d)) return "noTool";
        return "?"; // gates all passed yet breakable() is false — a packing/logic slip worth seeing
    }

    /**
     * Can the bot create footing at an empty floor cell by placing a throwaway block? True only when the
     * bot {@link BotCaps#canPlace may place}, the cell is open ({@link NavBlock#isReplaceable} or genuinely
     * empty — so we don't try to place into a solid) and at least one of the FIVE candidate neighbours —
     * below and the four lateral, the cell ABOVE deliberately excluded (owner ruling 2026-08-23; see the
     * note on the return below) — holds a non-replaceable occupant to place against (the owner-verified
     * vanilla rule, s52b). The exact against-face is chosen by the follower at execution time from
     * whatever neighbour is still solid then.
     */
    public boolean placeable(int x, int y, int z) {
        return placeable(x, y, z, descriptorAt(x, y, z));
    }

    /**
     * {@link #placeable(int, int, int)} on the cell's already-read descriptor {@code d} (read-once form;
     * the neighbour cells are still read on demand — they're distinct cells, each read once).
     */
    public boolean placeable(int x, int y, int z, long d) {
        if (!caps.canPlace()) return false;
        // Phase 1b placement-from-inventory feasibility cap: when a live bot supplied a snapshot AND
        // placement consumes inventory, the bot can only place while it still carries a throwaway block. This
        // is the cheap scalar Baritone-style cap (the snapshotted carried-block count), NOT a per-node
        // depleting budget — a rare mid-path stack-exhaustion is netted by partial-path + replan. When
        // consumesBlocks is off (the default — infinite conjured supply) or no snapshot is present (headless
        // / trace / tests), this is a no-op, so the geometry test below is unchanged from today.
        InventoryView inv = inventory;
        if (inv != null && inv.consumesBlocks() && inv.placeableBlocks() <= 0) return false;
        if (!openForPlace(d)) return false;        // need an open cell to fill (replaceable/empty — fluids count)
        // Placement support (owner-verified vanilla semantics, s52b): a solid full cube — the only thing
        // the bot ever places — can be placed against an adjacent block that is not vanilla-REPLACEABLE.
        // Not "standable" (that's a walkability question —
        // it wrongly excluded damaging floors like magma and made bridging out of a magma field
        // impossible), and not "has a solid collision shape" either (torches/grass/dripstone are all
        // legal support in vanilla despite empty collision). A replaceable neighbour (air, water, lava,
        // fire, tall grass) is the one true non-support: placing "on" it would replace IT — the wrong
        // cell. The two vanilla caveats don't apply here: the bot never places slabs (slab-merge) nor
        // support-requiring blocks (torches). REPLACE_BIT is true per-state vanilla replaceability,
        // interned at classification via the Replaceable seam — pure descriptor bit math, no
        // block-identity checks.
        // FIVE faces, not six: the cell ABOVE is deliberately EXCLUDED (owner ruling 2026-08-23).
        // Supporting against it means clicking that block's UNDERSIDE — placing on the ceiling. Vanilla
        // permits it, but no movement benefits: every place the planner folds is a floor, a footing, a
        // bridge plank or a clutch, and each of those rests on the cell BELOW it or chains laterally off
        // the previous one. Admitting the ceiling only ever bought placements that look impossible in
        // play (standing on a block while placing another under it) and that the follower would have to
        // aim at an awkward, moving face. Restoring it is one disjunct if a movement ever needs it.
        return supportsPlacement(x, y - 1, z)
                || supportsPlacement(x + 1, y, z) || supportsPlacement(x - 1, y, z)
                || supportsPlacement(x, y, z + 1) || supportsPlacement(x, y, z - 1);
    }

    /**
     * Whether {@code d} is an open target a placed block could fill — vanilla-replaceable (which includes
     * water AND lava — placing into a fluid is valid and seals it, owner ruling s52b) or genuinely empty.
     * This is the "is the cell free" half of {@link #placeable}, split out because a
     * staircase step places a footing whose face comes from a freshly-placed <i>support</i> beneath it
     * (not from the footing's own neighbours), so {@code EditScratch} needs the open test on its own.
     */
    public boolean openForPlace(long d) {
        return NavBlock.isOpenForPlace(d); // precomputed: replaceable/empty, no fluid
    }

    // ---- Mining stance (vanilla Player.getDestroySpeed parity, owner-ratified 2026-08-16) -----------
    // javap-verified on 1.20.1 AND 1.21.11 (identical): getDestroySpeed applies two INDEPENDENT /5
    // penalties — eye in water without Aqua Affinity, and !onGround() — stacking to /25. The executor
    // (BotMining) pays them for real because it accumulates the live getDestroyProgress; until now the
    // planner priced every break at the dry grounded rate, a 5–25× model/reality divergence (the "x25
    // mining-cost lie"). Nothing in the bot models Aqua Affinity, so the multiplier is only ever ≥ 1 —
    // which is exactly what keeps GoalForcedCost's stance-blind dig-face premium an admissible lower
    // bound untouched. If Aqua Affinity (a DISCOUNT) is ever modelled, that premium must apply the same
    // best-case factor or it stops under-estimating.

    /** Vanilla mining penalty for digging while not on the ground (floating in a fluid, climbing):
     *  {@code getDestroySpeed}'s {@code if (!onGround()) f /= 5.0F}. */
    public static final float UNGROUNDED_MINING_MULT = 5f;
    /** Vanilla mining penalty for digging with the eye under water (no Aqua Affinity):
     *  {@code getDestroySpeed}'s submerged factor (0.2×). */
    public static final float SUBMERGED_MINING_MULT = 5f;

    /**
     * The mining-stance multiplier for breaks folded from the CURRENT node — derived lazily, at most once
     * per pop, from the node's own column through the path diff:
     * <ul>
     *   <li><b>ungrounded ×5</b> — the node's floor cell is not {@link #standable}: the bot digs while
     *       floating in a fluid or hanging on a climbable. Every ground move stands on a standable floor
     *       by construction, so this term is latent today and arms any future fluid/climb-mode fold;</li>
     *   <li><b>submerged ×5</b> — the HEAD cell ({@code y+2}) holds water. The eye sits ~1.62 above the
     *       feet, inside the head cell, so head-wet alone submerges it — owner-verified in-game
     *       2026-08-16: feet dry + head wet still mines at 5× (vanilla {@code
     *       isEyeInFluid(FluidTags.WATER)} tests the EYE, never the feet). Water only; a lava-swimming
     *       dig pays the ungrounded term instead.</li>
     * </ul>
     * The executor matches both terms: {@code BotMining} pays the live vanilla penalties, and the servo's
     * floor-settle ({@code SteerControl.stationKeep}) makes a bot with a standable floor genuinely
     * {@code onGround} while it mines. Neutral 1× (bit-identical costs) on dry grounded nodes and on
     * contexts never seeded with a node (grid-less tests, diagnostics).
     */
    float breakStanceMult() {
        if (!stanceKnown) {
            // Zero reads: the node's floor/head descriptors are resident since setNode (resolveNode).
            float m = standable(nodeFloorDesc) ? 1f : UNGROUNDED_MINING_MULT;
            if (water(nodeHeadDesc)) {
                m *= SUBMERGED_MINING_MULT;
            }
            stanceMult = m;
            stanceKnown = true;
        }
        return stanceMult;
    }

    /** Real mining-time cost (ticks) to fold one break of cell {@code (x,y,z)} in. */
    public float breakCost(int x, int y, int z) {
        return breakCost(descriptorAt(x, y, z));
    }

    /**
     * Real mining-time cost (ticks) to fold one break of an already-read descriptor (read-once form) — the
     * resident {@link MiningModel} table value for this block × the bot's best tool for its category, NOT a
     * magic-number stand-in (PRD §10 Phase 1d). When a live bot supplied an inventory snapshot the bot's own
     * tools set the speed; with no snapshot (headless / trace / benchmarks) it falls back to {@link
     * MiningModel#bareHandTicks bare-hand} ticks, so those searches use the same real-tick model with the
     * worst tool. Pure resident-table read (a field-key shift+mask + array index) — no per-node arithmetic,
     * no live inventory, hot-path safe (HOT-PATH-NO-ALLOC, favour-cpu-over-ram).
     *
     * <p>Every folded break additionally carries the flat {@code mining.breakBaseCost} surcharge ({@link
     * InventoryView#breakBaseCost} — the mining-side mirror of the place base cost): a behavioral
     * "reluctance to edit the world" penalty the owner can raise to discourage gratuitous digging. Default
     * {@code 0} (and {@code 0} with no snapshot), so nothing changes until the knob is set.
     *
     * <p>The callers ({@link EditScratch#requireAir}, the break-through fold) only reach here after {@link
     * #breakable}/{@link #breakableThrough} has proven the block mineable, so the table never returns
     * {@link MiningModel#UNMINEABLE} on this path.
     *
     * <p>The mining time is scaled by the node's {@link #breakStanceMult() mining-stance multiplier}
     * (vanilla {@code getDestroySpeed} parity: ×5 ungrounded, ×5 eye-under-water, stacking) — 1× on every
     * dry grounded node, where the cost is bit-identical to the historical value.
     */
    public float breakCost(long d) {
        return breakCost(d, breakStanceMult());
    }

    /**
     * {@link #breakCost(long)} at an EXPLICIT {@linkplain #breakStanceMult() mining-stance} multiplier —
     * for the one caller whose break is not performed from the expanding node's stance ({@code MineDown}'s
     * macro shaft: deeper levels dig from successively lower positions, wet-column latched). The stance
     * scales only the MINING-TIME term, exactly as vanilla scales destroy speed; the flat
     * {@code mining.breakBaseCost} surcharge is a behavioral reluctance-to-edit knob, not time, and stays
     * un-scaled. At 1× this is bit-identical to the historical cost.
     */
    public float breakCost(long d, float stanceMult) {
        InventoryView inv = inventory;
        // A vanilla-unbreakable block (reachable only via the mining.allowUnbreakable arm of breakable/
        // breakableThrough) has NO physical mining time — the resident tables hold the UNMINEABLE sentinel —
        // so it is priced at the tool-derived stand-in the executor's grind actually spends (parity in time,
        // not just permission): mining.unbreakableHardness through the pickaxe formula at the bot's best
        // pickaxe tier, so a diamond pick prices cheaper than a stone one. The grind accumulates the live
        // getDestroyProgress too, so the stance multiplier applies to it the same way. No snapshot
        // (headless/trace) ⇒ bare-hand tier. One extract + compare, only on the (rare) break-folding path.
        if (NavBlock.hardness(d) == UNBREAKABLE_HARDNESS) {
            int tier = inv != null ? inv.mining().bestTierOrdinal(NavBlock.Tool.PICKAXE.ordinal())
                                   : MiningModel.Tier.BARE.ordinal();
            return stanceMult * MiningModel.unbreakableTicks(tier) + (inv != null ? inv.breakBaseCost() : 0f);
        }
        return inv == null ? stanceMult * MiningModel.bareHandTicks(d)
                : stanceMult * inv.mining().ticksFor(d) + inv.breakBaseCost();
    }

    /**
     * The configured flat per-break surcharge ({@code mining.breakBaseCost}) alone — {@code 0} with no
     * snapshot. Read once per search by the {@code GoalForcedCost} dig-face probe so its premium tracks
     * {@link #breakCost}'s real per-block price while staying an admissible lower bound (real break =
     * {@code ticksFor ≥ fastestTicks}, plus this same base — mirroring how {@link #pillarPlaceCost}
     * carries the configured place base). A field load + a branch, never per node.
     */
    public float breakBaseCost() {
        InventoryView inv = inventory;
        return inv != null ? inv.breakBaseCost() : 0f;
    }

    /** Real cost (ticks) to fold one block placement at cell {@code (x,y,z)} in — tick-to-place + premium. */
    public float placeCost(int x, int y, int z) {
        return placeCost();
    }

    /**
     * Real cost (ticks) to fold one block placement in: the place-base term (the configured {@link
     * InventoryView#placeBaseCost} when a live bot supplied a snapshot, else the static {@link #PLACE_BASE_COST}
     * default for headless / trace / tests) plus a precomputed <b>removal premium</b> ({@link
     * InventoryView#placeRemovalPremium} — the placed block's mine-out time × {@code placement.removalCostWeight},
     * the cost of potentially having to mine it out later, so a hard block like obsidian is disfavoured vs. a
     * soft one like dirt) plus, when placement draws from the bot's REAL inventory ({@code
     * placement.consumesBlocks} on, carried on the snapshot), the {@link #PLACE_INVENTORY_PREMIUM} for spending
     * one of its finite blocks. With no snapshot (headless / trace / tests) the base falls back to the static
     * default, the premium is 0, and {@code consumesBlocks} is off, so those searches use the default base
     * unchanged. Every term is a precomputed SCALAR (a field load), NOT computed per node, so the formula stays
     * field loads + adds + a branch — hot-path safe. Position-independent today (a flat per-block model), but
     * exposed per-cell so a future per-block valuation can refine it without touching callers.
     */
    public float placeCost() {
        InventoryView inv = inventory;
        return (inv != null ? inv.placeBaseCost() : PLACE_BASE_COST)
                + (inv != null ? inv.placeRemovalPremium() : 0f)
                + (inv != null && inv.consumesBlocks() ? PLACE_INVENTORY_PREMIUM : 0f);
    }

    /**
     * Build-face place cost for the {@code GoalForcedCost} anti-flood heuristic: the configured/default place
     * base ({@link InventoryView#placeBaseCost} when a live bot supplied a snapshot, else the static {@link
     * #PLACE_BASE_COST}) plus the placed block's removal premium ({@link InventoryView#placeRemovalPremium}),
     * but deliberately WITHOUT the {@link #PLACE_INVENTORY_PREMIUM} term — so it stays an admissible LOWER
     * bound on the real per-block place cost {@link #placeCost} charges. The follower places the SOFTEST block
     * it carries (the one the snapshot's removal premium is measured from); running out only makes the real
     * cost higher, so under-crediting the inventory premium keeps the heuristic admissible. With no snapshot
     * (headless / trace / tests) this falls back to the static base alone, leaving those searches unchanged.
     * A precomputed SCALAR (field loads + a branch), read once per search by the probe — no per-node cost.
     */
    public float pillarPlaceCost() {
        InventoryView inv = inventory;
        return (inv != null ? inv.placeBaseCost() : PLACE_BASE_COST)
                + (inv != null ? inv.placeRemovalPremium() : 0f);
    }

    /** Whether a cell can SUPPORT a solid-cube placement on/against it: any occupant that is not
     *  vanilla-replaceable (owner-verified rule — includes torches, grass, dripstone, slabs, magma;
     *  excludes air, fluids, fire, plants). An unbuilt cell reads AIR → replaceable → no support. */
    private boolean supportsPlacement(int x, int y, int z) {
        return !NavBlock.isReplaceable(descriptorAt(x, y, z));
    }
}
