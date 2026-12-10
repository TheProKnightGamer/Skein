# Skein against Async -- 2026-10-23

[Async](https://modrinth.com/mod/async) (AxalotL and others, GPL-3.0, alpha) is
the other server-side threading mod for these versions. It describes itself as
entity multi-threading: it ticks a level's entities in parallel, one task per
entity, after making what entities share thread-safe -- from its mixin list,
fastutil collections, entity sections and lookups, the random source, brains and
goal selectors -- and synchronising the rest. Items, experience orbs and TNT tick
on the main thread by default. Spawning and random ticks have switches of their
own; nothing else is threaded. Skein threads entities, block entities, random and
scheduled ticks and the chunk walks, by splitting a level into cells and parking
whatever crosses a cell's edge, and ticks dimensions side by side.

So the question has two halves: on entities, Async's own ground, how the two
compare; and on a whole server, what the rest is worth.

## How it was measured

`bench/ab.py --rival` (see `bench/README.md`): per scenario and repetition, a
vanilla leg, a Skein leg and a leg of vanilla plus Async, one after another, three
repetitions. Both mods get 8 worker threads (Skein's bench `threadCount`, Async's
`maxThreads`, in `bench/rivals/`); everything else is each mod's default.

- 26.2 NeoForge 26.2.0.88: Skein at commit 7956daa (`26.2-neoforge-q3.jar`) and
  Async 0.2.5+alpha-26.2.
- 1.21.1 NeoForge: Skein at the same commit (`1.21.1-neoforge-q4.jar`) and Async
  0.2.0+alpha-1.21.1.

The scenarios are the bench's: `entities` is 1440 animals (a villager in each
pen of ten) over 24x24 chunks; `mixed` adds 576 hoppers, a 32x32 random-tick farm
and 480 animals in the nether; `quiet` is nine players with a small farm, pen and
hopper rings each; `idle` is two players at view distance 10 with almost nothing
around them. Every leg's checks passed for both mods: entity counts unchanged,
every hopper item conserved.

The machine was busy. The 1-minute load average before a leg was a median of 19
for 26.2 (9 to 24) and 12 for 1.21.1 (7 to 25), on 28 hardware threads, and the
bench runs at nice 10, so its threads were preempted often; one vanilla `mixed`
leg was lost when the machine ran out of memory and was rerun later. Single legs
moved by up to 2x. Read the per-repetition ratios, which compare legs a few minutes
apart, rather than the absolute times.

## Results

### 26.2

| scenario | vanilla ms | Skein ms | Async ms | Skein / Async, per repetition | over vanilla: Skein / Async | CPU ms per tick: vanilla / Skein / Async |
| --- | --- | --- | --- | --- | --- | --- |
| `entities` | 39.4 | 12.1 | 11.9 | **1.02** (0.93, 1.02, 1.15) | 3.25x / 3.30x | 41.0 / 49.1 / 45.4 |
| `mixed` | 46.7 | 17.7 | 41.8 | **0.41** (0.62, 0.41, 0.41) | 3.21x / 1.38x | 49.6 / 87.1 / 79.7 |
| `quiet` | 8.5 | 4.6 | 4.2 | **1.00** (0.98, 1.00, 1.27) | 1.46x / 1.45x | 7.8 / 10.8 / 9.3 |
| `idle` | 5.0 | 2.8 | 3.3 | **0.81** (0.77, 0.84, 0.81) | 1.34x / 1.09x | 4.4 / 5.8 / 5.2 |

### 1.21.1

| scenario | vanilla ms | Skein ms | Async ms | Skein / Async, per repetition | over vanilla: Skein / Async | CPU ms per tick: vanilla / Skein / Async |
| --- | --- | --- | --- | --- | --- | --- |
| `entities` | 26.6 | 9.5 | 10.8 | **0.88** (0.87, 0.88, 0.88) | 2.90x / 2.56x | 29.8 / 41.2 / 58.8 |
| `mixed` | 46.1 | 12.8 | 17.2 | **0.77** (0.77, 0.68, 0.95) | 3.48x / 2.67x | 48.3 / 63.0 / 103.2 |
| `quiet` | 6.0 | 3.6 | 3.0 | **1.21** (1.21, 1.39, 1.16) | 1.49x / 1.99x | 8.5 / 10.3 / 11.1 |
| `idle` | 3.3 | 2.3 | 2.2 | **0.96** (0.96, 1.10, 0.94) | 1.43x / 1.50x | 5.5 / 6.4 / 7.2 |

