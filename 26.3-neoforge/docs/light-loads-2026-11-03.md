# Thread overhead on lightly loaded servers -- 2026-11-03

Asked: cut what Skein's threads cost a server with little going on, so that it
runs faster.

## Where it went

The bench's `idle` scenario (two players 512 blocks apart at the default view
and simulation distance of 10, a pen, a hopper ring and a farm each), 1.21.1
NeoForge, eight workers, Skein as of 0181f05. A build with counters in the pool
logged, for each place that hands it work, what its batches cost.

Every tick the overworld handed the pool three walks over its loaded chunks
(the ticking chunks, the broadcasts and the save sweep, about 1,900 holders
each) and the random ticks' four passes, and the dimension phase gave the
nether and the end to a worker. What a batch cost the server thread, one leg
each:

| per batch, `idle` | machine load 24-27 | machine load 34-41 |
| --- | --- | --- |
| a chunk walk: waking the workers / the whole batch | 160-290 / 240-390us | 2,170-2,880 / 2,290-3,000us |
| a random-tick pass: waking / whole | 60-240 / 170-475us | 640-1,230 / 670-1,270us |
| the dimension phase: waking two workers | 70-150us | 680-980us |
| workers woken that found the batch already done | 1.6-2.5 of 7 | 4.7-5.9 of 7 |

The server thread woke up to seven workers itself before it started on its own
share, and each wake is a system call that, on a machine with other work to
run, is where the scheduler hands its core to someone else. At load 34-41 five
wakes in six took under 20us and the rest hundreds of microseconds to
milliseconds, the slowest 29-36ms. Meanwhile the workers did 82-84% of the walk
the server thread was still waking them for. The nether and the end each ticked
in 0.02-0.04ms.

On a machine that is not busy a wake is 1-3us, and none of this shows.

## Changes

1. **Waking until a wake is slow** (`SkeinPool`, every line). The coordinator
   wakes the workers one at a time and stops after the first that takes it
   more than 100us; the first worker to pick the batch up then wakes one more
   for every index nobody has claimed by then. The two wake at the same time,
   so a parked worker is taken by exactly one of them (`Worker.takeParked`), and
   a batch counts the wakes made for it and makes no more than it has runners
   queued. One slow wake is now the most a batch costs the coordinator. The
   pool keeps a running figure of what a batch's wakes cost (`wakeNanos`).
2. **Dimensions in turn when there is nothing to overlap** (`DimensionTicker`,
   every line). While the levels other than the busiest add up to less than
   twice what a batch's wakes have lately cost, and less than 0.15ms, they
   tick in turn on the server thread, in vanilla's order and each between its
   own events; side by side again above four times that, or 0.3ms -- a player
   walking through a portal. On a machine with wakes to spare the nether and the
   end still tick beside the overworld. Each level is entered as its owner for
   its tick, as before, which matters: left to vanilla's own loop, the overworld
   lost its owner's chunk cache and ticked a seventh slower (2.52ms against
   2.88ms, one pair). `/skein status` and the periodic log say when the levels
   are ticking in turn. With `general.adaptive` off they always tick side by
   side, as every phase then always runs in parallel.
3. **No more runners than processors** (`SkeinPool`, every line). A batch runs
   on at most as many threads, the coordinator included, as the JVM may use
   processors (`availableProcessors`, which follows `taskset` and container
   limits). With `threadCount` set above that, the extra workers stay parked
   instead of taking turns with the coordinator. At Skein's default thread
   count, or with `useAllCpuThreads`, nothing changes.
4. **Level averages** (`TickMetrics`). One tick's sample counts for at most four
   times a level's average, so a level descheduled mid-tick does not look busy
   and get a worker for the next dozen ticks.

## What did not work

- **Workers waking each other only** (the coordinator wakes one, that one wakes
  the rest). Under load 28-38 a walk's batch fell from 500us to 155-185us and a
  pass from 525us to 130-165us. But the first helper then reached a batch
  25-55us after it opened rather than 6-16us, time the coordinator works alone
  on a machine where waking the rest itself would have cost it a few
  microseconds. Waking until a wake is slow keeps the quick start where wakes
  are cheap: at load 17, 98-100us a walk and 78-86us a pass, against 113 and
  90us with the coordinator waking all seven.
- **The coordinator waking two, then the workers the rest**: no better than one
  under load (1.5-5.3ms of waking per batch at load 38-42).
- **A slow wake at 10us.** On four CPUs shared with other work every wake took
  15-30us, so the coordinator stopped after its first wake every time. With
  eight workers on those four CPUs, `quiet` (two legs each) ticked in 3.66 and
  3.32ms with the coordinator waking every runner, and in 3.96 and 3.73ms
  stopping at 10us.
- **Leaving idle dimensions to vanilla's loop.** The first two builds did, and
  their first pairs were slower on `idle` (3.41 against 2.79ms, 3.14 against
  2.76ms) and `quiet` (4.80 against 4.50ms): the overworld's own tick, which had
  lost its owner's chunk cache. See change 2.
- **Timing the walks both ways.** The chunk walks, tracking and filing were
  given governor slots of their own and ran on the pool or inline, whichever had
  been quicker lately. With the new wakes the pool won 2-4x on an idle machine,
  and on four shared CPUs the two came out within a few per cent -- where one
  bad probe of the pool (2-4ms) put a walk inline for a minute or two, onto a
  server thread that only had part of a core. On `quiet` with the CPUs shared,
  that build ran 1.063 of the old one (pairs 1.063, 1.081, 0.983); the same
  build with every walk on the pool, 0.969 (0.978, 0.938, 0.969). The walks go
  to the pool as before.

