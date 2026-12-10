# Cells without barriers -- 2026-11-13

Asked: review the threading and make sure it is as fast as it can be.

## What the review found

The in-level phases split a level into cells and run them pass by pass: every
cell of a pass at once, a barrier, the writes the pass parked, the next pass.
A debug build (not in the repo) recorded, for every pass, which thread ran each
cell, when each thread started its first cell, and how long each cell took.
One leg of `heavy` (5,760 penned animals, 576 villagers) on 1.2.0, eight
workers, with other jobs on the machine (load 22-37):

| passes of the entity phase | cells | wall each | if every cell ran at the fastest thread's rate |
| --- | --- | --- | --- |
| nine ordinary | 16-18 of 36 animals | 1.27-1.34 ms | 0.66-0.73 ms |
| four wide (villagers) | 4, 6, 6, 9 | 1.92-2.83 ms | 1.06-1.73 ms |

The passes took 20.5 ms of a 26 ms tick where 11.5 would have done. Three
things that might have explained it did not:

- **No thread is slow.** Averaged over 200 ticks every thread's time per entity
  was within 5% of the others'. Within any one pass the slowest thread was
  1.3-1.6 times slower than the pass's average (2.0 in the nine-cell wide
  pass), a different thread each time: whichever one the machine had just
  moved to an efficiency core or a shared core. So there is nothing for the
  pool to learn about its threads, and handing cells to "fast" ones is not
  possible.
- **The pool already hands cells out as well as it can.** With sixteen equal
  cells and nine threads, seven threads run two cells and two run one, and the
  pass ends when the seventh-fastest thread finishes its second. The cursor
  the runners claim from does exactly that; an assignment made with hindsight
  would be the same.
- **Threads arrive on time.** The mean first start was 10-26 us after a pass
  opened and the latest 29-101 us.

What is left is the barrier. A cell cannot be split, so a pass with one or two
cells for each thread ends at its slowest cell while the other threads wait,
and the next pass may not start. Smaller cells do not fix it: a grid with more
offsets per axis has more passes, and each of them still holds about as many
cells as the last (how many cells of one pass fit a stretch of the level is
set by the margin between them, not by their size). That is why the nine-pass
grid of 1.2.0 gained 7% and not more.

## The change

**Cells start when their neighbours have finished** (`SkeinPool.invokeGraph`,
`Partition.order`, `ParallelPass`, every line). A pass is safe to run at once
because its cells' interiors are two margins apart. The same test now decides
between cells of different passes: two that are two margins apart along either
axis cannot reach each other and may run at the same time; two that are closer
run in pass order, the later one waiting for the earlier. The whole phase is
one batch. A cell starts as soon as the cells of earlier passes around it are
done, so a slow cell holds back its neighbours and nobody else, and a thread
that finishes early takes whatever is ready, from whichever pass.

Any two cells running at the same moment are therefore as far apart as two
cells of one pass, and any two that could touch run in the order the passes
would have run them.

- `SkeinPool.Graph` holds the order: per task, a count of the tasks it still
  waits on and the list of tasks waiting on it; what is ready is a bitmap
  claimed with a compare-and-set, lowest index first. A worker that finds
  nothing ready looks for a few microseconds and goes back to the pool, where
  another level's batch may want it; a task that makes more ready than there
  are runners looking calls one back. The coordinator stays to the end.
- A phase runs this way only while its cells are worth a wake-up
  (`Partition.worthOrdering`): from an average of 50 us a cell, by what they
  took the last few times they ran, and pass by pass again under 35. Cells of
  mobs are 75 us and up on every bench level. Chunks random-ticking at the
  default speed are 11-35 us a cell and stay pass by pass, as in 1.2.0; at
  `randomTickSpeed 80` they are 80 us and run ordered (below).
- `Partition.order` finds the pairs by asking each earlier pass for the one or
  two cells per axis beside a cell (cells of one grid that are within two
  margins are neighbours on it), so its cost grows with the cells, not with
  their square. Cells of the wide grid are compared with all the others.
