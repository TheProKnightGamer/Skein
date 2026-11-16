package com.theproknightgamer.skein.core;

import net.minecraft.world.entity.Entity;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;

/** Deterministic reference checks plus opt-in, warmed scheduling microbenchmarks. */
public final class CoreVerification {
    private static volatile long sink;
    private static final java.util.function.ToDoubleFunction<Entity> REACH = e -> e.reach;

    public static void main(String[] args) throws Exception {
        if (args.length != 0 && args[0].equals("--benchmark")) {
            benchmark();
            return;
        }
        entityLevels();
        spatialBounds();
        pointGrid();
        clusterPartition();
        clusterPartitionLinks();
        gridPartition();
        widePartition();
        pool();
        graphPool();
        orderedPartition();
        System.out.println("Core verification passed: entity precedence, point queries, component ordering, grid safety, wide members, nested barriers, ordered cells.");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static List<Entity> entities(Random random, int count, double spread, boolean positive) {
        List<Entity> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            double reach = positive || random.nextInt(10) == 0 ? 1 + random.nextInt(6) : 0;
            result.add(new Entity((random.nextDouble() - .5) * spread,
                    (random.nextDouble() - .5) * spread, (random.nextDouble() - .5) * spread, reach));
        }
        return result;
    }

    private static boolean near(Entity a, Entity b, double reach) {
        return Math.abs(a.getX() - b.getX()) <= reach && Math.abs(a.getY() - b.getY()) <= reach
                && Math.abs(a.getZ() - b.getZ()) <= reach;
    }

    private static void entityLevels() {
        Random random = new Random(71432);
        EntityLevels actual = new EntityLevels();
        for (int trial = 0; trial < 1500; trial++) {
            List<Entity> items = entities(random, random.nextInt(180), trial % 2 == 0 ? 10 : 100, trial % 3 == 0);
            verifyLevels(actual, items);
        }
        verifyLevels(actual, List.of(new Entity(-6, 0, 0, 6), new Entity(0, 0, 0, 0),
                new Entity(6, 0, 0, 6), new Entity(0, 6, 0, 0)));
        verifyLevels(actual, java.util.Collections.nCopies(10000, new Entity(0, 0, 0, 0)));
        verifyLevels(actual, List.of());
        List<Entity> chain = new ArrayList<>();
        for (int i = 0; i < 100; i++) chain.add(new Entity(i, 0, 0, i < 5 ? 1 : 0));
        int fullCount = actual.build(chain, REACH);
        check(fullCount > 1, "limit fixture needs several levels");
        for (int limit = 0; limit <= fullCount + 1; limit++) {
            int count = actual.build(chain, REACH, limit);
            check(count == (limit < fullCount ? -1 : fullCount), "caller level limit mismatch");
        }
        verifyLevels(actual, entities(random, 300, 100, false));
        // Exercise both sides of the influence-index cutoff, including changes
        // of strategy and table size on the same reusable instance.
        for (int percent : new int[] { 0, 1, 10, 24, 25, 26, 50, 100 }) {
            for (int trial = 0; trial < 60; trial++) {
                List<Entity> items = new ArrayList<>();
                for (int i = 0; i < 160; i++) {
                    double reach = random.nextInt(100) < percent ? .125 * (1 + random.nextInt(40)) : 0;
                    items.add(new Entity(random.nextDouble() * 48 - 24, random.nextDouble() * 48 - 24,
                            random.nextDouble() * 48 - 24, reach));
                }
                verifyLevels(actual, items);
            }
        }
        for (double reach : new double[] { .125, 1, 2, 6 }) {
            for (double origin : new double[] { -30_000_000, -12, 0, 12, 30_000_000 }) {
                double at = origin + reach;
                for (double point : new double[] { Math.nextDown(origin), origin, Math.nextUp(origin) }) {
                    for (boolean reverse : new boolean[] { false, true }) {
                        List<Entity> edge = new ArrayList<>();
                        Entity positive = new Entity(at, at, at, reach);
                        Entity zero = new Entity(point, point, point, 0);
                        edge.add(reverse ? zero : positive);
                        edge.add(reverse ? positive : zero);
                        verifyLevels(actual, edge); // ordinary index
                        for (int i = 0; i < 30; i++) edge.add(new Entity(origin + 100 + i * 20, 0, 0, 0));
                        verifyLevels(actual, edge); // influence index
                    }
                }
            }
        }
        verifyLevels(actual, List.of(new Entity(-Math.ulp(1.0) / 2, 0, 0, 0), new Entity(1, 0, 0, 1)));
        // Tiny radii at large world coordinates saturate integer bucket keys;
        // inclusive loops must terminate even when a bound is Integer.MAX_VALUE.
        verifyLevels(actual, List.of(new Entity(30_000_000, 0, 0, .001), new Entity(30_000_000, 0, 0, 0)));
    }

    private static void verifyLevels(EntityLevels actual, List<Entity> items) {
        int[] expected = new int[items.size()];
        int highest = -1;
        for (int i = 0; i < items.size(); i++) {
            for (int j = 0; j < i; j++) {
                double reach = Math.max(items.get(i).reach, items.get(j).reach);
                if (reach > 0 && near(items.get(i), items.get(j), reach)) {
                    expected[i] = Math.max(expected[i], expected[j] + 1);
                }
            }
            highest = Math.max(highest, expected[i]);
        }
        int count = actual.build(items, e -> e.reach);
        boolean decline = items.isEmpty() || highest + 1 > Math.max(4, items.size() / 4);
        check((count < 0) == decline, "graph fallback differs from reference");
        if (decline) return;
        check(count == highest + 1, "wrong level count");
        boolean[] seen = new boolean[items.size()];
        for (int l = 0; l < count; l++) {
            int previous = -1;
            for (int j = actual.levelStart()[l]; j < actual.levelStart()[l + 1]; j++) {
                int item = actual.order()[j];
                check(!seen[item] && item > previous && expected[item] == l, "precedence/order mismatch");
                seen[item] = true;
                previous = item;
            }
        }
        for (boolean present : seen) check(present, "entity missing");
    }

