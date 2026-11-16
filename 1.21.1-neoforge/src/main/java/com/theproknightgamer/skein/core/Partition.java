package com.theproknightgamer.skein.core;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * A reusable split of one level's work into cells that are safe to run at the
 * same time, grouped into the passes of {@link Grid}: four, or nine for a grid
 * of three offsets.
 *
 * <p>The same shape serves entities, random-ticked chunks and block entities:
 * each of them is a pile of things at known positions, and each of them needs
 * the pile turned into groups where nothing in one group can reach anything in
 * another. What differs is only how a member's footprint is measured, which the
 * caller passes in.
 *
 * <p>The buffers are kept from tick to tick and the cells are recycled through a
 * free list, so a steady-state tick allocates nothing here.
 *
 * <h2>Wide members</h2>
 *
 * <p>A member whose footprint is too wide for the grid's cells -- a villager,
 * bee or blaze, whose follow range reaches sixteen blocks past the margin -- is
 * interior to one of the four offsets over only part of each axis: a villager
 * over half of it, so over a quarter of the plane. The rest used to run
 * serially after every pass, and a village is mostly villagers: measured on
 * 1440 penned animals with a villager in each pen, that serial tail of about
 * 110 villagers took longer than all the parallel cells together.
 *
 * <p>Those members are now filed again, once everything else has been, into
 * four more passes over a grid whose cells are wide enough to hold them -- the
 * same geometry and the same guarantee at a coarser size, so nothing in one of
 * its cells reaches another of the same pass. The cell size is chosen per tick
 * from the members that need it: wide enough for seven in eight of them
 * wherever they stand. Whatever the wide grid cannot hold still runs serially.
 *
 * <p>Only a footprint the ordinary grid could already hold somewhere -- one
 * narrower than a cell less two margins -- is admitted. Such a member already
 * ticks on a worker whenever it stands well inside a cell, so the wide grid
 * changes how often that happens, not whether: its reach is the reach the
 * loaded margin and every other rule were sized for. An enderman, a ghast, a
 * large contraption or ship has never ticked anywhere but the level thread,
 * reads further than the chunks a worker is guaranteed, and stays there.
 */
public final class Partition<T> {

    /** Room for the grid's passes (four or nine), then the wide grid's from {@link #WIDE_PASS}. */
    public static final int PASSES = 18;
    /** The first pass of the wide grid. */
    public static final int WIDE_PASS = 9;
    /** Fewer wide members than this are not worth four more barriers; they run serially. */
    static final int MIN_WIDE = 8;
    /** The widest the wide grid's cells may be, in cells of the ordinary grid. */
    private static final int MAX_WIDE_REGIONS = 4;

    /** One cell of one grid: the work in it, and the writes that work parked. */
    public static final class Cell<T> {
        long key;
        /** The interior every member's footprint lies in, in blocks; see {@link Partition#order}. */
        int minX, maxX, minZ, maxZ;
        /** Where {@link Partition#order} last listed this cell. */
        int index;
        /** How long this cell took the last time it ran; see {@link Partition#timed}. */
        long nanos;
        final ObjectArrayList<T> items = new ObjectArrayList<>();
        final DeferredBuffer deferred = new DeferredBuffer();

        public List<T> items() {
            return this.items;
        }

        public DeferredBuffer deferred() {
            return this.deferred;
        }
    }

    /** Largest cells first so the longest task starts earliest; key breaks ties so the split is reproducible. */
    private final Comparator<Cell<T>> longestFirst =
            Comparator.<Cell<T>>comparingInt(cell -> -cell.items.size()).thenComparingLong(cell -> cell.key);

    private final List<Long2ObjectMap<Cell<T>>> index = new ArrayList<>(PASSES);
    private final List<ObjectArrayList<Cell<T>>> passes = new ArrayList<>(PASSES);
    private final List<Cell<T>> spare = new ArrayList<>();
    private final ObjectArrayList<T> serial = new ObjectArrayList<>();
    private final List<T> all = new ArrayList<>();
    /** Members no cell of the grid holds, waiting for the wide grid to be sized. */
    private final ObjectArrayList<T> wide = new ObjectArrayList<>();
    /** Their footprints, four values each: minX, maxX, minZ, maxZ. */
    private double[] wideSpans = new double[64];
    private double[] wideWidths = new double[16];

