package com.orebit.mod.worldmodel.pathing;

import com.orebit.mod.pathfinding.blockpathfinder.Arrival;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.MiningModel;
import com.orebit.mod.pathfinding.blockpathfinder.RegionBound;
import com.orebit.mod.pathfinding.blockpathfinder.StepEdits;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.AABB;

/**
 * Tight, winding corridors full of doors and trapdoors in every state (plus slabs and carpets), 2 or 3 blocks high, in
 * bedrock. Every ground step of every planned route is replayed against vanilla's collision boxes, and an exhaustive
 * search over all door and trapdoor states says which corridors can be solved at all.
 *
 * <p><b>The body</b> is a box 0.6 wide and 1.8 tall, centred in its cell. A step raises it to some height, moves it
 * over the boundary at that height and lets it drop. Toggles happen while it stands still, also in the cell it stands
 * in: vanilla then keeps the player's pose if no pose fits, and a box that already overlaps the player does not stop
 * it ({@code VoxelShape.collideX}); if a lower pose fits, the player crouches or crawls.
 */
public class TightSpacesTest {

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    static final BlockState AIR = Blocks.AIR.defaultBlockState(), STONE = Blocks.STONE.defaultBlockState(),
            BEDROCK = Blocks.BEDROCK.defaultBlockState();
    static final int SIZE = 5, SITE = 7, SIDE = 63, HIGH = 60, FLOOR = 6;
    static final double EPS = 1e-4;

    @BeforeAll
    static void bootstrap() {
        MiningModel.buildTable();
        BlockPathfinder.LOG_TIMING = false;
    }

    interface World { BlockState at(int x, int y, int z); }

    /** One corridor: its cells in order (x,z), the floor row and how many rows are open above it. */
    record Site(int[][] cells, int y, int tall) { }

    // ---- physics ------------------------------------------------------------------------------------

    static int fl(double v) { return (int) Math.floor(v); }

    static AABB body(double x, double y, double z, double tall) {
        return new AABB(x - .3 + EPS, y + EPS, z - .3 + EPS, x + .3 - EPS, y + tall - EPS, z + .3 - EPS);
    }