    private static void pointGrid() {
        Random random = new Random(98231);
        PointGrid grid = new PointGrid();
        for (int trial = 0; trial < 200; trial++) {
            List<Entity> points = entities(random, random.nextInt(250), 80, false);
            double reach = trial % 2 == 0 ? 6 : .25;
            grid.build(points, reach);
            for (Entity query : entities(random, 100, 80, false)) {
                boolean expected = points.stream().anyMatch(p -> near(p, query, reach));
                check(grid.anyWithin(query.getX(), query.getY(), query.getZ(), reach) == expected, "point query mismatch");
            }
        }
        grid.build(List.of(new Entity(-6, 0, 6, 0)), 6);
        check(grid.anyWithin(0, 0, 0, 6), "inclusive point boundary");
        grid.build(List.of(), 6);
        check(grid.isEmpty() && !grid.anyWithin(0, 0, 0, 6), "stale point after clear");
        for (int count : new int[] { 1, 8, 9, 4000, 3, 32, 0, 9 }) {
            List<Entity> points = entities(random, count, 80, false);
            grid.build(points, 2);
            for (Entity query : entities(random, 100, 80, false)) {
                for (double reach : new double[] { 0, 1, 2, 4 }) {
                    boolean expected = points.stream().anyMatch(p -> near(p, query, reach));
                    check(grid.anyWithin(query.getX(), query.getY(), query.getZ(), reach) == expected,
                            "point-grid strategy/size transition mismatch");
                }
            }
        }
        for (double point : new double[] { -Math.ulp(1.0) / 2, 0, Math.nextUp(0.0) }) {
            List<Entity> points = new ArrayList<>();
            points.add(new Entity(point, 0, 0, 0));
            for (int i = 0; i < 10; i++) points.add(new Entity(100 + i, 0, 0, 0));
            grid.build(points, 1);
            check(grid.anyWithin(1, 0, 0, 1), "rounded distance boundary lost");
        }
        // Filtered queries, including ones far wider than the buckets were
        // built for: the exact projectile test pads its reach by the widest
        // outsider hitbox, which can be many buckets across.
        for (int trial = 0; trial < 120; trial++) {
            List<Entity> points = entities(random, random.nextInt(300), 80, false);
            grid.build(points, trial % 3 == 0 ? .5 : 4);
            int modulus = 1 + random.nextInt(4);
            for (Entity query : entities(random, 60, 80, false)) {
                for (double reach : new double[] { 0, 3, 17, 90 }) {
                    boolean expected = false;
                    for (int j = 0; j < points.size(); j++) {
                        expected |= j % modulus == 0 && near(points.get(j), query, reach);
                    }
                    boolean[] visited = new boolean[points.size()];
                    boolean actual = grid.anyWithin(query.getX(), query.getY(), query.getZ(), reach, j -> {
                        visited[j] = true;
                        return j % modulus == 0;
                    });
                    check(actual == expected, "filtered point query mismatch");
                    for (int j = 0; j < points.size(); j++) {
                        check(!visited[j] || near(points.get(j), query, reach),
                                "filtered point query tested a point out of reach");
                    }
                }
            }
        }
        grid.build(entities(random, 50, 80, false), .001);
        check(grid.anyWithin(0, 0, 0, 1.0e9, j -> true), "saturated bucket range must fall back to a scan");
    }

    private static void spatialBounds() {
        Random random = new Random(6187);
        for (int trial = 0; trial < 50000; trial++) {
            double coordinate = (random.nextDouble() - .5) * 60_000_000;
            double reach = Math.scalb(1 + random.nextDouble(), random.nextInt(18) - 12);
            double bucket = 2 * reach;
            double point = coordinate + (random.nextBoolean() ? reach : -reach);
            point = switch (trial % 3) {
                case 0 -> Math.nextDown(point);
                case 1 -> Math.nextUp(point);
                default -> point;
            };
            if (Math.abs(point - coordinate) <= reach) {
                int cell = SpatialBounds.floor(point / bucket);
                check(cell >= SpatialBounds.lower(coordinate, reach, bucket)
                                && cell <= SpatialBounds.upper(coordinate, reach, bucket),
                        "rounded distance escaped conservative bucket bounds");
            }
        }
    }

    private static void clusterPartition() {
        Random random = new Random(9182);
        ClusterPartition<Integer> partition = new ClusterPartition<>();
        for (int trial = 0; trial < 400; trial++) {
            int count = random.nextInt(200), link = 1 + random.nextInt(100);
            int[] x = new int[count], z = new int[count];
            int[] parent = new int[count];
            partition.begin(link);
            for (int i = 0; i < count; i++) {
                x[i] = random.nextInt(2000) - 1000;
                z[i] = random.nextInt(2000) - 1000;
                parent[i] = i;
                partition.add(i, x[i], z[i]);
            }
            // Independent, quadratic bucket-box connectivity reference.
            int[] minX = x.clone(), maxX = x.clone(), minZ = z.clone(), maxZ = z.clone();
            for (int i = 0; i < count; i++) {
                for (int j = 0; j < count; j++) {
                    if (sameBucket(x, z, link, i, j)) {
                        minX[i] = Math.min(minX[i], x[j]); maxX[i] = Math.max(maxX[i], x[j]);
                        minZ[i] = Math.min(minZ[i], z[j]); maxZ[i] = Math.max(maxZ[i], z[j]);
                    }
                }
            }
            for (int i = 0; i < count; i++) {
                for (int j = 0; j < count; j++) {
                    if ((long) minX[j] - maxX[i] <= link && (long) minX[i] - maxX[j] <= link
                            && (long) minZ[j] - maxZ[i] <= link && (long) minZ[i] - maxZ[j] <= link) {
                        parent[root(parent, j)] = root(parent, i);
                    }
                }
            }
            partition.finish();
            int[] groupOf = new int[count];
            Arrays.fill(groupOf, -1);
            for (int g = 0; g < partition.groups().size(); g++) {
                int previous = -1;
                for (int item : partition.groups().get(g).items()) {
                    check(item > previous && groupOf[item] == -1, "component order/duplicate");
                    previous = item;
                    groupOf[item] = g;
                }
            }
            for (int i = 0; i < count; i++) {
                check(groupOf[i] >= 0, "missing scheduled item");
                for (int j = 0; j < count; j++) {
                    check((groupOf[i] == groupOf[j]) == (root(parent, i) == root(parent, j)), "component mismatch");
                }
            }
            partition.release();
        }
        partition.begin(1);
        partition.add(0, -30_000_000, -30_000_000);
        partition.add(1, 30_000_000, 30_000_000);
        partition.add(2, -30_000_000, -29_999_999);
        partition.finish();
        check(partition.groups().size() == 2, "world-border bucket coordinates aliased");
        check(partition.groups().get(0).items().equals(List.of(0, 2)), "world-border ordering");
        partition.release();
        partition.begin(1);
        for (int x : new int[] { 0, 1 << 21, Integer.MIN_VALUE, Integer.MAX_VALUE }) {
            partition.add(x, x, 0);
        }
        partition.finish();
        check(partition.groups().size() == 4, "truncated keys or overflowing neighbour gaps merged distant buckets");
        partition.release();
    }