- No pass is folded into the serial tail for being small: a pass costs no
  barrier, and a lone cell runs beside the cells it cannot reach. The 124
  nether animals of `heavy` that used to tick on the level thread for that
  reason now run in cells.

**The wide grid on three offsets** when cells run this way
(`Partition.orderedWideOffsets`). With barriers, nine passes of a few villagers
each were slower than four (measured in the fine-grid round). Without them a
pass costs nothing and what bounds the phase is the longest chain of cells that
must follow one another, one from each pass: nine cells of nine villagers
instead of four of thirty-six.

**Random ticks** run the same way (`randomTicks.orderedCells`).

Both are on by default: `entities.orderedCells` and `randomTicks.orderedCells`,
each subject to the cell size above.
The scheduled-tick phase, the block-entity phase and the cluster tier (TNT,
items) keep their own orders.

## What changes for the game

One thing: when the writes a cell parked are applied. With barriers they were
applied after each pass; now they are all applied when the last cell has
finished, in the same pass and cell order. For entities that is what a pass
already did to its own cells, extended from the rest of the pass to the rest
of the phase:

- an entity spawned during the phase (a dropped item, a baby, an arrow) joins
  the level when the phase's cells are done; it never ticked in the tick it
  was spawned in, in vanilla either, but until then an area query does not
  find it;
- an entity's move between sections is filed then too; area queries test each
  entity's real box, and the index is one section stale as it was within a
  pass;
- a removed entity stays hidden from queries until its teardown, as before;
- game events, client block updates and scheduled ticks parked by a cell are
  delivered then, in the same order.

Entities pinned to the level thread still tick after all of that.

## How it was measured

The machine was busy with other jobs all day (load 15-45). Separate legs of the
same build measured 27 and 39.5 ms on `heavy` back to back, so pairs of legs
said nothing. Instead a debug build (not in the repo) switched between the two
orders every 20 ticks inside one running server and timed each phase under
each; both then see the same world and the same machine. Windows of 600 ticks
agreed within a few points. It also booked the CPU time of the server thread
and the workers to the order each window ran under.

Entity phase of the overworld, pass by pass against ordered, median of three
windows per leg (1.21.1 NeoForge, eight workers):

| scenario | pass by pass | ordered | ratio | CPU per tick |
| --- | --- | --- | --- | --- |
| heavy | 23.99 ms | 18.38 ms | 0.77 | 1.005 |
| heavy (another leg) | 23.06 ms | 18.50 ms | 0.81 | 1.02 |
| mixed | 7.20 ms | 5.75 ms | 0.83 | 1.02 |
| mixed (another leg) | 6.70 ms | 5.45 ms | 0.81 | 1.005 |
| entities | 5.47 ms | 4.84 ms | 0.85 | 1.005 |
| spawning | 7.45 ms | 6.94 ms | 0.97 | 1.005 |
| survival | 2.72 ms | 2.34 ms | 0.86 | 1.01 |
| survival (another leg) | 2.61 ms | 2.31 ms | 0.89 | 0.99 |

The random-tick phase was 0.86-0.95 of its time in the same legs.

What else was tried, each as a second switch in the same build:

| variant, under the ordered run | scenario | entity phase | CPU per tick | kept |
| --- | --- | --- | --- | --- |
| wide grid on three offsets, against two | heavy | 0.87-0.91 | -- | yes |
| four passes instead of nine | heavy, mixed, entities | 1.23, 1.17, 1.14 | 1.00-1.02 | no: the crowding switch stays |
| nine passes on a level it leaves at four | spawning, survival | 1.005, 0.94 | 0.99, 1.02 | no |
| idle runners look 32 times instead of 256 | mixed | 1.06 | 1.01 | no |
| one ready task left for the next free runner | mixed, heavy, survival | 0.99, 1.02, 1.03 | 0.98, 1.00, 1.02 | no |

**Small cells.** The first whole-tick comparison caught what the phase timings
had not: on `hoppers`, where the only cells are chunks random-ticking at the
default speed, 77 of them at 14 us each, the tick was 11% and 22% longer than
1.2.0's in two pairs (2.14 against 2.50 ms), and `quiet` used 9% more CPU.
Every cell that made two ready woke a worker, which arrived to find them
taken, and each wake is a system call made by a thread that had work to do. A
pass wakes the pool once.

