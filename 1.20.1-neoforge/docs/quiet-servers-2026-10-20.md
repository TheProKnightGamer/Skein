# Quiet servers, and filing on the pool -- 2026-10-20

The question for this round: on a server with little going on, does Skein cost
anything, and can threading still win there? The bench's `quiet` scenario has
nine players with farms, pens and hopper rings around each; this round added an
emptier one, and measured CPU as well as tick time, since on a quiet server the
tick time is far inside its budget and the CPU is what a host pays for.

## What was measured

- **`idle`**, a new bench scenario: two players 512 blocks apart at vanilla's
  default view and simulation distance (10), random tick speed 3, and around
  each one a pen of ten animals, one hopper ring and a 16x16 farm.
- **CPU per tick.** `bench/leg.py` now reads every server thread's CPU time
  from `/proc` over the sampled minute and reports it per tick, by group: the
  server thread, Skein's workers, garbage collection, the JIT, network I/O.
  `bench/ab.py` reports the median CPU next to tick time, and a pair ratio for
  each.
- **Where a quiet tick goes.** `bench/leg.py --jfr-period-ms 1` samples Java
  stacks every millisecond (the profile preset's 10 ms sees little of a 2 ms
  tick), and `bench/jfrsum.py --under <frame>` splits the time inside a frame by
  the method it called next.

1.1.0 was a little ahead on `idle` -- its tick 5% shorter than vanilla's -- and
spent about a third more CPU doing it. The profiles showed where the time went,
and most of it was serial and none of it was game logic.

Where a level's tick went on `idle`, as shares of the server thread's samples
(1 ms sampling, one leg each; `minecraft:overworld` was 2.5-2.6 ms in vanilla and
1.8-2.2 ms with 1.1.0):

| | 1.21.1 vanilla | 1.21.1, Skein 1.1.0 | 1.21.11 vanilla | 1.21.11, Skein 1.1.0 |
| --- | --- | --- | --- | --- |
| save sweep (`processUnloads`) | 21% | 25% | under 1% | under 1% |
| snapshot of the holders | -- | 12% | -- | -- |
| walk to the ticking chunks | 8% | 3% (pool) | 52% (with the random ticks) | 15% |
| random ticks | 20% | pool | in the walk | pool |
| spawn gate and spawning chunks | 7% | 7% | 8% | 13% |
| ticket purge | 6% | 7% | 8% | 13% |
| entities | 24% | 22% | 22% | 31% |

Random ticks were mostly not random ticks: on 1.21.1, 14 of vanilla's 20% was
`LevelChunkSection.isRandomlyTicking`, the test of each of a chunk's 24 sections
for anything to tick. Skein already runs that on the pool. The rest of the
table is walks over every loaded chunk, each a few reads that miss the cache,
on the level's own thread.

The workers were the other cost. On `idle`, 1.1.0's workers spent 1.27-1.37 ms
of CPU per tick for about half that in work; the rest was spinning while
waiting for work, and waking and parking.

## Changes

1. **The holder array** (1.20.1 and 1.21.1, `ChunkMapScanMixin`,
   `ChunkScanMixin`). The chunk tick's two walks over every holder start from a
   snapshot of the visible map, and iterating that linked map into an array
   every tick was 12% of Skein's quiet tick. Vanilla never changes the visible
   map in place -- it publishes a clone when the set of chunks changes -- so the
   chunk map now keeps the array until the map is a different object. The
   walk's own holders (`getChunks`, which another mod may change) are compared
   with the array for the first eight maps; one difference keeps the walk's own
   snapshot for good. When the walks are off the array is let go, so it never
   keeps a replaced map's holders, and their chunks, alive.
2. **The save sweep on the pool** (1.20.1 and 1.21.1). `processUnloads` ends,
   every tick with time to spare, by offering every visible holder to
   `saveChunkIfNeeded`; nearly all answer at their cooldown or with nothing
   unsaved. That was a quarter of Skein's quiet tick and a fifth of vanilla's.
   The pool now asks of every holder the same questions the method starts with
   (`ChunkScan.maySave`: accessible since its last save and ready, a full chunk,
   past its cooldown, and then anything unsaved in the chunk or its points of
   interest, or an accessibility that would change), and the sweep iterates
   just the holders that pass, in order. Only from the level's own tick or with
   the server thread alone, only above 512 holders, and only when the sweep is
   iterating the visible map: SuperChunk hands it an empty one to switch it off.
   1.21.2 and later replaced the sweep with a queue of chunks to save.