    /**
     * Work filed with links of its own: joined at the mean of the two, never
     * further apart than a pair that could reach each other, and in the same
     * components as a quadratic reference over the same bucket boxes.
     */
    private static void clusterPartitionLinks() {
        Random random = new Random(4417);
        ClusterPartition<Integer> partition = new ClusterPartition<>();
        for (int trial = 0; trial < 400; trial++) {
            int count = random.nextInt(160), link = 2 + random.nextInt(100);
            int[] x = new int[count], z = new int[count], span = new int[count];
            int[] parent = new int[count];
            partition.begin(link);
            for (int i = 0; i < count; i++) {
                x[i] = random.nextInt(800) - 400;
                z[i] = random.nextInt(800) - 400;
                span[i] = random.nextInt(link + 1);
                parent[i] = i;
                partition.addLinking(i, x[i], z[i], span[i]);
            }
            int[] minX = x.clone(), maxX = x.clone(), minZ = z.clone(), maxZ = z.clone();
            int[] widest = span.clone();
            for (int i = 0; i < count; i++) {
                for (int j = 0; j < count; j++) {
                    if (sameBucket(x, z, link, i, j)) {
                        minX[i] = Math.min(minX[i], x[j]); maxX[i] = Math.max(maxX[i], x[j]);
                        minZ[i] = Math.min(minZ[i], z[j]); maxZ[i] = Math.max(maxZ[i], z[j]);
                        widest[i] = Math.max(widest[i], span[j]);
                    }
                }
            }
            for (int i = 0; i < count; i++) {
                for (int j = 0; j < count; j++) {
                    long joined = (long) widest[i] + widest[j];
                    if (2L * Math.max(0, Math.max(minX[j] - maxX[i], minX[i] - maxX[j])) <= joined
                            && 2L * Math.max(0, Math.max(minZ[j] - maxZ[i], minZ[i] - maxZ[j])) <= joined) {
                        parent[root(parent, j)] = root(parent, i);
                    }
                }
            }
            partition.finish();
            int[] groupOf = new int[count];
            Arrays.fill(groupOf, -1);
            for (int g = 0; g < partition.groups().size(); g++) {
                int previous = -1;
                ClusterPartition.Group<Integer> group = partition.groups().get(g);
                for (int k = 0; k < group.items().size(); k++) {
                    int item = group.items().get(k);
                    check(item > previous && groupOf[item] == -1, "linked component order/duplicate");
                    check(group.ranks().getInt(k) == item, "rank is not the filing order");
                    previous = item;
                    groupOf[item] = g;
                }
            }
            for (int i = 0; i < count; i++) {
                check(groupOf[i] >= 0, "missing linked item");
                for (int j = 0; j < count; j++) {
                    check((groupOf[i] == groupOf[j]) == (root(parent, i) == root(parent, j)), "linked component mismatch");
                    long reach = (long) span[i] + span[j];
                    if (2L * Math.abs(x[i] - x[j]) <= reach && 2L * Math.abs(z[i] - z[j]) <= reach) {
                        check(groupOf[i] == groupOf[j], "a pair within its own link was split");
                    }
                }
            }
            partition.release();
        }
        // A long reach is filed as points that far out, joined to the work.
        partition.begin(80);
        partition.add(0, 0, 0);
        partition.add(1, 120, 0);
        partition.finish();
        check(partition.groups().size() == 2, "work 120 apart joined at a link of 80");
        partition.release();
        partition.begin(80);
        partition.add(0, 0, 0, 42);
        partition.add(1, 120, 0);
        partition.add(2, 0, -300);
        partition.finish();
        check(partition.groups().size() == 2, "a 42-block reach did not join work 78 past it");
        check(partition.groups().get(0).items().equals(List.of(0, 1)), "reach joined the wrong work");
        partition.release();
    }

    private static boolean sameBucket(int[] x, int[] z, int link, int i, int j) {
        return Math.floorDiv(x[i], link) == Math.floorDiv(x[j], link)
                && Math.floorDiv(z[i], link) == Math.floorDiv(z[j], link);
    }

    private static int root(int[] parent, int node) {
        while (parent[node] != node) node = parent[node];
        return node;
    }