## Results

`bench/ab.py`, 1.21.1 NeoForge, Skein before (0181f05) against this round's
builds, three pairs per scenario in alternating order. Median pair ratio (below
1 is faster), the pairs, and CPU per tick. The round went through several
builds, and each figure says which: *final* is the committed code; *final less
the claim* is the same without the wake-claiming fix of the last step (the
coordinator and the recruiter could both wake one worker, leaving a runner
without one); *with walk timing* had the walks timed both ways as well.

**A small host shared with other work** -- four CPUs (`--cpus 12-15`, two cores
with their hyperthreads) and on them four busy processes at the bench's
priority, Skein's default of three workers, machine load 12-15, vanilla beside
each pair:

| scenario | build | before | this round | median pair ratio | pairs | vanilla | CPU ratio |
| --- | --- | --- | --- | --- | --- | --- | --- |
| idle | with walk timing | 4.69 | 4.15 | **0.88** | 0.93, 0.85, 0.88 | 4.81 | 0.90 |
| quiet | final less the claim | 7.64 | 7.39 | **0.97** | 0.98, 0.94, 0.97 | 9.59 | 0.96 |
| quiet | with walk timing | 7.83 | 8.13 | 1.06 | 1.06, 1.08, 0.98 | | 0.96 |

On `idle` Skein was 2% ahead of vanilla there and is now 14% ahead. A run of the
final build on the same setup was stopped when another job took the machine's
load from 16 to 50 in the middle of a leg.

**The same four CPUs with eight workers**, more than they can run, no other
work on them (with walk timing): `idle` **0.96** (1.06, 0.96, 0.93), `quiet`
**0.97** (1.00, 0.88, 0.97), CPU 0.99 each. Before the cap on runners and the
100us line, 1.05 and 1.07.

**A machine with cores to spare** -- eight workers on any of the machine's 28
CPUs:

| scenario | build, machine load | median pair ratio | pairs | CPU ratio |
| --- | --- | --- | --- | --- |
| idle | final less the claim, 6-8 | 1.02 | 1.02, 1.11, 0.99 | 1.00 |
| quiet | final less the claim, 5-7 | 1.01 | 0.97, 1.01, 1.08 | 1.02 |
| entities | final less the claim, 6 | 1.03 | 1.04, 0.98, 1.03 | 1.00 |
| mixed | final less the claim, 6-9 | 1.03 | 1.02, 1.03, 1.03 | 1.03 |
| entities | with walk timing, 10-13 | 0.97 | 0.97, 0.93, 0.99 | 0.95 |
| mixed | with walk timing, 10-13 | 1.01 | 1.01, 1.00, 1.04 | 1.01 |

Here a wake costs the server thread a microsecond or two and there was little to
take away: the builds are within the bench's noise of the one before. On
`mixed`, a pair moves by up to 5% on its own: a build whose changes cannot reach
an overworld with a busy nether beside it (this round's dimension rule and level
averages over the old pool) measured 1.05, 1.04 and 0.92 against the old one.
Earlier, on the same setup at load 12-17, an early build of this round ran
`idle` at 2.93ms against 3.82 for vanilla, `quiet` 4.17 against 6.74 and
`survival` 7.44 against 13.35.

## Compatibility

- Mods that listen to a level's tick events see vanilla's order -- each level's
  `Pre`, its tick, its `Post` -- while the levels tick in turn, and Skein's --
  every `Pre`, the ticks, every `Post` -- while they tick side by side, as
  before.
- A level that throws while the levels tick in turn crashes the server as in
  vanilla, whatever `general.crashPolicy` says: nothing is ticking beside it.

## Verification

- Every line builds, and `coreTest` passes on every line.
- The in-game suite with SpeeDeeEntity 1.0.3 on 1.21.1, 1.21.11 and 26.2
  NeoForge passes, the dimensions now ticking in turn four ticks in eight of the
  stress run (`DimensionTicker.forceInTurn`) and checked to have done so; and
  the mods suite without other mods on 1.21.1 (fixtures in all three
  dimensions: hoppers, furnaces, leaves, scheduled ticks, lattices of items,
  pens) passes.
- Every line boots on its own dedicated server (`bench/bootcheck.py`): every
  hook applied (193 on both 1.20.1 lines, 197 on Forge 1.21.1, 1.21.11 and
  26.2, 207 on NeoForge 1.21.1, 1.21.11 and 26.2), no crash reports, no errors
  but the offline auth-key fetch, all six phases.

## Files

- `core/SkeinPool.java` (`wakeUntilSlow`, `recruit`, `wakeFor`, `maxRunners`,
  `wakeNanos`), `core/TickContext.java` (`Worker.takeParked`, and the core
  tests' stand-in), `core/DimensionTicker.java` (`tickInTurn`, `inTurn`,
  `forceInTurn`), `core/TickMetrics.java`, `SkeinCommands.java`, `Skein.java`,
  `SkeinConfig.java` (`general.adaptive`'s comment) -- every line.
- `SpeedeeVerification` on 1.21.1, 1.21.11 and 26.2 NeoForge.
- `bench/leg.py`, `bench/ab.py`, `bench/run.py`: `--cpus` runs the server under
  `taskset`, and `--skein-threads` sets Skein's `threadCount` (0 for its own
  default).