3. **The ticking walk on the pool** (1.21.11 and 26.2, `TickingWalkMixin`).
   These versions' chunk tick walks the entity-ticking chunks instead, looking
   each one's holder up in the visible map: 15% of Skein's quiet tick on
   1.21.11. The levels are copied out in the walk's order, the lookups run on
   the pool, and the chunks are visited in that order as before. The first
   eight walks and one a minute after that are compared with the walk itself.
   New config key `randomTicks.parallelChunkScan` on these lines.
4. **A learned spin** (all lines, `SkeinPool`). An idle worker spun 256 pauses
   before parking, every time. It now doubles its spin when a spin ends with work
   waiting and halves it when it ends in a park (8 to 1024). In a replay of a
   quiet tick against the pool, the fixed spin was half of the workers' CPU
   beyond their work and won no time:

   | replayed quiet tick (`QuietTick`) | wall per tick (median) | workers' CPU per tick | of which beyond their work |
   | --- | --- | --- | --- |
   | 1.1.0 pool | 983-984 us | 1333-1339 us | 643-646 us |
   | learned spin | 1017-1022 us | 987-1009 us | 303-321 us |

   Three interleaved runs each, eight workers. The same replay with busy
   passes (32 ms of cell work per tick) put 1.0-1.3 ms per tick beyond the
   work on the fixed spin and 0.1-0.5 ms on the learned one, at the same wall
   time. The quiet replay is 3% slower in wall time; on the server, below, the
   build with the learned spin was the faster one on `idle` and `quiet`.

5. **Filing on the pool** (all lines, `EntityTicker`, `LoadedAround`,
   `Slices`). Busy entity phases spent 1.2 ms of the level's thread filing:
   `isPinned` (mostly the loaded-chunks test) and the reach from box and follow
   range, 16.5% of the server thread on `entities` and 10.6% on `mixed`. Above
   512 entities those answers are worked out on the pool, and the entities are
   placed in the same order with the same spans. The loaded-chunks test's
   per-thread answers now carry a generation, so a worker's answers from an
   earlier pass are never reused.

## Results

`bench/ab.py`, 1.21.1 NeoForge, Skein 1.1.0 against this round's build, three
back-to-back pairs per scenario in alternating order, threadCount 8, the
machine shared with other work (1-minute load 8-20 at the start of a pair):

| scenario | 1.1.0 ms/tick | this round | median pair ratio | pairs | CPU per tick, 1.1.0 / this round | CPU pair ratio |
| --- | --- | --- | --- | --- | --- | --- |
| idle | 2.34 | 1.95 | **0.84** | 0.83, 0.92, 0.84 | 5.83 / 5.33 ms | 0.92 |
| quiet | 3.46 | 2.97 | **0.86** | 0.91, 0.79, 0.86 | 9.43 / 9.12 ms | 0.93 |
| entities | 9.50 | 7.81 | **0.88** | 0.91, 0.88, 0.82 | 34.5 / 32.9 ms | 0.99 |
| mixed | 13.08 | 10.66 | **0.89** | 1.03, 0.89, 0.80 | 56.1 / 53.1 ms | 0.99 |

Every leg's checks passed (entity counts, all hopper items, players online).
The one pair above 1 ran at load 20. On `entities` the server thread's own CPU
fell from 8.0-8.8 to 6.9-8.1 ms per tick: filing left it.

An earlier build with changes 1, 2 and 4 but not filing, against 1.1.0 the
same way: `idle` 0.81, `quiet` 0.86, `entities` 0.89, `mixed` 0.87, CPU 0.97,
0.97, 0.95, 0.90. And with changes 1 and 2 alone, the fixed spin still in:
`idle` 0.85, `quiet` 0.89 -- at 6% and 4% *more* CPU, the extra pass's
workers spinning, which is what sent this round to the pool's spin.

1.21.11 NeoForge the same way (changes 3, 4 and 5; this version has no save
sweep and no snapshot), load 7-11:

| scenario | 1.1.0 ms/tick | this round | median pair ratio | pairs | CPU pair ratio |
| --- | --- | --- | --- | --- | --- |
| idle | 1.72 | 1.71 | **0.95** | 0.95, 1.07, 0.90 | 0.98 |
| quiet | 3.04 | 2.78 | **0.93** | 0.93, 0.90, 1.06 | 0.96 |
| entities | 7.75 | 7.16 | **0.90** | 0.90, 0.88, 0.94 | 0.97 |

1.1.0 was already well ahead of vanilla here (vanilla `idle` 2.60 ms), and
1.21.11's chunk tick has less left to take off the level's thread, so the gain
on a quiet server is smaller than on 1.21.1.

Filing on the pool on its own, against the build before it, 1.21.1, load 7-11:
`entities` **0.94** (0.937, 0.939, 0.935), `mixed` **0.97** (0.97, 0.92,
0.97). It moves work rather than removing it -- the server thread spent 0.5 ms
less per tick, the workers about that more, and total CPU rose 2-4% -- which is
the trade a busy server wants and the reason it waits for 512 entities.

