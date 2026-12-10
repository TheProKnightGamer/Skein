package com.theproknightgamer.skein.core;

/**
 * The offset grids everything parallel in Skein is split by.
 *
 * <p>Lay one square grid over the world and the safe interior of a cell -- the
 * part at least {@code margin} from every edge -- is only {@code (R - 2m)^2} out
 * of {@code R^2}. At the defaults that is a quarter of the area, so three
 * quarters of whatever is being split falls out of the parallel set.
 *
 * <p>Lay four, offset from each other by half a cell in x, in z, and in both,
 * and every position is interior to exactly one of them. Ticking each grid's
 * share as its own pass, with a barrier between, covers everything.
 *
 * <p>That "exactly one" needs a cell at least four margins across, and a little
 * more than that for a span: per axis, a span is interior to the unshifted grid
 * over half the cell and to the shifted one over the other half only if the two
 * halves meet, and every block of the span's own width pushes them apart.
 * {@link com.theproknightgamer.skein.SkeinConfig#resolveRegionChunks} enforces it.
 *
 * <p>Everything is tested as a span rather than a point, because not everything
 * being split is one. An entity is a point; a chunk being random-ticked is a
 * 16-block span, and has to be interior along its whole width or a block edited
 * at its border reaches into the next cell.
 *
 * <h2>Three offsets</h2>
 *
 * <p>The same holds with three offsets per axis, a third of a cell apart, and
 * nine passes: a cell's interior then only has to cover a third of it, so a
 * cell three margins across is enough for a point, and its interior -- what one
 * cell of one pass holds -- is a margin square instead of two margins square. Two
 * cells of one pass are still neighbours on one offset's grid, their interiors
 * still two margins apart, so nothing in one reaches the other: the guarantee is
 * the margin's, and the cell size only decides how much of the plane each pass
 * covers. What it buys is a quarter of the work per cell, for a level whose
 * busiest cell is longer than its pass would take spread over the pool; see
 * {@link #fine}.
 */
public final class Grid {

    /** No offset can contain the span. Valid packed cell indices never use this value. */
    static final long NO_CELL = Long.MIN_VALUE;

    private final int regionBlocks;
    private final int margin;
    /** Offsets per axis, two or three, and the distance between neighbouring ones. */
    private final int offsets;
    private final int step;
    /**
     * The widest footprint the wide grid admits: what the configured two-offset
     * grid could hold somewhere, for a finer grid made from it too.
     */
    private final double wideAdmit;

    public Grid(int regionBlocks, int margin) {
        this(regionBlocks, margin, 2, regionBlocks - 2.0 * margin);
    }

    public Grid(int regionBlocks, int margin, int offsets) {
        this(regionBlocks, margin, offsets, regionBlocks - 2.0 * margin);
    }

    private Grid(int regionBlocks, int margin, int offsets, double wideAdmit) {
        if (offsets < 2 || offsets > 3) {
            throw new IllegalArgumentException("offsets " + offsets);
        }
        this.regionBlocks = regionBlocks;
        this.margin = margin;
        this.offsets = offsets;
        this.step = regionBlocks / offsets;
        this.wideAdmit = wideAdmit;
    }

    /**
     * The three-offset grid for a level too busy for this one, or null when it
     * would not be finer: cells three margins across, in whole multiples of 48
     * blocks so every offset falls on a chunk border, admitting to the wide grid
     * what this grid would.
     */
    public static Grid fine(Grid base) {
        if (base.offsets != 2) {
            return null;
        }
        int blocks = 48 * (int) Math.ceil(3.0 * base.margin / 48.0);
        if (blocks >= base.regionBlocks) {
            return null;
        }
        return new Grid(blocks, base.margin, 3, base.wideAdmit);
    }

    public int regionBlocks() {
        return this.regionBlocks;
    }

    public int margin() {
        return this.margin;
    }

    public int offsets() {
        return this.offsets;
    }

    /** Passes this grid splits a pile into: one per pair of offsets. */
    public int passes() {
        return this.offsets * this.offsets;
    }

    double wideAdmit() {
        return this.wideAdmit;
    }

    /**
     * Which of the offsets along one axis the span {@code [min, max]} sits safely
     * inside, or -1 if none.
     */
    public int axis(double min, double max) {
        long location = locate(min, max);
        return location == NO_CELL ? -1 : (int) (location & 3);
    }

    /** Cell index in the high bits and offset in the low two, computed together; the first offset that holds it. */
    long locate(double min, double max) {
        for (int offset = 0; offset < this.offsets; offset++) {
            double shift = offset * this.step;
            double shifted = min - shift;
            double cell = Math.floor(shifted / this.regionBlocks);
            double start = cell * this.regionBlocks;
            if (shifted - start >= this.margin && start + this.regionBlocks - (max - shift) >= this.margin) {
                return (long) (int) cell << 2 | offset;
            }
        }
        return NO_CELL;
    }

    /**
     * Where the interior of a cell begins along one axis: the least a span filed
     * in cell {@code cell} of offset {@code offset} can start at.
     */
    public int interiorMin(int offset, int cell) {
        return offset * this.step + cell * this.regionBlocks + this.margin;
    }

    /** Where that interior ends: the most such a span can reach. */
    public int interiorMax(int offset, int cell) {
        return offset * this.step + (cell + 1) * this.regionBlocks - this.margin;
    }

    /** The cell index along one axis, for a span already known to be interior. */
    public int cell(double min, int axis) {
        return (int) Math.floor((min - axis * this.step) / this.regionBlocks);
    }

    /** The pass a span belongs to, from its two axis results. */
    public int pass(int axisX, int axisZ) {
        return axisX + axisZ * this.offsets;
    }
}
