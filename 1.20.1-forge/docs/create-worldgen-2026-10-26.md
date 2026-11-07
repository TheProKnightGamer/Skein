# Create's lock and world generation -- 2026-10-26

Reported: a singleplayer world with Create and SuperChunk stopped ticking for
good (ModernFix: "A single server tick has taken 87093, more than 40000
milliseconds"). Its thread dump:

```
"Server thread" TIMED_WAITING
    at net.minecraft.server.level.ServerChunkCache.getChunk
    at net.minecraft.world.level.Level.getBlockState
    at com.simibubi.create.content.kinetics.RotationPropagator.findConnectedNeighbour
    at com.simibubi.create.content.kinetics.RotationPropagator.wrapMethod$...$skein$handleAdded
    at com.simibubi.create.content.kinetics.transmission.sequencer.SequencedGearshiftBlockEntity.tick

"c2me-worker-6" BLOCKED on java.lang.Object@397572aa owned by "Server thread"
    at com.simibubi.create.content.redstone.link.RedstoneLinkNetworkHandler$Frequency.wrapMethod$...$skein$of
    at com.simibubi.create.content.redstone.link.LinkBehaviour.read
    at net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.placeInWorld
```

## What happened

Two orders of the same two things:

- A rotation walk holds `CreateCompat.LOCK` from start to finish, and reads the
  block beside each member. A sequenced gearshift's walk reached a member at
  the edge of the loaded area; the block beside it was in a chunk that was not
  loaded, so the read loaded it -- generating it -- while the walk still held the
  lock.
- World generation runs on threads of its own (vanilla's `worldgen`, SuperChunk's
  and C2ME's `c2me-worker-N`). Placing a structure loads its block entities
  there, and a redstone link's looks up its two frequencies as it loads:
  `Frequency.of`, which Skein had put under the same lock.

The generating thread waited for the walk to let go of the lock, and the walk
waited for the chunk. No parallel pass is needed for it -- the walk was on
the server thread, loading a chunk the way vanilla does -- and neither is
SuperChunk: vanilla's chunk system ends the same way.

`Frequency.of` is the only place world generation reaches one of Skein's
Create locks. That is from following Create's calls back from every locked
method, in Create 6.0.10 (1.21.1) and 6.0.8 (1.20.1), to anything a block
entity's loading, a codec or a block's shape update runs. The other caller
found is a train schedule's redstone-link condition, read from NBT, which ends
in the same `Frequency.of`.

## What changed

The frequency table has `CreateCompat.FREQUENCY_LOCK`, held only for the
lookup. `Frequency.of` interns into an `IdentityHashMap` and builds a
`Frequency` from the stack; it waits on nothing and takes no other lock, so
holding it beside `LOCK`, in either order, cannot deadlock. Two generation
threads interning at once -- possible in vanilla Create as well -- are still
kept apart.

## Test

`-PcreateWorldgenTest` (1.21.1 NeoForge, with Create in `-PextraTestModsDir`):
a flat void-biome world with a structure of four redstone links in every
chunk (`src/compatTestCreate`). The server thread holds `CreateCompat.LOCK`, as a
walk does, and asks for eight chunks nobody has generated. A watchdog dumps
the threads and fails the run if any of them takes longer than 45 seconds.

| | chunk system | result |
| --- | --- | --- |
| before (frequencies under `LOCK`) | vanilla | FAIL: `worldgen` BLOCKED in `skein$of`, owned by "Server thread" |
| before | SuperChunk 0.4.1 | FAIL: `c2me-worker-1` BLOCKED in `skein$of`, owned by "Server thread" |
| after | vanilla | PASS: 8 chunks, 35 links, 600 lookups on `worldgen` meanwhile |
| after | SuperChunk 0.4.1 | PASS: 8 chunks, 35 links, 600 lookups on `c2me-worker-N` meanwhile |

The two failures are the reported dump, frame for frame.

## Files

- `core/CreateCompat.java`: `FREQUENCY_LOCK`, and why nothing generation
  reaches may take `LOCK`.
- `mixin/compat/CreateFrequencyMixin.java`: the lookup under its own lock.
- README: the Create entry under "Mods Skein makes room for".
- 1.21.1 NeoForge only: `CreateWorldgenVerification`, `CreateFrequencyProbeMixin`
  and `src/compatTestCreate` (the structure, and `create_links.py`, which writes
  its NBT).