    private static void gridPartition() {
        Random random = new Random(7214);
        Partition<Integer> partition = new Partition<>();
        for (int trial = 0; trial < 100; trial++) {
            Grid grid = new Grid(128 + 32 * (trial % 5), 32);
            if (trial % 4 == 3) {
                // The three-offset grid made from it; see Grid.fine.
                grid = Grid.fine(grid);
            }
            partition.begin(grid);
            for (int i = 0; i < 1000; i++) {
                double x = random.nextDouble() * 60000 - 30000, z = random.nextDouble() * 60000 - 30000;
                double span = trial % 3 == 0 ? 16 : 0;
                partition.place(i, x, x + span, z, z + span);
                for (double min : new double[] { x, z }) {
                    int axis = grid.axis(min, min + span);
                    if (axis >= 0) {
                        double start = (double) grid.cell(min, axis) * grid.regionBlocks()
                                + axis * (grid.regionBlocks() / grid.offsets());
                        check(min - start >= 32 && start + grid.regionBlocks() - min - span >= 32, "unsafe grid interior");
                    }
                }
            }
            partition.fileWide();
            int count = partition.sort() + partition.serial().size();
            check(count == 1000 && partition.all().size() == 1000, "partition lost items");
            boolean[] seen = new boolean[1000];
            for (int pass = 0; pass < Partition.PASSES; pass++) {
                Partition.Cell<Integer> previous = null;
                for (Partition.Cell<Integer> cell : partition.pass(pass)) {
                    check(previous == null || previous.items().size() > cell.items().size()
                                    || previous.items().size() == cell.items().size() && previous.key < cell.key,
                            "cell sort order changed");
                    previous = cell;
                    int lastItem = -1;
                    for (int item : cell.items()) {
                        check(!seen[item] && item > lastItem, "cell duplicated or reordered an item");
                        seen[item] = true;
                        lastItem = item;
                    }
                }
            }
            partition.collapse(0);
            partition.release();
            check(partition.all().isEmpty(), "partition retained items");
        }
        for (int offsets = 2; offsets <= 3; offsets++) {
            for (int width : offsets == 2 ? new int[] { 64, 80, 127, 128, 160, 384 } : new int[] { 96, 144, 192, 384 }) {
                for (int margin : new int[] { 0, 1, 16, 32 }) {
                    Grid grid = new Grid(width, margin, offsets);
                    int step = width / offsets;
                    for (int cell = -3; cell <= 3; cell++) {
                        for (int offset : new int[] { 0, margin, step, 2 * step, width - margin }) {
                            double edge = cell * width + offset;
                            for (double min : new double[] { Math.nextDown(edge), edge, Math.nextUp(edge) }) {
                                for (double span : new double[] { 0, 1, 16, 65 }) {
                                    int expected = -1;
                                    for (int axis = 0; axis < offsets; axis++) {
                                        double shifted = min - axis * step;
                                        double start = Math.floor(shifted / width) * width;
                                        if (shifted - start >= margin
                                                && start + width - (min + span - axis * step) >= margin) {
                                            expected = axis;
                                            break;
                                        }
                                    }
                                    check(grid.axis(min, min + span) == expected, "grid boundary assignment changed");
                                    long packed = grid.locate(min, min + span);
                                    if (expected < 0) check(packed == Grid.NO_CELL, "invalid span accepted");
                                    else check((packed >> 2) == grid.cell(min, expected), "packed cell mismatch");
                                }
                            }
                        }
                    }
                }
            }
        }
        // Three offsets a margin's third apart cover every point three margins across.
        Grid fine = Grid.fine(new Grid(128, 32));
        check(fine != null && fine.regionBlocks() == 96 && fine.passes() == 9, "fine grid size changed");
        for (int i = 0; i < 100000; i++) {
            double x = random.nextDouble() * 60000 - 30000;
            check(fine.axis(x, x) >= 0, "fine grid left a point uncovered");
        }
        // Cells per thread: four members at the middle of each of 400 cells of one pass
        // are 400 even cells, 50 for each of eight threads; a pile of 1000 in one cell
        // with ten strays is about one cell for the whole pool.
        Partition<Integer> spread = new Partition<>();
        spread.begin(new Grid(128, 32));
        for (int i = 0; i < 1600; i++) {
            double x = (i / 4 % 20) * 128 + 64, z = (i / 80) * 128 + 64;
            spread.place(i, x, x, z, z);
        }
        spread.fileWide();
        spread.sort();
        check(Math.abs(spread.measureCrowding(8) - 50.0) < 1e-9, "even cells per thread changed");
        spread.release();
        spread.begin(new Grid(128, 32));
        for (int i = 0; i < 1010; i++) {
            double x = i < 1000 ? 64 : (i - 999) * 128 + 64;
            spread.place(i, x, x, 64, 64);
        }
        spread.fileWide();
        spread.sort();
        double piled = spread.measureCrowding(8);
        check(piled > 0.125 && piled < 0.13, "piled cells per thread changed");
        spread.release();
    }