    private Grid grid = new Grid(128, 32);
    private Grid wideGrid = new Grid(256, 32);
    /**
     * What the entity phase keeps here about its grid: {@link #measureCrowding} on
     * the ordinary grid, smoothed, whether the next tick goes on a finer grid, and
     * the ticks on the finer one since the ordinary one was last measured.
     */
    private double crowding;
    private boolean crowded;
    private int crowdedTicks;

    public Partition() {
        for (int i = 0; i < PASSES; i++) {
            this.passes.add(new ObjectArrayList<>());
            this.index.add(new Long2ObjectOpenHashMap<>());
        }
    }

    public void begin(Grid grid) {
        this.grid = grid;
        for (List<Cell<T>> cells : this.passes) {
            for (Cell<T> cell : cells) {
                recycle(cell);
            }
            cells.clear();
        }
        for (Long2ObjectMap<Cell<T>> map : this.index) {
            map.clear();
        }
        this.ordered.clear();
        this.serial.clear();
        this.all.clear();
        this.wide.clear();
    }

    /**
     * Files one member by its footprint, or into the serial set if no grid holds
     * it -- which happens to a footprint wider than the stretch where the two
     * offsets of an axis hand over, such as a mob that reaches much further than
     * the margin, and otherwise only when the configured cell is smaller than
     * four margins, which the config clamp rules out.
     */
    public void place(T item, double minX, double maxX, double minZ, double maxZ) {
        this.all.add(item);
        long cellX = this.grid.locate(minX, maxX);
        long cellZ = this.grid.locate(minZ, maxZ);
        if (cellX == Grid.NO_CELL || cellZ == Grid.NO_CELL) {
            int at = this.wide.size() * 4;
            if (at + 4 > this.wideSpans.length) {
                this.wideSpans = Arrays.copyOf(this.wideSpans, this.wideSpans.length * 2);
            }
            this.wideSpans[at] = minX;
            this.wideSpans[at + 1] = maxX;
            this.wideSpans[at + 2] = minZ;
            this.wideSpans[at + 3] = maxZ;
            this.wide.add(item);
            return;
        }
        long key = ChunkPos.asLong((int) (cellX >> 2), (int) (cellZ >> 2));
        cellFor(this.grid, 0, cellX, cellZ, key).items.add(item);
    }

    /**
     * Files the members the grid could not hold into the wide grid's passes, or
     * the serial set; see the class comment. Called once everything has been
     * placed, before the passes run.
     */
    public void fileWide() {
        fileWide(2);
    }

