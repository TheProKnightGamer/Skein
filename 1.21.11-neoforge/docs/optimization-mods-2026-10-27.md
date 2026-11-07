# Optimisation mods beside Skein -- 2026-10-27

Asked: compatibility with all the major optimisation mods. Each was checked two
ways: by reading what its mixins change and what state it keeps, and by running
it beside Skein.

## How

- **Boot census** (`bench/bootcheck.py`), every line that has the mod: a
  dedicated server with Skein and a stack of optimisation mods, then the hook
  census (which of Skein's injections landed, what is switched off, which mod
  changed the class), the phases and the log.
- **Runtime** (`-PmodsTest`, 1.21.1 NeoForge, mods in `-PextraTestModsDir`):
  every in-level phase forced on, over fixtures that reach what such mods
  change: hoppers, decaying leaves and scheduled updates in three dimensions,
  512 moving items, 64 furnaces smelting in four cells (recipe lookups and
  caches), 64 mobs in pens (goals, paths, points of interest, sheep eating
  grass), merging experience orbs, and 512 dropped items in lattices 2.2 blocks
  apart. A run passes when no hook is missing, every phase ran in parallel,
  hoppers, furnaces and lattices conserved their items, no mob stopped ticking
  and no type was moved back to the main thread -- on top of the whole
  existing compatibility suite (collisions, explosions, chunk walks, entity
  tracking, ...).

Only jars already installed on this machine were run (CurseForge instances and
earlier test servers).

## Found and fixed

**Mods that widen how far dropped items merge.** Get It Together, Drops! grows
the box an item merges in to two blocks every way by default (up to 500), and
Staaaaaaaaaaaack to a block and a quarter sideways (up to 10). Skein's cluster
tier gives an item a reach of two blocks, so two items a little further apart
ran at the same instant and could both merge with the same third item.
`ItemMerging` now reads both mods' settings once a tick, before any level
ticks, and an item's reach is at least as far as they let it merge; a box wide
enough to cross a cell's margin files the item by it on the grid as well.

| lattice of 512 items 2.2 blocks apart | Get It Together, Drops! (defaults) |
| --- | --- |
| before | FAIL: 511 left; again, 508 left |
| after | PASS: all 512, in 96 stacks; twice |

Staaaaaaaaaaaack (tested at 2.5 blocks) also merges an item into a neighbour as
it joins, on the server thread, so this fixture did not race with it before the
fix either; with the fix it passes and its setting is read.

**Mods that thread the same work their own way.** Skein now stands down
entirely, says why in the log and in `/skein status`, and the server runs on:

- **Async** (NeoForge 1.21.1, 1.21.11, 26.2) ticks entities on threads of its
  own and by default runs the whole of spawning and random ticks on another,
  alongside the rest of the tick, and the thread that waits for its entities
  runs every dimension's chunk tasks while it waits. Before, both ran: Skein's
  entity phase wraps Async's redirect of the same loop, so the two took turns
  tick by tick, and Async's background thread wrote the level during Skein's
  passes.
- **DimThreads** (Forge 1.20.1) ticks each dimension on a thread of its own and
  rewrites redstone wire to do it. That took away a Skein hook and switched
  Skein off with a missing-hook warning; it now also says which mod and why.

With either, every feature is off, the ones that thread nothing included: the
collision index and projectile shortcuts are read on the assumption that no
other thread moves entities meanwhile. Async beside Skein on 1.21.1: PASS,
200 ticks with every feature off and nothing run in parallel. Booted beside
Async on 1.21.11 and 26.2 and DimThreads on Forge 1.20.1, Skein logs the reason,
`/skein status` shows it, and every phase is off.

## Ran beside Skein, nothing to fix

1.21.1 NeoForge, runtime, all phases in parallel, every check passed:

- Lithium 0.15.4, ModernFix 5.27.8, FerriteCore 7.0.3, ScalableLux 0.1.0.1,
  Noisium 2.7.0, Clumps 19.0.0.1, AI Improvements 0.5.3, Let Me Despawn 1.5.0,
  Get It Together, Drops! 1.4, Async Locator Refined 1.5.4, Fast Async World
  Save 2.6, Better Chunk Loading 5.4, Smooth Chunk 4.1, Chunk Sending 2.9,
  FastLeafDecay 35, Alternate Current 1.9.0, Packet Fixer 3.3.1, spark 1.10.124
  and Chunky 1.4.23, all at once (with Cupboard and Almanac).