And against vanilla, on `idle`: `ab.py --vanilla`, a vanilla leg beside each
pair, three of each, 1.21.1, load 5-15:

| | ms/tick (median) | legs | CPU per tick | of which server thread | Skein's workers |
| --- | --- | --- | --- | --- | --- |
| vanilla | 2.46 | 2.39, 2.46, 2.71 | 4.24 ms | 3.51 ms | -- |
| Skein 1.1.0 | 2.34 | 2.43, 2.34, 2.33 | 5.69 ms | 3.41 ms | 1.33 ms |
| this round | **1.86** | 1.86, 1.79, 2.18 | 5.27 ms | 2.93 ms | 1.47 ms |

On a quiet server the tick is now a quarter shorter than vanilla's, where 1.1.0's
was 5% shorter, and the server thread spends less CPU than vanilla's. The whole
process still spends a quarter more CPU than vanilla (1.1.0: a third more): the
workers' share, about half of it the work they took off the server thread and
half waking and parking for passes a few hundred microseconds long.

## Compatibility

- SuperChunk: its `disable_vanilla_mid_tick_autosave` hands the save sweep an
  empty map; the sweep is then left alone. Its enhanced autosave already treats
  a replaced visible map as the signal to rebuild, as the holder array does.
- A mod that redirects `getChunks` keeps its own snapshot (change 1); one that
  changes `forEachBlockTickingChunk` keeps its walk (change 3).
- The save sweep skips only holders for which vanilla's method changes nothing;
  a mod that injects into `saveChunkIfNeeded` sees it called for fewer holders.
- SpeeDeeEntity's `OFEMUtil.collide` now takes the box as well (builds since
  2026-10-18); Skein's own code does not call it, and the suites accept both.

## Verification

- `coreTest` in every line.
- The in-game suite with SpeeDeeEntity on 1.21.1, 1.21.11 and 26.2 NeoForge,
  with new checks, each over a hundred ticks of the stress run:
  - **save sweep** (1.21.1): after every sweep, vanilla's own
    `saveChunkIfNeeded` is run on every holder the sweep was not offered, and
    must save nothing and change nothing. 101 sweeps offered 529 holders and
    saved all 529; the 213,741 holders they skipped had nothing to do.
  - **holder walk** (1.21.1): the walk's list against a serial walk, entry for
    entry, as before -- now from the kept array.
  - **ticking walk** (1.21.11, 26.2): every walk on the pool against the walk
    itself; 101 of 101 matched, chunk for chunk, on each.
  - **filing** (all three): every entity filed on the pool answered again on
    the level's thread -- pinned, position, reach. 33,314 / 31,794 / 30,281
    entities, no difference.
- The Alternate Current suite on all three NeoForge lines, the demotion suite and
  the suite without SpeeDeeEntity on 1.21.1: all pass.
- Every line booted on its own dedicated server with SpeeDeeEntity (and
  Alternate Current where it exists, and SuperChunk 0.5.0 on 1.21.1 NeoForge):
  0 hooks missing, no errors, all five phases. The save sweep's hook is one more
  on 1.20.1 and 1.21.1 (1.21.1 NeoForge 202, Forge 190; 1.20.1 186 each); the
  ticking walk adds none (26.2 and 1.21.11: 200 NeoForge, 189 Forge).

## Not done

- **The spawn gate.** On 1.21.1, `isNaturalSpawningAllowed` and the player
  distance test are 8% of a quiet tick and read-only, but VMP (in SuperChunk)
  replaces the distance test with its own index, and answering it on workers
  would race whatever that keeps. Not worth it for 0.17 ms.
- **Wake-ups.** What the workers spend beyond their work on a quiet tick is now
  mostly park and unpark, about 5 us each. Tried: each place that hands work to
  the pool waking only as many workers as found work last time, plus one. In
  the replayed quiet tick it saved 40-60 us of CPU per tick at 2% more wall
  time, and nothing on busy passes; not kept.
- **The spawning chunks** (1.21.11, 26.2). Collecting them looks each
  candidate's holder up as the ticking walk did, 9% of a quiet tick; but the
  method is the loader's (NeoForge adds a forced-spawning test Forge lacks), and
  replacing it per loader for 0.16 ms was not worth the risk.
- **Ticket churn.** The ticket purge is 5-13% of a quiet tick, in vanilla too:
  every `getChunk` that misses adds a ticket that lives one tick.
- **Tag checks.** Pathfinding hashes a `TagKey` -- and so two strings -- on
  every `BlockState.is(tag)`, 4% of worker time on `entities`, in vanilla too.