    /**
     * {@link #fileWide()} on a wide grid of {@code offsets} offsets per axis.
     * Three make its cells hold a quarter of what two do, over nine passes
     * instead of four: worth it only where a pass costs no barrier (see
     * {@link #order}).
     */
    public void fileWide(int offsets) {
        int total = this.wide.size();
        if (total == 0) {
            return;
        }
        if (this.wideWidths.length < total) {
            this.wideWidths = new double[Math.max(total, this.wideWidths.length * 2)];
        }
        // Admit only what the ordinary grid could hold somewhere (see the class
        // comment), compacting in place; the rest keeps to the serial set. The
        // comparison is written so that a NaN width is refused too.
        double admit = this.grid.wideAdmit();
        int count = 0;
        for (int i = 0; i < total; i++) {
            int from = i * 4;
            double width = Math.max(this.wideSpans[from + 1] - this.wideSpans[from],
                    this.wideSpans[from + 3] - this.wideSpans[from + 2]);
            T item = this.wide.get(i);
            if (!(width < admit)) {
                this.serial.add(item);
                continue;
            }
            int to = count * 4;
            if (to != from) {
                System.arraycopy(this.wideSpans, from, this.wideSpans, to, 4);
            }
            this.wide.set(count, item);
            this.wideWidths[count] = width;
            count++;
        }
        this.wide.size(count);
        if (count < MIN_WIDE) {
            this.serial.addAll(this.wide);
            this.wide.clear();
            return;
        }
        Arrays.sort(this.wideWidths, 0, count);
        double width = this.wideWidths[(count - 1) * 7 / 8];
        // Per axis, a span is interior to one of the two offsets everywhere once
        // the cell is four margins plus twice its width; in whole pairs of chunks,
        // so the shifted offset still falls on a chunk border. Two offsets even
        // under a three-offset grid: a wide member's tick is several of an
        // ordinary one's, and nine passes of a few villagers each wait on nine
        // busiest cells instead of four. At most the configured grid's
        // MAX_WIDE_REGIONS cells.
        int margin = this.grid.margin();
        // With k offsets a span is interior to one of them everywhere once the cell's
        // interior, less the span, is as long as the step between offsets: a cell of
        // (two margins + the width) * k / (k - 1), in whole steps of 16 blocks.
        int unit = 16 * offsets;
        double needed = (2.0 * margin + width) * offsets / (offsets - 1);
        double configured = this.grid.wideAdmit() + 2.0 * margin;
        int limit = unit * (int) Math.floor(configured * MAX_WIDE_REGIONS / unit);
        int blocks = needed >= limit ? limit : Math.min(limit, unit * (int) Math.ceil(needed / unit));
        blocks = Math.max(blocks, unit * (int) Math.ceil((this.grid.regionBlocks() + 32.0) / unit));
        if (this.wideGrid.regionBlocks() != blocks || this.wideGrid.margin() != margin
                || this.wideGrid.offsets() != offsets) {
            this.wideGrid = new Grid(blocks, margin, offsets);
        }
        for (int i = 0; i < count; i++) {
            int at = i * 4;
            T item = this.wide.get(i);
            long cellX = this.wideGrid.locate(this.wideSpans[at], this.wideSpans[at + 1]);
            long cellZ = this.wideGrid.locate(this.wideSpans[at + 2], this.wideSpans[at + 3]);
            if (cellX == Grid.NO_CELL || cellZ == Grid.NO_CELL) {
                this.serial.add(item);
                continue;
            }
            long key = ChunkPos.asLong((int) (cellX >> 2), (int) (cellZ >> 2));
            cellFor(this.wideGrid, WIDE_PASS, cellX, cellZ, key).items.add(item);
        }
        this.wide.clear();
    }

    /**
     * Files one member without placing it in a cell, for a caller that will
     * split the pile another way and place only what is left ({@link #all}).
     */
    public void file(T item) {
        this.all.add(item);
    }

    /** Files one member that must run on the level-owning thread whatever its position. */
    public void pin(T item) {
        this.all.add(item);
        this.serial.add(item);
    }

    /** Everything filed, in the order it arrived. */
    public List<T> all() {
        return this.all;
    }

    /** What must run on the level-owning thread, after every pass. */
    public List<T> serial() {
        return this.serial;
    }

    public List<Cell<T>> pass(int index) {
        return this.passes.get(index);
    }

    /** Sorts each pass and returns how many members ended up in parallel cells. */
    public int sort() {
        int parallel = 0;
        for (ObjectArrayList<Cell<T>> cells : this.passes) {
            // Key breaks every tie, so an in-place unstable sort produces the
            // same deterministic order without TimSort's per-pass work arrays.
            cells.unstableSort(this.longestFirst);
            for (Cell<T> cell : cells) {
                parallel += cell.items.size();
            }
        }
        return parallel;
    }

    /** The grid this tick's members are placed on. */
    public Grid grid() {
        return this.grid;
    }