Below 1 in the ratio column, Skein's tick was the shorter.

## What the numbers say

- **Entities alone: about even.** On 26.2 the two are level (3.25x and 3.30x
  over vanilla); on 1.21.1 Skein's tick is 12% shorter and uses 30% less CPU
  than Async's (41 against 59 ms per tick). Both keep every entity check.
- **A whole server: Skein.** `mixed` has random ticks, hoppers and a second busy
  dimension besides the animals, and Async threads none of them: Skein's tick
  is 2.4x shorter on 26.2 and 1.3x on 1.21.1. Async's 1.21.1 build does better
  here than its 26.2 one, most likely because of how it runs the chunk loop
  (below): the farm's random ticks are in that loop.
- **Quiet servers: close, with one asterisk.** On 26.2 the two are level on
  `quiet` and Skein is ahead on `idle`. On 1.21.1 Async is ahead on `quiet`
  (Skein's tick 1.2x Async's), and that comes from its default of
  `enableAsyncSpawn = true` in 0.2.0, which does not do the same work inside the
  tick. Its chunk loop -- natural spawning and every chunk's `tickChunk`, which is
  random ticks, lightning and snow and ice -- is handed to its pool with
  `CompletableFuture.runAsync` and the future dropped, so the tick returns without
  waiting for it and the next tick starts while it may still be running (read
  from `ServerChunkCacheMixin.tickChunksSpawn` in its jar). That loop is a large
  share of a quiet tick, and a tick that stops waiting for it is shorter. One
  pair with the switch off (load 15-37, so a single observation): Skein 6.1 ms,
  Async 7.4 ms. 0.2.5 on 26.2 has the switch off by default.
- **CPU.** Both cost more CPU than vanilla on every scenario, as any pool does.
  On 26.2 Async used 8-14% less than Skein; on 1.21.1 it used more on every
  scenario, 43% and 64% more on `entities` and `mixed`.

## Async's experimental random ticks

0.2.5's `enableAsyncRandomTicks` is marked experimental, and it does not survive
the bench: all six legs with it on (`mixed` and `random` on 26.2, three each) lost
the server before measuring. The crash report kept from the last one is a
`NullPointerException` inside fastutil's `ReferenceOpenHashSet` iterator in
`ServerChunkCache.broadcastChangedChunks`, through Async's `ServerChunkCacheMixin`,
which is what the set of changed chunks being written from another thread while
the server thread walks it looks like.

## What it showed about Skein

On a busy machine the bench's entity pass was set by the slowest runner, not the
largest cell: the longest cell of a pass held the median cell's share of entities
and took three to five times as long over them (instrumented legs, load 30-40).
On the ordinary grid a crowd makes about one cell per runner, so nothing can take
up a preempted runner's slack; Async's one task per entity does not have that
problem.

A finer grid for crowds was tried and not kept: three offsets a third of a cell
apart instead of two, so nine passes of cells 96 blocks across instead of four of
128, and about sixteen cells a pass instead of twelve. The cells were smaller, but
the longest cell of a pass was still a median-sized one on a slow runner, and the
tick was no shorter. In an A/B against the build above on 26.2, four repetitions
(`bench/results/26.2-neoforge-ab-2026-10-23-finegrid.md`), the two `entities`
pairs measured at a load of 15 to 20 came out 1.29 and 1.06 (above 1, the fine
grid's tick was the longer) and the two such `mixed` pairs 1.04 and 1.04. The
other pairs each had a leg measured while the machine was swamped -- a load of 22
to 50, and in some of them Skein's adaptive switch moving whole phases to serial
-- and say nothing either way.

## Files

- `bench/results/26.2-neoforge-vs-async-2026-10-22.{md,json}`,
  `bench/results/1.21.1-neoforge-vs-async-2026-10-22.{md,json}`: the two
  summaries, with every leg's phase lines and CPU by thread group.
- `bench/rivals/`: the Async configs used (thread count, and the two switches).
- `bench/results/26.2-neoforge-ab-2026-10-23-finegrid.{md,json}`: the fine grid's
  A/B, with every leg's phase lines.