- FastSuite 6.0.7, FastFurnace 9.0.1 and FastWorkbench 9.1.3 (with Placebo), in
  a run of their own with `-PnoFakePlayer`: Placebo syncs its data to every
  player that joins, and the entity-tracking check's fake player negotiates no
  mod's channels, so NeoForge refuses the packet. A real client that can join
  a server with Placebo has the channel.
- C2ME 0.4.0-alpha.0.106 with Lithium 0.15.3, FerriteCore, Noisium and
  ScalableLux (the chunk-generation server's set).
- Staaaaaaaaaaaack 1.8, with its merge distance at 2.5.

Boot census, every hook applied:

- 1.20.1 Forge: ModernFix 5.27.76, FerriteCore 6.0.1, Canary 0.3.3, Noisium
  2.3.0, Clumps 12.0.0.4, FastSuite 5.1.2, FastFurnace 8.0.2, FastWorkbench
  8.0.4, AI Improvements 0.5.2, Let Me Despawn 1.5.0, Get It Together, Drops!
  1.3, Fast Async World Save 2.6, Smooth Boot (Reloaded) 0.0.4, Chunk Sending
  2.8, Structure Layout Optimizer 1.0.11, spark 1.10.53, Chunky 1.3.146, Leaves
  Be Gone 8.0.0, Recipe Essentials 4.7, Connectivity 7.2, together; Radium
  0.12.4 on its own.
- 1.20.1 NeoForge: the same set without Structure Layout Optimizer, which asks
  for Forge 47.3.12 and so does not load on NeoForge 47.1.
- 1.21.11 NeoForge: Lithium 0.21.4, FerriteCore 8.2.0, ScalableLux 0.1.6,
  Noisium 2.8.4, Clumps 29.0.0.1, CrashExploitFixer 1.2.0.
- 26.2 NeoForge: Lithium 0.25.3, Clumps 26.2.1.

On 1.21.11 and 26.2 Lithium's own explosion block collection replaces vanilla's
ray loop, and Skein leaves that to it by design ("1 left to other mods";
explosion rays on the pool off). Everything else stays on.

What reading the code found safe: FastFurnace caches the recipe per furnace;
FastSuite's lookup builds its lists under a lock and matches on a pool of its
own; ModernFix rebuilds block-state caches under a lock with a volatile flag,
and its off-thread block-entity detector (`blockentity_incorrect_thread`) is a
debug option, off by default, which would trip on any threaded server; Clumps
merges orbs inside vanilla's box; ScalableLux queues light changes under a lock
and hands off-thread ones to the chunk executor; AI Improvements only removes
goals and reads a trig table.

## Not run

Moonrise, ServerCore, Starlight (Forge 1.20.1), Saturn, Memory Leak Fix, Ksyxis,
and every mod on Forge 1.21.1, 1.21.11 and 26.2: no copy was installed here, and
jars fetched for this were not run. From their mixins alone: Moonrise replaces
the chunk system and overwrites methods where Skein wraps calls inside the
vanilla body (`ServerChunkCache.getChunk`, `ChunkMap` saving and unloading,
`PoiManager` queries), so expect missing hooks; ServerCore rewrites the chunk
tick loop where Skein's random-tick and spawning hooks sit.

## Files

- `core/ItemMerging.java`; `core/ClusterPass.java` (`reachOf`),
  `core/EntityTicker.java` (`reachBeyondMargin`), `core/DimensionTicker.java`
  (`tickLevels` reads the settings) -- every line.
- `core/SkeinCompat.java` (`rival`), `SkeinConfig.java` (`refresh`),
  `Skein.java`, `SkeinCommands.java` -- every line.
- 1.21.1 NeoForge only: `ModsVerification`, and in the suite
  `SuperChunkVerification` (shared fixtures), `SpeedeeVerification`
  (`-PmodsTest` runs without SpeeDeeEntity), `TrackingVerification`
  (`-PnoFakePlayer`), `CollisionVerification` (twenty different items, so a mod
  that merges items as they join does not fold them into one),
  `ExplosionRaysVerification` (a level source that is not vanilla's, as
  C2ME's), `ChunkScanVerification` (fewer save sweeps checked when the fixtures
  keep chunks unsaved).