    /**
     * Members too wide for the grid go to the wide grid's passes: no two of one
     * pass's cells may reach each other, nothing is lost or doubled, a village of
     * follow-range-48 mobs all finds cells, and a few huge outliers do not
     * coarsen the wide grid for everyone else.
     */
    private static void widePartition() {
        Random random = new Random(9113);
        Partition<Integer> partition = new Partition<>();
        for (int trial = 0; trial < 120; trial++) {
            int margin = 32;
            Grid grid = new Grid(128 + 32 * (trial % 3), margin);
            if (trial >= 60) {
                // The same checks on the three-offset grid and its wide grid.
                grid = Grid.fine(grid);
            }
            partition.begin(grid);
            int count = 600;
            double[][] spans = new double[count][];
            for (int i = 0; i < count; i++) {
                double x = random.nextDouble() * 1500 - 750, z = random.nextDouble() * 1500 - 750;
                int kind = random.nextInt(10);
                double reach = kind < 5 ? 0 : kind < 9 ? 16 : random.nextDouble() * 160;
                spans[i] = new double[] { x - reach, x + reach, z - reach, z + reach };
                partition.place(i, spans[i][0], spans[i][1], spans[i][2], spans[i][3]);
            }
            partition.fileWide();
            int parallel = partition.sort();
            check(parallel + partition.serial().size() == count && partition.all().size() == count,
                    "wide filing lost items");
            int[] cellOf = new int[count];
            int[] passOf = new int[count];
            java.util.Arrays.fill(cellOf, -1);
            int cellId = 0;
            for (int pass = 0; pass < Partition.PASSES; pass++) {
                for (Partition.Cell<Integer> cell : partition.pass(pass)) {
                    for (int item : cell.items()) {
                        check(cellOf[item] < 0, "item filed twice");
                        cellOf[item] = cellId;
                        passOf[item] = pass;
                    }
                    cellId++;
                }
            }
            for (int item : partition.serial()) {
                check(cellOf[item] < 0, "item both serial and in a cell");
            }
            for (int a = 0; a < count; a++) {
                if (cellOf[a] < 0) continue;
                for (int b = a + 1; b < count; b++) {
                    if (cellOf[b] < 0 || passOf[b] != passOf[a] || cellOf[b] == cellOf[a]) continue;
                    // Each reaches its span plus the margin; across cells of one pass these never meet.
                    boolean overlap = spans[a][0] - margin < spans[b][1] + margin && spans[b][0] - margin < spans[a][1] + margin
                            && spans[a][2] - margin < spans[b][3] + margin && spans[b][2] - margin < spans[a][3] + margin;
                    check(!overlap, "two cells of one pass reach each other");
                }
            }
            partition.release();
        }

        // A village: every follow-range-48 mob finds a cell, in the ordinary or the wide grid.
        Grid grid = new Grid(128, 32);
        partition.begin(grid);
        for (int i = 0; i < 300; i++) {
            double x = random.nextDouble() * 384, z = random.nextDouble() * 384;
            double reach = i % 10 == 0 ? 16 : 0;
            partition.place(i, x - reach, x + reach, z - reach, z + reach);
        }
        partition.fileWide();
        partition.sort();
        check(partition.serial().isEmpty(), "a village member was left serial");
        int wideMembers = 0;
        for (int pass = Partition.WIDE_PASS; pass < Partition.PASSES; pass++) {
            for (Partition.Cell<Integer> cell : partition.pass(pass)) wideMembers += cell.items().size();
        }
        check(wideMembers > 0 && wideMembers < 30, "wide grid took the wrong members");
        partition.release();

        // Two huge outliers among forty villagers leave the wide grid sized for villagers.
        partition.begin(grid);
        for (int i = 0; i < 42; i++) {
            double x = random.nextDouble() * 1024, z = random.nextDouble() * 1024;
            double reach = i < 2 ? 400 : 16;
            partition.place(i, x - reach, x + reach, z - reach, z + reach);
        }
        partition.fileWide();
        partition.sort();
        for (int item : partition.serial()) {
            check(item < 2, "a villager went serial beside huge outliers");
        }
        partition.release();

        // Only footprints the ordinary grid could hold somewhere are admitted: a ghast's
        // (width 136) or a width of exactly a cell less two margins stays serial. The
        // three-offset grid made from it admits the same.
        for (Grid admitting : new Grid[] { grid, Grid.fine(grid) }) {
            partition.begin(admitting);
            for (int i = 0; i < 40; i++) {
                double x = 100.0 * i, z = 300 + 7.0 * i;
                double reach = i < 10 ? 68 : i < 20 ? 32 : 16;
                partition.place(i, x - reach, x + reach, z - reach, z + reach);
            }
            partition.fileWide();
            partition.sort();
            java.util.Set<Integer> serialSet = new java.util.HashSet<>(partition.serial());
            for (int i = 0; i < 20; i++) {
                check(serialSet.contains(i), "an over-wide member left the level thread: " + i);
            }
            for (int i = 20; i < 40; i++) {
                check(!serialSet.contains(i), "a villager-width member stayed serial: " + i);
            }
            partition.release();
        }

        // Fewer wide members than the minimum run serially, as before.
        partition.begin(grid);
        for (int i = 0; i < Partition.MIN_WIDE - 1; i++) {
            partition.place(i, 40.0 * i - 16, 40.0 * i + 16, 70 - 16, 70 + 16);
        }
        partition.fileWide();
        check(partition.sort() + partition.serial().size() == Partition.MIN_WIDE - 1, "small wide set lost items");
        partition.release();
    }

    private static void pool() throws Exception {
        for (int workers : new int[] { 0, 1, 4 }) {
            SkeinPool pool = new SkeinPool(workers);
            try {
                for (int round = 0; round < 100; round++) {
                    AtomicIntegerArray counts = new AtomicIntegerArray(512);
                    List<Runnable> outer = new ArrayList<>();
                    for (int i = 0; i < 8; i++) {
                        int from = i * 64;
                        outer.add(() -> {
                            List<Runnable> inner = new ArrayList<>();
                            for (int j = 0; j < 64; j++) {
                                int at = from + j;
                                inner.add(() -> counts.incrementAndGet(at));
                            }
                            pool.invokeAll(inner);
                            for (int j = 0; j < 64; j++) check(counts.get(from + j) == 1, "nested barrier returned early");
                        });
                    }
                    pool.invokeAll(outer);
                    for (int i = 0; i < 512; i++) check(counts.get(i) == 1, "task skipped or duplicated");
                }
                CountDownLatch done = new CountDownLatch(3);
                for (int i = 0; i < 3; i++) {
                    Thread submitter = new Thread(() -> {
                        try {
                            for (int j = 0; j < 50; j++) pool.invokeAll(List.of(() -> {}, () -> {}));
                        } finally {
                            done.countDown();
                        }
                    });
                    submitter.setDaemon(true);
                    submitter.start();
                }
                check(done.await(10, TimeUnit.SECONDS), "concurrent submitters stalled");
                int[] published = new int[1024];
                pool.invokeAll(32, outer -> pool.invokeAll(32, inner -> published[outer * 32 + inner]++));
                for (int count : published) check(count == 1, "indexed tasks missing/duplicated/unpublished");
                pool.invokeAll(0, index -> { throw new AssertionError("empty batch ran"); });
                RuntimeException marker = new RuntimeException("expected task failure");
                AtomicIntegerArray completed = new AtomicIntegerArray(128);
                try {
                    pool.invokeAll(128, index -> {
                        if (index == 0) throw marker;
                        java.util.concurrent.locks.LockSupport.parkNanos(10_000);
                        completed.incrementAndGet(index);
                    });
                    throw new AssertionError("task failure was swallowed");
                } catch (RuntimeException error) {
                    check(error == marker, "task failure changed");
                }
                for (int i = 1; i < 128; i++) check(completed.get(i) == 1, "failure escaped before the barrier closed");
                AssertionError fatal = new AssertionError("expected fatal task failure");
                try {
                    pool.invokeAll(4, index -> { if (index == 0) throw fatal; });
                    throw new AssertionError("fatal task failure was swallowed");
                } catch (AssertionError error) {
                    check(error == fatal, "fatal task failure changed");
                }
                // A helper can discover another batch's failure. It must be
                // delivered to that batch's caller, after its own barrier.
                pool.invokeAll(8, outer -> {
                    try {
                        pool.invokeAll(32, inner -> { if (inner == 5) throw marker; });
                        throw new AssertionError("nested failure swallowed");
                    } catch (RuntimeException error) {
                        check(error == marker, "nested failure routed incorrectly");
                    }
                });
            } finally {
                pool.shutdown();
            }
        }
    }