    /**
     * How many cells each of {@code threads} has to claim in this grid's ordinary
     * passes, counting cells by their share of the work: a pass of {@code n}
     * members whose cells hold {@code s_i} has {@code n^2 / sum(s_i^2)} -- as many as
     * it holds when they are even, about one when a single cell holds most of it.
     * Averaged over the passes by their members, and smoothed over the ticks
     * measured, for {@link #crowding()}. The pool claims cells as threads come
     * free, so a thread that is slower -- a shared or an efficiency core -- takes
     * fewer of them; with a cell or two each it cannot, and the pass waits on
     * whichever large cell drew a slow one. Members stand in for work.
     */
    public double measureCrowding(int threads) {
        double weighted = 0.0;
        long members = 0;
        for (int pass = 0; pass < this.grid.passes(); pass++) {
            List<Cell<T>> cells = this.passes.get(pass);
            if (cells.isEmpty()) {
                continue;
            }
            long total = 0;
            double squares = 0.0;
            for (Cell<T> cell : cells) {
                int size = cell.items.size();
                total += size;
                squares += (double) size * size;
            }
            if (total == 0) {
                continue;
            }
            weighted += total * ((double) total * total / squares);
            members += total;
        }
        if (members == 0) {
            return this.crowding;
        }
        double perThread = weighted / members / Math.max(1, threads);
        this.crowding = this.crowding == 0.0 ? perThread : this.crowding + 0.1 * (perThread - this.crowding);
        return perThread;
    }

    public double crowding() {
        return this.crowding;
    }

    public boolean crowded() {
        return this.crowded;
    }

    public void crowded(boolean crowded) {
        this.crowded = crowded;
    }

    /** Counts a tick on the finer grid; true when it is time to measure the ordinary one again. */
    public boolean remeasure(int every) {
        if (++this.crowdedTicks < every) {
            return false;
        }
        this.crowdedTicks = 0;
        return true;
    }

    /** Moves a whole pass into the serial set, for when it is too small to be worth a barrier. */
    public void collapse(int pass) {
        List<Cell<T>> cells = this.passes.get(pass);
        for (Cell<T> cell : cells) {
            this.serial.addAll(cell.items);
            recycle(cell);
        }
        cells.clear();
    }

    /**
     * Drops every reference so a tick's dead work is not held until the next
     * one, and discards anything a pass parked but never got to apply -- which
     * only happens on the way out of a crashing tick, and must not be replayed
     * into the next one.
     */
    public void release() {
        for (List<Cell<T>> cells : this.passes) {
            for (Cell<T> cell : cells) {
                cell.items.clear();
                cell.deferred.clear();
            }
        }
        this.ordered.clear();
        this.serial.clear();
        this.all.clear();
        this.wide.clear();
    }

    /**
     * The cell of {@code grid} a member located at {@code cellX}, {@code cellZ}
     * ({@link Grid#locate}) belongs in, in that grid's passes from {@code firstPass}.
     */
    private Cell<T> cellFor(Grid grid, int firstPass, long cellX, long cellZ, long key) {
        int offsetX = (int) (cellX & 3);
        int offsetZ = (int) (cellZ & 3);
        int pass = firstPass + grid.pass(offsetX, offsetZ);
        Long2ObjectMap<Cell<T>> map = this.index.get(pass);
        Cell<T> cell = map.get(key);
        if (cell == null) {
            cell = this.spare.isEmpty() ? new Cell<>() : this.spare.remove(this.spare.size() - 1);
            cell.key = key;
            cell.minX = grid.interiorMin(offsetX, (int) (cellX >> 2));
            cell.maxX = grid.interiorMax(offsetX, (int) (cellX >> 2));
            cell.minZ = grid.interiorMin(offsetZ, (int) (cellZ >> 2));
            cell.maxZ = grid.interiorMax(offsetZ, (int) (cellZ >> 2));
            map.put(key, cell);
            this.passes.get(pass).add(cell);
        }
        return cell;
    }

    /**
     * Offsets per axis of the wide grid for a phase that runs its cells without
     * barriers ({@link ParallelPass}). Three: with no barrier a pass costs
     * nothing, and what bounds the phase is the longest chain of cells that must
     * follow one another, a cell from each pass -- nine cells of nine villagers
     * rather than four of thirty-six. Measured on a crowded level with a
     * villager to every 16 blocks, the entity phase was a tenth shorter than
     * with two.
     */
    public static volatile int orderedWideOffsets = Integer.getInteger("skein.wideOffsets", 3);