Two ways of calling fewer runners were built and measured. One runner per so
many ready cells, sized from the graph's average task, fixed `hoppers` (0.97
and 1.03 of 1.2.0) and cost `survival` its gain in the phase timings (entity
phase 0.96 instead of 0.86-0.89). One per 50 us of ready work, the cells
weighed by their members, looked right in the phase timings (`survival` 0.89,
`hoppers` 0.84, `quiet` 0.82, `mixed` 0.85) and then came out 7% and 9% slower
than 1.2.0 on `survival` as a whole tick, where the plain rule had been 7-10%
faster in three pairs. So the calling stays as it was, and the choice is made
a level up: a phase is ordered only while its cells average 50 us or more.
Random ticks at the default speed go back to exactly what 1.2.0 does.

## Results

Whole ticks, `bench/ab.py`: release 1.2.0 against the final build of this
round, back-to-back pairs, eight workers, 1.21.1 NeoForge. Legs waited for the
machine's load to fall under 18, and it moved during several, so single pairs
swing by several points: `random`'s first three, at a load of 8-16, were 1.09,
0.89 and 1.11, and its next three, at 5-10, were 0.92, 0.86 and 0.86. Odd pairs
ran 1.2.0 first and even pairs the new build first; every scenario has as many
of one as of the other, and `random` and `survival`, whose first pairs
disagreed most, have six
(`bench/results/1.21.1-neoforge-ab-2026-11-13-ordered-cells.md`):

<!-- ab-table -->
| scenario | 1.2.0 ms | ordered ms | median pair ratio | pair ratios | CPU ms/tick 1.2.0 / ordered | CPU pair ratio | pair load (1 min) | checks |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| heavy | 24.77 | 22.20 | **0.846** | [0.819, 1.018, 0.833, 0.859] | 123.1 / 129.9 | 1.013 | [22, 16, 10, 9] | pass |
| mixed | 10.51 | 8.90 | **0.855** | [0.84, 0.908, 0.824, 0.871] | 50.7 / 47.4 | 0.950 | [16, 9, 11, 8] | pass |
| entities | 7.21 | 6.61 | **0.895** | [0.879, 0.977, 0.911, 0.868] | 30.0 / 30.9 | 1.013 | [17, 8, 13, 6] | pass |
| spawning | 12.11 | 12.45 | **0.969** | [0.932, 0.99, 1.076, 0.947] | 48.1 / 48.9 | 1.010 | [18, 14, 15, 8] | pass |
| survival | 4.82 | 4.54 | **0.951** | [0.935, 1.003, 0.967, 0.92, 0.922, 0.976] | 13.2 / 13.8 | 1.042 | [16, 17, 12, 8, 7, 8] | pass |
| random | 3.78 | 3.44 | **0.903** | [1.091, 0.885, 1.106, 0.921, 0.864, 0.86] | 14.4 / 13.7 | 0.950 | [16, 9, 8, 10, 6, 5] | pass |
| hoppers | 2.39 | 2.43 | **1.003** | [0.992, 1.014, 0.959, 1.075] | 7.0 / 6.9 | 1.037 | [21, 18, 12, 7] | pass |
| quiet | 2.84 | 2.50 | **0.889** | [0.954, 0.896, 0.861, 0.882] | 8.6 / 8.6 | 1.019 | [18, 17, 16, 7] | pass |
| idle | 1.82 | 1.65 | **0.940** | [0.962, 0.958, 0.864, 0.921] | 5.0 / 5.0 | 0.968 | [18, 11, 16, 6] | pass |
<!-- /ab-table -->

`heavy` is 5,760 penned animals with 576 villagers, the hopper rings, the
farmland and a nether pen; `mixed` the same with 1,440 animals; `entities` the
1,440 animals alone; `spawning` nine players with natural spawning; `survival`
two; `random` the farmland alone at `randomTickSpeed 80`; `hoppers` the hopper
rings; `quiet` nine players each with a small pen, three hopper rings and a
patch of farmland; `idle` two players and nothing else. The ratio is the new
build's tick over 1.2.0's for one pair.