    /** Runs {@code graph} and checks every task ran once, after everything it waits on. */
    private static void runGraph(SkeinPool pool, SkeinPool.Graph graph, int count, int[][] before, Random random) {
        AtomicIntegerArray ran = new AtomicIntegerArray(count);
        AtomicIntegerArray done = new AtomicIntegerArray(count);
        int[] spin = new int[count];
        for (int i = 0; i < count; i++) spin[i] = random.nextInt(4) == 0 ? random.nextInt(2000) : 0;
        pool.invokeGraph(graph, index -> {
            for (int waited : before[index]) check(done.get(waited) == 1, "a task started before one it waits on finished");
            check(ran.incrementAndGet(index) == 1, "graph task ran twice");
            for (int i = 0; i < spin[index]; i++) Thread.onSpinWait();
            done.set(index, 1);
        });
        for (int i = 0; i < count; i++) check(ran.get(i) == 1 && done.get(i) == 1, "graph task skipped");
    }

    /** Fills {@code graph} with random edges of one of four shapes; returns each task's predecessors. */
    private static int[][] randomGraph(SkeinPool.Graph graph, int count, int shape, Random random) {
        List<List<Integer>> before = new ArrayList<>();
        graph.begin(count);
        for (int j = 0; j < count; j++) {
            List<Integer> mine = new ArrayList<>();
            for (int i = 0; i < j; i++) {
                boolean edge = switch (shape) {
                    case 0 -> false;                                  // nothing waits
                    case 1 -> i == j - 1;                             // a chain
                    case 2 -> j - i <= 12 && random.nextInt(4) == 0;  // neighbours, as cells have
                    default -> random.nextInt(3) == 0;                // dense
                };
                if (edge) {
                    graph.edge(i, j);
                    mine.add(i);
                }
            }
            before.add(mine);
        }
        int[][] result = new int[count][];
        for (int j = 0; j < count; j++) result[j] = before.get(j).stream().mapToInt(Integer::intValue).toArray();
        return result;
    }

    private static void graphPool() throws Exception {
        Random random = new Random(40961);
        for (int workers : new int[] { 0, 1, 4, 8 }) {
            SkeinPool pool = new SkeinPool(workers);
            try {
                SkeinPool.Graph graph = new SkeinPool.Graph();
                // One graph object, refilled: sizes up and down, every shape.
                for (int round = 0; round < 400; round++) {
                    int count = round < 8 ? round : 1 + random.nextInt(round % 7 == 0 ? 300 : 70);
                    int[][] before = randomGraph(graph, count, round % 4, random);
                    runGraph(pool, graph, count, before, random);
                }
                // A graph inside a plain batch's tasks, and plain batches inside a graph's.
                pool.invokeAll(6, outer -> {
                    Random own = new Random(outer);
                    SkeinPool.Graph inner = new SkeinPool.Graph();
                    for (int round = 0; round < 20; round++) {
                        int count = 1 + own.nextInt(60);
                        runGraph(pool, inner, count, randomGraph(inner, count, 2, own), own);
                    }
                });
                int[][] before = randomGraph(graph, 64, 2, random);
                AtomicIntegerArray counts = new AtomicIntegerArray(64 * 16);
                pool.invokeGraph(graph, outer -> pool.invokeAll(16, inner -> counts.incrementAndGet(outer * 16 + inner)));
                for (int i = 0; i < counts.length(); i++) check(counts.get(i) == 1, "batch inside a graph task lost work");
                // Several levels' coordinators at once, each with its own graph.
                CountDownLatch finished = new CountDownLatch(3);
                java.util.concurrent.atomic.AtomicReference<Throwable> failed = new java.util.concurrent.atomic.AtomicReference<>();
                for (int t = 0; t < 3; t++) {
                    int seed = t;
                    Thread submitter = new Thread(() -> {
                        try {
                            Random own = new Random(seed);
                            SkeinPool.Graph mine = new SkeinPool.Graph();
                            for (int round = 0; round < 100; round++) {
                                int count = 1 + own.nextInt(80);
                                runGraph(pool, mine, count, randomGraph(mine, count, round % 4, own), own);
                            }
                        } catch (Throwable error) {
                            failed.set(error);
                        } finally {
                            finished.countDown();
                        }
                    });
                    submitter.setDaemon(true);
                    submitter.start();
                }
                check(finished.await(60, TimeUnit.SECONDS), "concurrent graphs stalled");
                check(failed.get() == null, "concurrent graph failed: " + failed.get());
                // A task that throws lets go of what waits on it, and the failure reaches the caller.
                RuntimeException marker = new RuntimeException("expected graph failure");
                before = randomGraph(graph, 100, 2, random);
                AtomicIntegerArray completed = new AtomicIntegerArray(100);
                try {
                    pool.invokeGraph(graph, index -> {
                        if (index == 3) throw marker;
                        completed.incrementAndGet(index);
                    });
                    throw new AssertionError("graph failure was swallowed");
                } catch (RuntimeException error) {
                    check(error == marker, "graph failure changed");
                }
                for (int i = 0; i < 100; i++) check(completed.get(i) == (i == 3 ? 0 : 1), "graph failure left a task unrun");
                graph.begin(0);
                pool.invokeGraph(graph, index -> { throw new AssertionError("empty graph ran"); });
                graph.begin(2);
                try {
                    graph.edge(1, 0);
                    throw new AssertionError("a backward edge was accepted");
                } catch (IllegalArgumentException expected) {
                    // Edges run from a lower index to a higher one.
                }
            } finally {
                pool.shutdown();
            }
        }
    }