    static void overlaps(World w, AABB b, Set<BlockPos> ignore, Set<BlockPos> out) {
        for (int x = fl(b.minX); x <= fl(b.maxX); x++) for (int y = fl(b.minY) - 1; y <= fl(b.maxY); y++)
            for (int z = fl(b.minZ); z <= fl(b.maxZ); z++) {
                BlockState s = w.at(x, y, z);
                if (s.isAir()) continue;
                BlockPos p = new BlockPos(x, y, z);
                if (ignore.contains(p)) continue;
                for (AABB c : s.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).toAabbs()) {
                    if (c.move(x, y, z).intersects(b)) { out.add(p); break; }
                }
            }
    }

    static boolean free(World w, AABB b, Set<BlockPos> ignore) {
        Set<BlockPos> o = new HashSet<>(2);
        overlaps(w, b, ignore, o);
        return o.isEmpty();
    }

    /** The heights of everything under or beside the body at (x,z), between {@code lo} and {@code hi}. */
    static List<Double> tops(World w, double x, double z, double lo, double hi, Set<BlockPos> ignore) {
        List<Double> r = new ArrayList<>();
        AABB f = body(x, lo, z, 1);
        for (int bx = fl(f.minX); bx <= fl(f.maxX); bx++) for (int bz = fl(f.minZ); bz <= fl(f.maxZ); bz++)
            for (int by = fl(lo) - 1; by <= fl(hi); by++) {
                if (ignore.contains(new BlockPos(bx, by, bz))) continue;
                for (AABB c : w.at(bx, by, bz).getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).toAabbs()) {
                    AABB m = c.move(bx, by, bz);
                    if (m.minX < f.maxX && m.maxX > f.minX && m.minZ < f.maxZ && m.maxZ > f.minZ
                            && m.maxY >= lo - EPS && m.maxY <= hi + EPS) r.add(m.maxY);
                }
            }
        return r;
    }

    /**
     * Where a bot standing at feet height {@code y} in cell (x,z) can end up by one step to (x+dx, z+dz). {@code
     * upright} leaves out what it never plans: crawling under an open panel or into a low cell. (It does crawl out of
     * its own cell from under a hatch it had to close.)
     */
    static Set<Double> step(World w, int x, double y, int z, int dx, int dz, boolean upright) {
        Set<Double> ends = new HashSet<>();
        double cx = x + .5, cz = z + .5, tall = 1.8;
        Set<BlockPos> in = new HashSet<>(2), none = Set.of();
        overlaps(w, body(cx, y, cz, 1.8), none, in);
        if (!in.isEmpty() && free(w, body(cx, y, cz, .6), none)) { // the player ducks
            in.clear();
            tall = free(w, body(cx, y, cz, 1.5), none) ? 1.5 : .6;
        }
        List<Double> lifts = tops(w, cx + dx, cz + dz, y, y + 1.2, in);
        if (dx != 0 && dz != 0) { lifts.addAll(tops(w, cx + dx, cz, y, y + 1.2, in)); lifts.addAll(tops(w, cx, cz + dz, y, y + 1.2, in)); }
        lifts.add(y);
        for (double h : new HashSet<>(lifts)) {
            if (h - y > .6 + EPS && tall < 1.8) continue; // no jump from a crawl
            boolean ok = true;
            AABB a = body(cx, y, cz, tall);
            if (!free(w, new AABB(a.minX, a.minY, a.minZ, a.maxX, h + tall - EPS, a.maxZ), in)) continue;
            int n = dx != 0 && dz != 0 ? 16 : 1;
            for (int i = 0; i < n && ok; i++) {
                AABB p = body(cx + dx * (double) i / n, h, cz + dz * (double) i / n, tall);
                AABB q = body(cx + dx * (i + 1.0) / n, h, cz + dz * (i + 1.0) / n, tall);
                ok = free(w, p.minmax(q), in);
            }
            if (!ok) continue;
            if (upright) {
                Set<BlockPos> hit = new HashSet<>();
                overlaps(w, body(cx, h, cz, 1.8).minmax(body(cx + dx, h, cz + dz, 1.8)), none, hit);
                if (hit.stream().anyMatch(b -> b.getX() != x || b.getZ() != z || !in.contains(b)
                        && w.at(b.getX(), b.getY(), b.getZ()).getOptionalValue(BlockStateProperties.OPEN).orElse(false))) {
                    continue;
                }
            }
            double land = tops(w, cx + dx, cz + dz, h - 2.01, h, none).stream().mapToDouble(d -> d).max().orElse(Double.NaN);
            // The bot stops up to 0.15 short of the centre (SteerControl.COLUMN_DEADBAND) and must drop from there too.
            if (n == 1 && land < h - EPS
                    && !free(w, body(cx + .85 * dx, land, cz + .85 * dz, h - land), in)) continue;
            if (!Double.isNaN(land) && free(w, body(cx + dx, land, cz + dz, 1.8), none)) ends.add(land);
        }
        return ends;
    }

    // ---- corridors ----------------------------------------------------------------------------------

    static BlockState trapdoor(Random r) {
        Block b = r.nextInt(6) == 0 ? Blocks.IRON_TRAPDOOR : Blocks.OAK_TRAPDOOR;
        return b.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.from2DDataValue(r.nextInt(4)))
                .setValue(BlockStateProperties.HALF, r.nextBoolean() ? Half.TOP : Half.BOTTOM)
                .setValue(BlockStateProperties.OPEN, r.nextBoolean());
    }

    static Site build(Random r, int ox, int y, int oz, Map<BlockPos, BlockState> m) {
        List<int[]> path = new ArrayList<>();
        int x = r.nextInt(SIZE), z = r.nextInt(SIZE), dir = r.nextInt(4), want = 5 + r.nextInt(4);
        path.add(new int[] {x, z});
        for (int tries = 0; path.size() < want && tries < 60; tries++) {
            if (r.nextInt(5) < 2) dir = (dir + (r.nextBoolean() ? 1 : 3)) & 3;
            Direction d = Direction.from2DDataValue(dir);
            int nx = x + d.getStepX(), nz = z + d.getStepZ();
            boolean used = nx < 0 || nz < 0 || nx >= SIZE || nz >= SIZE;
            for (int[] c : path) used |= c[0] == nx && c[1] == nz;
            if (used) { dir = r.nextInt(4); continue; }
            path.add(new int[] {x = nx, z = nz});
        }
        int tall = 2 + r.nextInt(2), openables = 0;
        int[][] cells = path.stream().map(c -> new int[] {ox + c[0], oz + c[1]}).toArray(int[][]::new);
        for (int i = 0; i < cells.length; i++) {
            BlockPos f = new BlockPos(cells[i][0], y, cells[i][1]);
            m.put(f, STONE);
            for (int u = 1; u <= tall; u++) m.put(f.above(u), AIR);
            if (i == 0 || i == cells.length - 1) continue;
            int k = r.nextInt(100);
            if (openables < 5 && k < 14) {
                BlockState d = (r.nextInt(6) == 0 ? Blocks.IRON_DOOR : Blocks.OAK_DOOR).defaultBlockState()
                        .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.from2DDataValue(r.nextInt(4)))
                        .setValue(BlockStateProperties.OPEN, r.nextBoolean())
                        .setValue(BlockStateProperties.DOOR_HINGE, r.nextBoolean()
                                ? net.minecraft.world.level.block.state.properties.DoorHingeSide.LEFT
                                : net.minecraft.world.level.block.state.properties.DoorHingeSide.RIGHT);
                m.put(f.above(1), d.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER));
                m.put(f.above(2), d.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
                openables++;
                continue;
            }
            for (int u = 0; u <= tall; u++) {
                int q = r.nextInt(100);
                if (openables < 5 && q < (u == 0 ? 10 : 24)) { m.put(f.above(u), trapdoor(r)); openables++; }
                else if (u > 0 && q >= 94) m.put(f.above(u), q < 97 ? Blocks.WHITE_CARPET.defaultBlockState()
                        : Blocks.STONE_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE,
                                q == 97 ? SlabType.BOTTOM : SlabType.TOP));
            }
        }
        return new Site(cells, y, tall);
    }

    /** The block row whose top surface is at {@code y}. */
    static int row(double y) {
        return (int) Math.ceil(y - EPS) - 1;
    }

    static boolean openable(BlockState s) {
        return s.is(Blocks.OAK_DOOR) || s.is(Blocks.OAK_TRAPDOOR);
    }

    static BlockState flip(BlockState s) {
        return s.setValue(BlockStateProperties.OPEN, !s.getValue(BlockStateProperties.OPEN));
    }

    /** A way through the corridor, trying every order of steps and toggles, or null when there is none. */
    static String solve(Site s, Map<BlockPos, BlockState> m, boolean toggle) {
        List<BlockPos> ops = new ArrayList<>();
        Map<Long, Integer> cellAt = new HashMap<>();
        for (int i = 0; i < s.cells.length; i++) {
            cellAt.put(BlockPos.asLong(s.cells[i][0], 0, s.cells[i][1]), i);
            for (int u = 0; toggle && u <= s.tall; u++) {
                BlockPos p = new BlockPos(s.cells[i][0], s.y + u, s.cells[i][1]);
                BlockState b = m.get(p);
                if (openable(b) && !(b.getBlock() instanceof DoorBlock
                        && b.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER)) ops.add(p);
            }
        }
        World[] worlds = new World[1 << ops.size()];
        ArrayDeque<int[]> todo = new ArrayDeque<>();
        Set<Long> seen = new HashSet<>();
        todo.add(new int[] {0, 16, 0});
        Map<Long, String> how = new HashMap<>();
        how.put(16L << 16, "");
        while (!todo.isEmpty()) {
            int[] at = todo.poll();
            if (!seen.add(((long) at[0] << 32) | ((long) at[1] << 16) | at[2])) continue;
            String soFar = how.get(((long) at[0] << 32) | ((long) at[1] << 16) | at[2]);
            if (at[0] == s.cells.length - 1 && at[1] == 16) return soFar;
            World w = worlds[at[2]];
            if (w == null) {
                Map<BlockPos, BlockState> n = new HashMap<>();
                for (int k = 0; k < ops.size(); k++) if ((at[2] >> k & 1) != 0) {
                    BlockPos p = ops.get(k);
                    n.put(p, flip(m.get(p)));
                    if (m.get(p).getBlock() instanceof DoorBlock) n.put(p.above(), flip(m.get(p.above())));
                }
                w = worlds[at[2]] = (x, y, z) -> {
                    BlockPos p = new BlockPos(x, y, z);
                    BlockState b = n.get(p);
                    return b != null ? b : m.getOrDefault(p, BEDROCK);
                };
            }
            int x = s.cells[at[0]][0], z = s.cells[at[0]][1];
            double y = s.y + at[1] / 16.0;
            for (int k = 0; k < ops.size(); k++) {
                BlockPos p = ops.get(k);
                if (Math.abs(p.getX() - x) + Math.abs(p.getZ() - z) > 1) continue;
                if (p.getX() == x && p.getZ() == z && p.getY() < y - EPS) continue; // it carries the bot
                int now = at[2] ^ 1 << k;
                todo.add(new int[] {at[0], at[1], now});
                how.putIfAbsent(((long) at[0] << 32) | ((long) at[1] << 16) | now, soFar + " flip" + rel(s, p));
            }
            for (Direction d : Direction.Plane.HORIZONTAL) {
                Integer c = cellAt.get(BlockPos.asLong(x + d.getStepX(), 0, z + d.getStepZ()));
                if (c == null) continue;
                for (double e : step(w, x, y, z, d.getStepX(), d.getStepZ(), true)) {
                    if (row(e) > row(y) + 1) continue; // no move of the bot climbs two rows at once
                    if (row(e) < row(y) - 1) continue; // a fall wants an empty column (Fall)
                    int h = (int) Math.round((e - s.y) * 16);
                    todo.add(new int[] {c, h, at[2]});
                    how.putIfAbsent(((long) c << 32) | ((long) h << 16) | at[2], soFar + " ->" + c + "@" + h);
                }
            }
        }
        return null;
    }

    // ---- replay of a planned route --------------------------------------------------------------------

    static final Set<String> GROUND = Set.of("Traverse", "Ascend", "Descend", "Diagonal", "DiagonalAscend", "DiagonalDescend");

    /** Null when every ground step can really be made, else what goes wrong. */
    static String replay(Site s, Map<BlockPos, BlockState> m, BlockPathPlan p, StringBuilder text) {
        Map<BlockPos, BlockState> now = new HashMap<>();
        World w = (x, y, z) -> {
            BlockPos q = new BlockPos(x, y, z);
            BlockState b = now.get(q);
            return b != null ? b : m.getOrDefault(q, BEDROCK);
        };
        int x = s.cells[0][0], z = s.cells[0][1];
        double y = s.y + 1;
        String bad = null;
        for (int i = 0; i < p.size(); i++) {
            StepEdits e = p.edits(i);
            StringBuilder es = new StringBuilder();
            for (int k = 0; e != null && k < e.breakCount(); k++) {
                now.put(BlockPos.of(e.breakAt(k)), AIR);
                es.append(" dig").append(rel(s, BlockPos.of(e.breakAt(k))));
            }
            String own = "";
            for (int k = 0; e != null && k < e.doorSetCount(); k++) {
                BlockPos b = BlockPos.of(e.doorSetAt(k));
                BlockState old = w.at(b.getX(), b.getY(), b.getZ());
                now.put(b, old.setValue(BlockStateProperties.OPEN, e.doorSetOpenAt(k)));
                es.append(e.doorSetOpenAt(k) ? " open" : " close").append(rel(s, b));
                if (b.getX() == x && b.getZ() == z && !e.doorSetOpenAt(k)) own = ", closing its own trapdoor";
                if (Math.abs(b.getX() - x) + Math.abs(b.getZ() - z) > 1 && bad == null) bad = "toggles something out of reach";
            }
            int nx = p.waypoint(i).getX(), fy = p.floorY(i), nz = p.waypoint(i).getZ();
            String move = p.movement(i).getClass().getSimpleName();
            text.append(' ').append(move).append(rel(s, new BlockPos(nx, fy, nz))).append(es).append(';');
            double want = tops(w, nx + .5, nz + .5, fy + EPS, fy + 1, Set.of()).stream().mapToDouble(d -> d).max().orElse(fy + 1);
            if (GROUND.contains(move)) {
                int dx = Integer.signum(nx - x), dz = Integer.signum(nz - z);
                while (bad == null && (x != nx || z != nz)) {
                    final double target = want;
                    Set<Double> ends = step(w, x, y, z, dx, dz, false);
                    if (ends.stream().noneMatch(v -> Math.abs(v - target) < 1 / 32.0)) {
                        bad = move + (want > y + EPS ? " up" : want < y - EPS ? " down" : " level") + own;
                        text.append(" <-- here;");
                    }
                    x += dx; z += dz; y = want;
                }
            }
            x = nx; z = nz; y = want;
        }
        return bad;
    }

    static String rel(Site s, BlockPos p) {
        for (int i = 0; i < s.cells.length; i++) {
            if (s.cells[i][0] == p.getX() && s.cells[i][1] == p.getZ()) return "(" + i + "," + (p.getY() - s.y) + ")";
        }
        return p.toShortString();
    }

    static String name(BlockState b) {
        if (b.isAir()) return ".";
        if (b.is(Blocks.STONE)) return "#";
        String s = b.getBlock().getDescriptionId().replace("block.minecraft.", "");
        if (b.getBlock() instanceof TrapDoorBlock) {
            return s.replace("oak_trapdoor", "td").replace("iron_trapdoor", "iron-td") + (b.getValue(BlockStateProperties.OPEN)
                    ? "-open-on-" : "-closed-to-") + b.getValue(BlockStateProperties.HORIZONTAL_FACING).getOpposite()
                    + "-" + b.getValue(BlockStateProperties.HALF);
        }
        if (b.getBlock() instanceof DoorBlock) {
            AABB c = b.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).bounds();
            return s + (b.getValue(BlockStateProperties.OPEN) ? "-open" : "-closed") + "-on-"
                    + (c.maxZ < .5 ? "north" : c.minZ > .5 ? "south" : c.maxX < .5 ? "west" : "east");
        }
        return s + (b.hasProperty(BlockStateProperties.SLAB_TYPE) ? "-" + b.getValue(BlockStateProperties.SLAB_TYPE) : "");
    }

    static String show(Site s, Map<BlockPos, BlockState> m) {
        StringBuilder t = new StringBuilder("tall " + s.tall);
        for (int i = 0; i < s.cells.length; i++) {
            t.append("\n      ").append(i);
            if (i > 0) t.append(' ').append(Direction.getApproximateNearest(s.cells[i][0] - s.cells[i - 1][0], 0, s.cells[i][1] - s.cells[i - 1][1]));
            for (int u = 0; u <= s.tall; u++) t.append(" | ").append(name(m.get(new BlockPos(s.cells[i][0], s.y + u, s.cells[i][1]))));
        }
        return t.toString();
    }

    // ---- the run ----------------------------------------------------------------------------------------

    static BotCaps caps(boolean dig, boolean toggle) {
        return new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL, true, BotCaps.DEFAULT_COST_PER_HITPOINT,
                dig, false, BotCaps.UNBREAKABLE, false, 20000, 1f, toggle, BotCaps.BREAK_PLACE.boxedInScanRadius());
    }

    static final String[] KIND = {"toggle", "no toggle", "dig and toggle"};
    static final BotCaps[] CAPS = {caps(false, true), caps(false, false), caps(true, true)};

    /** Counts per kind of bot: corridors, solvable, found, impossible, solvable but not found, long steps dearer. */
    static final class Tally {
        final int[][] n = new int[3][6];
        final Map<String, Integer> bad = new TreeMap<>();
        final Map<String, List<String>> examples = new TreeMap<>();
    }

    static Tally run(int from, int to, int keep) {
        Tally t = new Tally();
        for (int seed = from; seed < to; seed++) {
            Random r = new Random(seed);
            Map<BlockPos, BlockState> m = new HashMap<>();
            List<Site> sites = new ArrayList<>();
            for (int y = 2; y + FLOOR < HIGH; y += FLOOR) for (int ox = 1; ox + SIZE < SIDE; ox += SITE)
                for (int oz = 1; oz + SIZE < SIDE; oz += SITE) sites.add(build(r, ox, y, oz, m));
            NavGridView g = FloodScenes.build((x, y, z) -> m.getOrDefault(new BlockPos(x, y, z), BEDROCK), 0, 3);
            for (Site s : sites) one(t, g, m, s, keep);
        }
        return t;
    }

    /** The openables a player can operate: every trapdoor state, and every door state (lower half) after them. */
    static List<BlockState> everyTrapdoor() {
        return Blocks.OAK_TRAPDOOR.getStateDefinition().getPossibleStates().stream()
                .filter(b -> !b.getValue(BlockStateProperties.WATERLOGGED) && !b.getValue(BlockStateProperties.POWERED))
                .toList();
    }

    static List<BlockState> everyDoor() {
        return Blocks.OAK_DOOR.getStateDefinition().getPossibleStates().stream()
                .filter(b -> !b.getValue(BlockStateProperties.POWERED)
                        && b.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER).toList();
    }

    /**
     * A passage five cells long and two high that goes straight on, left or right in its third cell. {@code a} fills
     * the third cell and {@code b} the fourth: floor, feet and head.
     */
    static List<BlockState[][]> everyPassage() {
        List<BlockState> trapdoors = everyTrapdoor(), some = new ArrayList<>(trapdoors);
        some.add(AIR);
        BlockState[] plain = {STONE, AIR, AIR};
        List<BlockState[][]> all = new ArrayList<>();
        for (BlockState d : everyDoor()) {
            BlockState[] door = {STONE, d, d.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER)};
            all.add(new BlockState[][] {door, plain});
            for (BlockState e : everyDoor()) all.add(new BlockState[][] {door,
                    {STONE, e, e.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER)}});
            for (BlockState u : trapdoors) for (int i = 0; i < 3; i++) {
                BlockState[] n = plain.clone();
                n[i] = u;
                all.add(new BlockState[][] {door, n});
                all.add(new BlockState[][] {n, door});
            }
        }
        for (BlockState feet : some) for (BlockState head : some) all.add(new BlockState[][] {{STONE, feet, head}, plain});
        for (BlockState u : trapdoors) for (BlockState v : trapdoors) for (int i = 0; i < 9; i++) {
            BlockState[] n = plain.clone(), o = plain.clone();
            n[i / 3] = u;
            o[i % 3] = v;
            all.add(new BlockState[][] {n, o});
        }
        return all;
    }

    static Tally runEveryPassage(int keep) {
        Tally t = new Tally();
        Map<BlockPos, BlockState> m = new HashMap<>();
        List<Site> sites = new ArrayList<>();
        List<BlockState[][]> all = everyPassage();
        int x = 1, y = 2, z = 1;
        for (int i = 0; i < all.size() * 3; i++) {
            BlockState[][] cells = all.get(i / 3);
            int turn = i % 3 - 1;
            int[][] at = new int[5][];
            for (int k = 0; k < 5; k++) at[k] = k < 3 ? new int[] {x + 2, z + k}
                    : new int[] {x + 2 + turn * (k - 2), z + (turn == 0 ? k : 2)};
            for (int k = 0; k < 5; k++) for (int u = 0; u < 3; u++) {
                m.put(new BlockPos(at[k][0], y + u, at[k][1]), k == 2 ? cells[0][u] : k == 3 ? cells[1][u]
                        : u == 0 ? STONE : AIR);
            }
            sites.add(new Site(at, y, 2));
            if ((z += SITE) + SIZE >= SIDE) { z = 1; x += SITE; }
            if (x + SIZE >= SIDE) { x = 1; y += FLOOR; }
            if (y + FLOOR >= HIGH || i == all.size() * 3 - 1) {
                NavGridView g = FloodScenes.build((a, b, c) -> m.getOrDefault(new BlockPos(a, b, c), BEDROCK), 0, 3);
                for (Site s : sites) one(t, g, m, s, keep);
                m.clear();
                sites.clear();
                y = 2;
            }
        }
        return t;
    }

    private static void one(Tally t, NavGridView g, Map<BlockPos, BlockState> m, Site s, int keep) {
        BlockPos a = new BlockPos(s.cells[0][0], s.y, s.cells[0][1]);
        int[] last = s.cells[s.cells.length - 1];
        BlockPos b = new BlockPos(last[0], s.y, last[1]);
        for (int c = 0; c < 3; c++) {
            int[] n = t.n[c];
            n[0]++;
            String way = c < 2 ? solve(s, m, c == 0) : null;
            boolean can = way != null;
            if (can) n[1]++;
            float[] cost = new float[2];
            for (int k = 0; k < 2; k++) {
                boolean old = BlockPathfinder.MACRO_MOVES;
                BlockPathPlan p;
                try {
                    BlockPathfinder.MACRO_MOVES = k == 1;
                    p = BlockPathfinder.findPath(g, a, b, CAPS[c], null, new RegionBound(-8, 72, 0, 63, -8, 72), null,
                            BlockPathfinder.MODE_AUTO, null, 0L, null, Arrival.EXACT);
                } finally {
                    BlockPathfinder.MACRO_MOVES = old;
                }
                boolean found = p != null && !BlockPathfinder.lastWasPartial();
                cost[k] = found ? p.cost() : Float.POSITIVE_INFINITY;
                String who = KIND[c] + (k == 1 ? ", long steps" : ", single steps");
                if (!found) {
                    if (can && k == 1) { n[4]++; note(t, keep, KIND[c] + ": solvable but not found", show(s, m) + "\n     " + way); }
                    continue;
                }
                if (k == 1) n[2]++;
                StringBuilder text = new StringBuilder();
                String bad = replay(s, m, p, text);
                if (bad == null && c < 2 && !can && Arrays.stream(text.toString().split(";")).allMatch(q -> q.isBlank()
                        || GROUND.contains(q.trim().split("\\(")[0]))) bad = "found, but the full search says unsolvable";
                if (bad != null) { if (k == 1) n[3]++; note(t, keep, who + ": " + bad, show(s, m) + "\n     " + text); }
            }
            if (cost[1] > cost[0] + .05f) { n[5]++; note(t, keep, KIND[c] + ": long steps dearer", show(s, m)); }
        }
    }

    private static void note(Tally t, int keep, String what, String example) {
        t.bad.merge(what, 1, Integer::sum);
        List<String> l = t.examples.computeIfAbsent(what, k -> new ArrayList<>());
        if (l.size() < keep) l.add(example);
    }

    static String report(Tally t) {
        StringBuilder s = new StringBuilder();
        for (int c = 0; c < 3; c++) {
            int[] n = t.n[c];
            s.append(String.format(Locale.ROOT, "%-15s corridors %6d solvable %6d found %6d impossible %5d solvable but not found %5d long steps dearer %5d%n",
                    KIND[c], n[0], n[1], n[2], n[3], n[4], n[5]));
        }
        t.bad.forEach((k, v) -> s.append(String.format(Locale.ROOT, "%6d  %s%n", v, k)));
        t.examples.forEach((k, l) -> l.forEach(e -> s.append("* ").append(k).append("\n      ").append(e).append('\n')));
        return s.toString();
    }

    @Test
    void everyRouteCanBeWalkedAndEverySolvableCorridorIsSolved() {
        check(run(1, 4, 2)); // over many more worlds, 1 corridor in 5000 needs two plates closed at once and is missed
    }

    @Test
    void everyDoorAndTrapdoorInAStraightOrTurningPassage() {
        check(runEveryPassage(2));
    }

    private static void check(Tally t) {
        String report = report(t);
        for (int c = 0; c < 3; c++) {
            assertTrue(t.n[c][2] > 100, "enough routes to mean something\n" + report);
            assertEquals(0, t.n[c][3], "impossible routes\n" + report);
            assertEquals(0, t.n[c][4], "solvable corridors without a route\n" + report);
            assertEquals(0, t.n[c][5], "corridors where long steps cost more\n" + report);
        }
    }
}