    /**
     * A partition's cells are run without barriers while they average at least
     * this long, and behind barriers again once they average less than
     * {@link #ORDER_BELOW_NANOS}; see {@link #worthOrdering}.
     */
    static final long ORDER_FROM_NANOS = 50_000L;
    static final long ORDER_BELOW_NANOS = 35_000L;

    /** What a cell of this partition has lately taken, smoothed over its runs; zero until one has run. */
    private long cellNanos;
    /** Which way {@link #worthOrdering} last answered. */
    private boolean ordering = true;

    /**
     * Whether this partition's cells are large enough to run without barriers
     * ({@link ParallelPass}).
     *
     * <p>Without barriers a runner is called as cells become ready, a cell or
     * two at a time, and each call is a wake-up made by a thread that had work
     * to do. For a cell of penned animals, a tenth of a millisecond or more,
     * that is nothing. For a cell of chunks random-ticking at the default speed,
     * a seventieth of one, it is more than the cell: run that way, a level of
     * hoppers and idle farmland ticked 11 and 22% slower than behind barriers,
     * where a pass wakes the pool once, and a quiet server used a tenth more
     * CPU. So a partition is ordered while its cells average
     * {@link #ORDER_FROM_NANOS} or more, by what they took the last few times
     * they ran either way, and the two lines are apart so that one near them
     * does not change every tick. Until its cells have run once, it is.
     */
    public boolean worthOrdering() {
        if (this.cellNanos != 0L
                && (this.ordering ? this.cellNanos < ORDER_BELOW_NANOS : this.cellNanos >= ORDER_FROM_NANOS)) {
            this.ordering = !this.ordering;
        }
        return this.ordering;
    }

    /** Notes what the cells that just ran took each ({@link Cell#nanos}), for {@link #worthOrdering}. */
    public void timed() {
        long total = 0L;
        int count = 0;
        for (ObjectArrayList<Cell<T>> pass : this.passes) {
            for (int i = 0; i < pass.size(); i++) {
                total += pass.get(i).nanos;
                count++;
            }
        }
        if (count == 0) {
            return;
        }
        long mean = Math.max(1L, total / count);
        this.cellNanos = this.cellNanos == 0L ? mean : this.cellNanos + ((mean - this.cellNanos) >> 2);
    }

    /** More cells than this are run pass by pass. */
    static final int MAX_ORDERED_CELLS = 16384;

    /** This partition's cell order, kept from tick to tick. */
    private final SkeinPool.Graph graph = new SkeinPool.Graph();

    public SkeinPool.Graph graph() {
        return this.graph;
    }

    /** The cells of every pass, in pass order, as {@link #order} last listed them. */
    private final ObjectArrayList<Cell<T>> ordered = new ObjectArrayList<>();

    public List<Cell<T>> ordered() {
        return this.ordered;
    }