The medians of the two builds' legs and the median of their pair ratios are
taken separately and need not agree (`spawning`: the pairs say 3% faster).
Where penned animals are most of the work the workers use more CPU and the
server thread less (on `heavy`, 9 ms a tick more against 2 less; on `entities`
1.8 against 0.7): they are woken a cell at a time where a pass woke them once.
`hoppers`, whose random ticks are back to 1.2.0's passes, is level.

## Verification

- `coreTest`, every line: random graphs of four shapes run on pools of 0, 1, 4
  and 8 workers with one graph object refilled 400 times -- every task once,
  none before a task it waits on has finished; graphs inside plain batches and
  plain batches inside graph tasks; three coordinators with their own graphs
  at once; a task that throws lets go of what waits on it and its failure
  reaches the caller; a backward edge is refused. For 120 random partitions on
  the four-pass and nine-pass grids, with the wide grid on two and on three
  offsets: every member lies in the bounds its cell was given, the edges are
  exactly the pairs of cells of different passes whose bounds are within two
  margins, no two cells of one pass are, and run on the pool no two cells that
  could touch overlap in time or run out of pass order. A village on the
  three-offset wide grid leaves no villager-width member serial.
- The in-game suite with SpeeDeeEntity 1.0.3 on 1.21.1, 1.21.11 and 26.2
  NeoForge, the stress run's cells ordered two ticks in four: every entity
  accounted for, none skipping a tick, and the tracking, filing, chunk-walk,
  explosion, projectile and isolation checks as before.
- Every line builds with `coreTest` and boots on its own dedicated server
  (`bench/bootcheck.py`): every hook applied (193 on both 1.20.1 lines, 197 on
  Forge 1.21.1, 207 on NeoForge 1.21.1, 198 on Forge and 208 on NeoForge
  1.21.11 and 26.2), no errors but the offline auth-key fetch, all six phases.
- Every bench leg of the comparison below passed its world checks: the same
  entities and items before and after, every bot still online.

## Looked at and left

- **Thread counts.** The ordered run helps at every pool size measured on
  `heavy`: the entity phase was 0.87 of its time at four workers (26.3 ms
  against 29.4), 0.77-0.81 at eight and 0.84 at sixteen (17.6 against 20.6).
- **What is left of the waiting.** On `heavy` the cells' work divided by wall
  time and runners went from 50% to 66%. The rest is mostly the villagers: in
  an area 384 blocks across nearly every wide cell is within reach of every
  other, so about seven of them can run at once whatever the order.
- **Loaded-chunk answers** (`LoadedAround`) are worked out again every tick,
  and a profile had them at 5% of the server thread on a two-player server.
  Keeping the "loaded" ones until the level's chunk generation changes was
  built and measured the same way: the entity phase 0.98 on `survival`, 1.00
  on `spawning`, 0.97 on `mixed`, CPU unchanged. Not worth another rule about
  when chunk state may change; removed.
- **Block entities** could run the same way. The phase is the one most exposed
  to other mods, and an item a machine ejects would reach a hopper in a later
  pass a tick later than now; not without a pack to test on.
- **The cluster tier** runs one precedence level at a time behind barriers of
  its own; it could take a graph as well.

## Files

- `core/SkeinPool.java` (`Graph`, `invokeGraph`, `call`, `await`),
  `core/Partition.java` (cell bounds, `order`, `fileWide(offsets)`,
  `orderedWideOffsets`), `core/Grid.java` (`interiorMin`, `interiorMax`),
  `core/ParallelPass.java` (`runOrdered`), `core/EntityTicker.java`,
  `core/ChunkTicker.java`, `SkeinConfig.java` (`entities.orderedCells`,
  `randomTicks.orderedCells`) -- every line.
- `CoreVerification` (`graphPool`, `orderedPartition`) -- every line.
- `SpeedeeVerification` on 1.21.1, 1.21.11 and 26.2 NeoForge: the stress run
  switches the ordered run off and on.