    /**
     * {@link Partition#order}: every cell's members lie in the bounds it was given, any two cells
     * without an edge between them are too far apart for a member of one to reach what a member
     * of the other does, and run on the pool no two cells that could touch overlap in time.
     */
    private static void orderedPartition() {
        Random random = new Random(52021);
        Partition<Integer> partition = new Partition<>();
        SkeinPool pool = new SkeinPool(8);
        try {
            for (int trial = 0; trial < 120; trial++) {
                int margin = 32;
                Grid grid = new Grid(128 + 32 * (trial % 3), margin);
                if (trial % 2 == 1) {
                    grid = Grid.fine(grid);
                }
                partition.begin(grid);
                int count = 200 + random.nextInt(1200);
                double extent = trial % 5 == 0 ? 6000 : 300 + random.nextInt(900);
                double[][] spans = new double[count][];
                for (int i = 0; i < count; i++) {
                    double x = random.nextDouble() * extent - extent / 2 + (trial % 7 == 0 ? -40000 : 0);
                    double z = random.nextDouble() * extent - extent / 2 + (trial % 11 == 0 ? 25000 : 0);
                    int kind = random.nextInt(10);
                    double reach = kind < 6 ? 0 : kind < 9 ? 16 : random.nextDouble() * 60;
                    spans[i] = new double[] { x - reach, x + reach, z - reach, z + reach };
                    partition.place(i, spans[i][0], spans[i][1], spans[i][2], spans[i][3]);
                }
                // The wide grid on two offsets and on three.
                partition.fileWide(2 + trial / 2 % 2);
                int parallel = partition.sort();
                SkeinPool.Graph graph = partition.graph();
                if (!partition.order(graph)) {
                    check(trial % 5 == 0, "a small partition was not ordered");
                    partition.release();
                    continue;
                }
                List<Partition.Cell<Integer>> cells = partition.ordered();
                int n = cells.size();
                check(n == graph.count(), "ordered cells and graph disagree");
                // What each cell's members actually cover, and the pass it is in.
                double[][] box = new double[n][];
                int[] passOf = new int[n];
                int at = 0, members = 0;
                for (int pass = 0; pass < Partition.PASSES; pass++) {
                    for (Partition.Cell<Integer> cell : partition.pass(pass)) {
                        check(cells.get(at) == cell, "ordered cells are not in pass order");
                        double[] b = { Double.MAX_VALUE, -Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE };
                        for (int item : cell.items()) {
                            double[] span = spans[item];
                            check(span[0] >= cell.minX && span[1] <= cell.maxX && span[2] >= cell.minZ && span[3] <= cell.maxZ,
                                    "a member lies outside its cell's bounds");
                            b[0] = Math.min(b[0], span[0]);
                            b[1] = Math.max(b[1], span[1]);
                            b[2] = Math.min(b[2], span[2]);
                            b[3] = Math.max(b[3], span[3]);
                            members++;
                        }
                        box[at] = b;
                        passOf[at] = pass;
                        at++;
                    }
                }
                check(at == n && members == parallel, "ordered cells lost members");
                boolean[][] edge = new boolean[n][n];
                for (int e = 0; e < graph.edges(); e++) {
                    check(passOf[graph.edgeFrom(e)] < passOf[graph.edgeTo(e)], "an edge does not run to a later pass");
                    edge[graph.edgeFrom(e)][graph.edgeTo(e)] = true;
                }
                // Reach: a member acts up to a margin beyond its footprint, so two cells can touch
                // when their members' boxes are less than two margins apart along both axes.
                boolean[][] touch = new boolean[n][n];
                for (int i = 0; i < n; i++) {
                    for (int j = i + 1; j < n; j++) {
                        double gapX = Math.max(box[i][0] - box[j][1], box[j][0] - box[i][1]);
                        double gapZ = Math.max(box[i][2] - box[j][3], box[j][2] - box[i][3]);
                        touch[i][j] = touch[j][i] = gapX < 2 * margin && gapZ < 2 * margin;
                        check(!touch[i][j] || edge[i][j], "two cells that can touch have no order between them");
                        check(!touch[i][j] || passOf[i] != passOf[j], "two cells of one pass can touch");
                        // And exactly the edges the cells' own bounds call for, however the cells were found.
                        Partition.Cell<Integer> a = cells.get(i), b = cells.get(j);
                        boolean close = Math.max(a.minX - b.maxX, b.minX - a.maxX) < 2 * margin
                                && Math.max(a.minZ - b.maxZ, b.minZ - a.maxZ) < 2 * margin;
                        check(edge[i][j] == (close && passOf[i] != passOf[j]), "an edge is missing or spurious");
                        check(!close || passOf[i] != passOf[j], "two cells of one pass are within two margins");
                    }
                }
                AtomicIntegerArray state = new AtomicIntegerArray(n);
                java.util.concurrent.atomic.AtomicReference<String> wrong = new java.util.concurrent.atomic.AtomicReference<>();
                pool.invokeGraph(graph, index -> {
                    check(state.compareAndSet(index, 0, 1), "an ordered cell ran twice");
                    for (int other = 0; other < n; other++) {
                        if (!touch[index][other]) continue;
                        int seen = state.get(other);
                        if (seen == 1) wrong.compareAndSet(null, "two cells that can touch ran at once");
                        if (other < index && seen != 2) wrong.compareAndSet(null, "a cell ran before an earlier cell it can touch");
                        if (other > index && seen != 0) wrong.compareAndSet(null, "a cell ran after a later cell it can touch");
                    }
                    for (int i = 0, spin = cells.get(index).items().size() * 20; i < spin; i++) Thread.onSpinWait();
                    state.set(index, 2);
                });
                check(wrong.get() == null, wrong.get());
                for (int i = 0; i < n; i++) check(state.get(i) == 2, "an ordered cell did not run");
                partition.release();
                check(partition.ordered().isEmpty(), "partition kept its ordered cells");
            }
            // A village on the three-offset wide grid: every villager-width member in a cell, none
            // serial, on the ordinary grid and on the finer one.
            for (Grid grid : new Grid[] { new Grid(128, 32), Grid.fine(new Grid(128, 32)) }) {
                partition.begin(grid);
                for (int i = 0; i < 2000; i++) {
                    double x = random.nextDouble() * 1500 - 750, z = random.nextDouble() * 1500 - 750;
                    double reach = i % 3 == 0 ? 16 : 0;
                    partition.place(i, x - reach, x + reach, z - reach, z + reach);
                }
                partition.fileWide(3);
                check(partition.sort() == 2000 && partition.serial().isEmpty(), "the three-offset wide grid left a member serial");
                int widePasses = 0;
                for (int pass = Partition.WIDE_PASS; pass < Partition.PASSES; pass++) {
                    widePasses += partition.pass(pass).isEmpty() ? 0 : 1;
                }
                check(widePasses == 9, "the three-offset wide grid used " + widePasses + " passes");
                partition.release();
            }
            // Ordered while the cells are worth a wake-up: from the start, not once they average
            // under 35 us, again only from 50, and still at 40 on the way down.
            Partition<Integer> timed = new Partition<>();
            check(timed.worthOrdering(), "a partition that has not run is not ordered");
            long[] each = { 80_000, 20_000, 45_000, 60_000, 40_000 };
            boolean[] ordered = { true, false, false, true, true };
            for (int step = 0; step < each.length; step++) {
                for (int run = 0; run < 40; run++) {
                    timed.begin(new Grid(128, 32));
                    for (int i = 0; i < 64; i++) {
                        timed.place(i, 300.0 * (i % 8), 300.0 * (i % 8), 300.0 * (i / 8), 300.0 * (i / 8));
                    }
                    timed.sort();
                    for (int pass = 0; pass < Partition.PASSES; pass++) {
                        for (Partition.Cell<Integer> cell : timed.pass(pass)) cell.nanos = each[step];
                    }
                    timed.timed();
                    timed.release();
                }
                check(timed.worthOrdering() == ordered[step], "cells of " + each[step] / 1000 + " us: ordered is "
                        + !ordered[step]);
            }
        } finally {
            pool.shutdown();
        }
    }