    /**
     * Lists the cells pass by pass ({@link #ordered}) and fills {@code graph} with
     * which of them must wait for which, for running them without a barrier
     * between passes ({@link SkeinPool#invokeGraph}). Called after {@link #sort}.
     *
     * <p>A pass is safe to run at once because its cells' interiors are two
     * margins apart, so no member of one reaches what a member of another does.
     * The same test decides here, between cells of different passes: two whose
     * interiors are two margins apart along either axis cannot reach each other
     * and may overlap in time; two that are closer run in pass order, the later
     * one waiting for the earlier. So any two cells running at the same moment
     * are as far apart as two cells of one pass, and any two that could touch
     * run in the order the passes would have run them. What changes is only what
     * a cell waits for: the cells around it, not every cell of the level.
     *
     * <p>Two cells of one grid that are that close are neighbours on it, so they
     * are found by asking each earlier pass for the one or two cells per axis
     * beside this one, not by comparing every pair: a level of a thousand cells
     * would otherwise spend a millisecond a tick on it. Cells of the wide grid
     * are few and are compared with all the others.
     *
     * @return false, with nothing filled in, when there are more cells than
     *         {@link #MAX_ORDERED_CELLS}
     */
    public boolean order(SkeinPool.Graph graph) {
        ObjectArrayList<Cell<T>> cells = this.ordered;
        cells.clear();
        int count = 0;
        for (ObjectArrayList<Cell<T>> pass : this.passes) {
            count += pass.size();
        }
        if (count > MAX_ORDERED_CELLS) {
            return false;
        }
        graph.begin(count);
        for (ObjectArrayList<Cell<T>> pass : this.passes) {
            for (int i = 0; i < pass.size(); i++) {
                Cell<T> cell = pass.get(i);
                cell.index = cells.size();
                cells.add(cell);
            }
        }
        // Both grids share the margin; see fileWide.
        int apart = 2 * this.grid.margin();
        orderWithin(graph, this.grid, 0, apart);
        orderWithin(graph, this.wideGrid, WIDE_PASS, apart);
        // A wide cell against every ordinary one, which all come before it.
        int ordinary = firstWide();
        for (int w = ordinary; w < count; w++) {
            Cell<T> wide = cells.get(w);
            for (int o = 0; o < ordinary; o++) {
                Cell<T> other = cells.get(o);
                if (wide.minX - other.maxX < apart && other.minX - wide.maxX < apart
                        && wide.minZ - other.maxZ < apart && other.minZ - wide.maxZ < apart) {
                    graph.edge(o, w);
                }
            }
        }
        return true;
    }

    /** The index of the first cell of the wide grid's passes in {@link #ordered}, or its size if there is none. */
    private int firstWide() {
        int cells = 0;
        for (int pass = 0; pass < WIDE_PASS; pass++) {
            cells += this.passes.get(pass).size();
        }
        return cells;
    }

    /**
     * The edges between cells of one grid: each cell against the cells beside
     * it in every earlier pass. Along an axis, a cell of an earlier pass can be
     * within two margins of this one only in the same place (the same offset)
     * or one step to the side its offset lies on; anything further is at least
     * a step and two margins away.
     */
    private void orderWithin(SkeinPool.Graph graph, Grid grid, int firstPass, int apart) {
        int offsets = grid.offsets();
        for (int pass = 1; pass < grid.passes(); pass++) {
            ObjectArrayList<Cell<T>> cells = this.passes.get(firstPass + pass);
            if (cells.isEmpty()) {
                continue;
            }
            int offsetX = pass % offsets;
            int offsetZ = pass / offsets;
            for (int earlier = 0; earlier < pass; earlier++) {
                Long2ObjectMap<Cell<T>> map = this.index.get(firstPass + earlier);
                if (map.isEmpty()) {
                    continue;
                }
                // -1, 0 or 1: which side of this cell the earlier pass's second candidate is on.
                int sideX = Integer.signum(offsetX - earlier % offsets);
                int sideZ = Integer.signum(offsetZ - earlier / offsets);
                for (int i = 0; i < cells.size(); i++) {
                    Cell<T> cell = cells.get(i);
                    int x = (int) cell.key;
                    int z = (int) (cell.key >> 32);
                    for (int dx = 0; dx <= (sideX == 0 ? 0 : 1); dx++) {
                        for (int dz = 0; dz <= (sideZ == 0 ? 0 : 1); dz++) {
                            Cell<T> other = map.get(ChunkPos.asLong(x + dx * sideX, z + dz * sideZ));
                            if (other != null
                                    && cell.minX - other.maxX < apart && other.minX - cell.maxX < apart
                                    && cell.minZ - other.maxZ < apart && other.minZ - cell.maxZ < apart) {
                                graph.edge(other.index, cell.index);
                            }
                        }
                    }
                }
            }
        }
    }

    private void recycle(Cell<T> cell) {
        cell.items.clear();
        this.spare.add(cell);
    }
}