    private static void benchmark() {
        System.out.println("Java " + System.getProperty("java.version") + "; microseconds/op (median of 7 samples), caller bytes/op");
        EntityLevels levels = new EntityLevels();
        List<Entity> dense = java.util.Collections.nCopies(10000, new Entity(0, 0, 0, 2));
        List<Entity> sparse = entities(new Random(317), 20000, 512, true);
        List<Entity> mixed = entities(new Random(817), 20000, 64, false);
        List<Entity> mixedSparse = entities(new Random(918), 20000, 512, false);
        List<Entity> zero = java.util.Collections.nCopies(20000, new Entity(0, 0, 0, 0));
        measure("entity dense 10000", () -> sink = levels.build(dense, REACH));
        measure("entity sparse 20000", () -> sink = levels.build(sparse, REACH));
        measure("entity mixed 20000", () -> sink = levels.build(mixed, REACH));
        measure("entity mixed sparse 20000", () -> sink = levels.build(mixedSparse, REACH));
        measure("entity zero 20000", () -> sink = levels.build(zero, REACH));
        ClusterPartition<Integer> partition = new ClusterPartition<>();
        Integer[] ids = new Integer[20000];
        int[] x = new int[ids.length], z = new int[ids.length];
        Random random = new Random(9123);
        for (int i = 0; i < ids.length; i++) {
            ids[i] = i;
            x[i] = random.nextInt(8000) - 4000;
            z[i] = random.nextInt(8000) - 4000;
        }
        measure("scheduled spread 20000", () -> {
            partition.begin(80);
            for (int i = 0; i < ids.length; i++) partition.add(ids[i], x[i], z[i]);
            partition.finish();
            sink = partition.groups().size();
            partition.release();
        });
        Partition<Integer> gridPartition = new Partition<>();
        Grid grid = new Grid(128, 32);
        measure("grid points 20000", () -> {
            gridPartition.begin(grid);
            for (int i = 0; i < ids.length; i++) gridPartition.place(ids[i], x[i], x[i], z[i], z[i]);
            sink = gridPartition.sort();
            gridPartition.release();
        });
        measure("grid spans 20000", () -> {
            gridPartition.begin(grid);
            for (int i = 0; i < ids.length; i++) gridPartition.place(ids[i], x[i], x[i] + 16, z[i], z[i] + 16);
            sink = gridPartition.sort();
            gridPartition.release();
        });
        PointGrid points = new PointGrid();
        List<Entity> outsiders = entities(new Random(617), 100, 64, false);
        List<Entity> queries = entities(new Random(112), 20000, 64, false);
        measure("isolation distant 20000", () -> {
            points.build(outsiders, 6);
            int hits = 0;
            for (Entity query : queries) {
                if (points.anyWithin(query.getX() + 512, query.getY(), query.getZ(), 6)) hits++;
            }
            sink = hits;
        });
        measure("isolation nearby 20000", () -> {
            points.build(outsiders, 6);
            int hits = 0;
            for (Entity query : queries) {
                if (points.anyWithin(query.getX(), query.getY(), query.getZ(), 6)) hits++;
            }
            sink = hits;
        });
        SkeinPool pool = new SkeinPool(4);
        try {
            List<Runnable> tasks = new ArrayList<>();
            for (int i = 0; i < 1024; i++) tasks.add(() -> {});
            measure("pool 1024 tiny tasks", () -> pool.invokeAll(tasks));
        } finally {
            pool.shutdown();
        }
    }

    private static void measure(String label, Runnable operation) {
        if (!label.contains(System.getProperty("skein.benchmark.filter", ""))) return;
        long warmup = System.nanoTime() + 1_500_000_000L;
        do { operation.run(); } while (System.nanoTime() < warmup);
        double[] samples = new double[7];
        double allocation = 0;
        com.sun.management.ThreadMXBean bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        for (int sample = 0; sample < samples.length; sample++) {
            long beforeBytes = bean.getThreadAllocatedBytes(Thread.currentThread().getId());
            long start = System.nanoTime(), elapsed;
            int operations = 0;
            do { operation.run(); operations++; elapsed = System.nanoTime() - start; } while (elapsed < 250_000_000L);
            samples[sample] = elapsed / (double) operations / 1000;
            allocation += (bean.getThreadAllocatedBytes(Thread.currentThread().getId()) - beforeBytes) / (double) operations;
        }
        Arrays.sort(samples);
        System.out.printf(java.util.Locale.ROOT, "%-28s %10.2f us/op %10.1f B/op%n", label, samples[3], allocation / 7);
    }
}
