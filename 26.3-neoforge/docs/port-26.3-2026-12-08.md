# Porting Skein to Minecraft 26.3 — 2026-12-08

Both 26.3 lines (`26.3-neoforge`, `26.3-forge`) were made from the 26.2 lines
as they stood after 1.2.0. That includes the ordered cells and the fix for
[issue #2](https://github.com/TheProKnightGamer/Skein/issues/2). Features,
config keys, their meanings and the `/skein` commands are the same as on 26.2,
and the config file is still `config/skein-common.toml`.

## Toolchain

| | 26.2 | 26.3 |
| --- | --- | --- |
| Minecraft | 26.2 | 26.3 (release, unobfuscated) |
| NeoForge | 26.2.0.88 | 26.3.0.119 (FML 12.0.17) |
| Forge | 65.1.3 | 66.1.11 |
| Gradle, plugins, Java | as 26.2 | unchanged: ModDevGradle 2.0.147 / Gradle 9.6.0, ForgeGradle 7 / Gradle 9.5.0, Java 25 |

## What broke, and the fix

The compile errors and `tools/validate_mixins.py` (against the 26.3 game jar
plus the loader's own jar) found these, all now fixed:

- **`ServerChunkCache.tickChunks(ProfilerFiller, long)` lost its `long`.**
  Inhabited time is counted by the chunk itself now
  (`LevelChunk.incrementInhabitedTime()`). The random-tick, spawn-loop and
  census hooks target `tickChunks(ProfilerFiller)`.
- **`NaturalSpawner.createState` takes the level instead of an entity list.**
  The census hook and the census marker now take a `ServerLevel` and pass
  `level.getAllEntities()` on to the census as before. The marker's old
  parameter list compiled and passed the validator (which does not check
  `@Inject` handler parameters), and was caught only when the game booted.
- **A biome's spawn settings are an environment attribute.**
  `Biome.getMobSettings()` and `NaturalSpawner.getRoughBiome` are gone. Vanilla
  reads `EnvironmentAttributes.NATURAL_MOB_SPAWNS` at the position, at full
  biome resolution (the zoomed biome, not the noise biome the chunk stores).
  The census on the pool reads it the same way. The positional reader keeps no
  per-position cache. Its only shared state is the timeline layers' per-tick
  argument cache, the same as 26.2's other attributes.
- **`SpawnerData` has an `IntProvider count`** instead of `minCount`/`maxCount`.
  The spawn plan draws the group size with `count().sample(random)`, as vanilla
  does.
- **`SpawnPredicate` and `SpawnState.canSpawn` take the level.** The invoker
  follows.
- **`AbortableIterationConsumer.Continuation` is now `net.minecraft.util.Continuation`.**
- **`RedStoneWireBlock` is `RedstoneWireBlock`.** The mixin was renamed with
  it. Its methods are instruction for instruction the same.
- **NeoForge dropped its cached level array.** `tickChildren` walks
  `getAllLevels()` directly, and per-dimension tick times live in
  `perDimensionTickTimes`. On NeoForge the dimension hook wraps that call.
  Forge 26.3 still has `getWorldArray()` and `perWorldTickTimes`, so its hook
  is the 26.2 one.
- **FML 12 renamed the config types.** `COMMON` is now `LOCAL` (still
  `config/`, still not synced to clients). The config is registered as
  `LOCAL` under its old file name, so a server moving up keeps its settings.
  Forge kept `COMMON`.
- **Villagers level up inside the trade.** 26.3 removed the flag that the
  villager's next tick acted on (`increaseProfessionLevelOnUpdate`). Levelling
  up now happens in `rewardTradeXp`, on the server thread, before the levels
  tick. `VillagerMixin` keeps only the other case it pins: a villager whose
  trades are still to be rolled.
- Test code only: movement packets carry a `VecDelta`, the position sync
  carries a `PositionPath`, and `setInvulnerable` is `setPermanentlyInvulnerable`.

## Checked and unchanged

A bytecode diff of every vanilla method a Skein hook targets, 26.2 against
26.3, found 34 changed methods on NeoForge and 25 on Forge. Beyond the ones
above:

- **`ServerEntity.sendChanges`**, which Skein runs on the pool, gained
  stepped movement interpolation. Its new state (`InterpolationTracker`) is the
  entity's own, or a stateless no-op shared by entities that do not
  interpolate. Passenger packets now go to every tracking player instead of a
  filtered set. Nothing reaches outside the entity.
- **`ServerLevel.tick`** ends with `RandomState.garbageCollect()`, which takes
  the random state's own lock. Each dimension has its own random state.
- **`Entity.handlePortal`** moved the destination check into
  `teleportToPortalDestination`. Skein's hook still parks the whole call.
- **Pistons** move entities that `canSimulateMovement()` (players, and now
  others) and know a new `IGNORE_ENTITY` push reaction. Skein's hooks wrap the
  same calls as before.
- **Redstone torches** call `setBlockAndUpdate`, **explosions** call
  `pushFromExplosion` and check team damage, and **primed TNT** marks itself for
  precise position sync on a collision. All of this is per-entity state or
  falls under calls Skein already handles.
- No new mutable static fields in `net.minecraft.world` or `server`. One static
  went away (`SulfurSpikeBlock.MAX_GROWING_LENGTH`).
- New content (the cushion, shelf mushrooms, straw beds, path blocks) adds no
  ticking logic with a reach beyond the 32-block margin.

## Verification

`tools/validate_mixins.py` against the 26.3 game jar plus the loader's jar:
363 checks, 0 problems on NeoForge; 348 checks, 0 problems on Forge. `coreTest`
passes on both.

**In-game suite (NeoForge, `runSpeedeeTest`).** `Skein: 208 hooks checked,
0 missing`. Every verification in the suite passed. The NeoForge 26.3 build
has no SpeeDeeEntity or Lithium to test against, so the suite ran on Skein
alone. Its first run caught the census marker's old parameter list (see
above).

**10-minute soak, NeoForge** (`tools/soak.py`, 624 s wall). The world and
the checks are the ones in the 26.2 report: 606 closed hopper rings (2424
hoppers) across both dimensions, 800 tagged invulnerable animals,
`random_tick_speed 100`, mob spawning off.

| check | start | end |
| --- | --- | --- |
| tagged animals, overworld | 640 | 640 |
| tagged animals, nether | 160 | 160 |
| items in hopper rings | 41344 | 41344 |
| exceptions / ERROR lines | | 0 |
| "refused to load chunk" / "wrong thread" | | 0 / 0 |
| "Can't keep up" | | 1, during the scripted build |

Loose items fell from 626 to 155 by despawning, as on 26.2.

`/skein status`, ten samples 60 s apart. The Forge soak and a compile of the
eight older lines ran on the same machine at the same time, so these numbers
are noisier than 26.2's and are not a comparison:

| phase | overlap |
| --- | --- |
| dimensions | 1.55x - 1.97x |
| random ticks | 1.58x - 3.47x |
| entities | 1.82x - 2.99x |
| block entities | 0.37x - 3.78x (the adaptive governor ran it serially in 5 of 10 samples) |

`/neoforge tps` overall: 5.7 - 17.0 ms/tick.

**10-minute soak, Forge** (623 s wall). Dedicated server from the official
Forge 66.1.11 installer, the same world and checks. Forge has no in-game suite
task, so the soak's boot line is the hook check: `Skein: 198 hooks checked,
0 missing`. The 10 fewer than NeoForge are the NeoForge-only hooks. The two
lines differ by the same hooks they did on 26.2.

| check | start | end |
| --- | --- | --- |
| tagged animals, overworld | 640 | 640 |
| tagged animals, nether | 160 | 160 |
| items in hopper rings | 41344 | 41344 |
| exceptions / ERROR lines | | 0 |
| "refused to load chunk" / "wrong thread" | | 0 / 0 |
| "Can't keep up" | | 1, during the scripted build |

Overlap, same caveat as above: dimensions 1.50x - 1.96x, random ticks
1.53x - 3.28x, entities 1.86x - 3.30x, block entities 1.41x - 3.79x (serial
in 3 of 10 samples). `/forge tps` overall: 6.0 - 15.1 ms/tick.

## Not done

- No benchmark against 26.2. The soak numbers above came from a shared,
  busy machine.
- No Lithium or SpeeDeeEntity test: neither has a 26.3 build yet.
- No 26.3 jars uploaded to CurseForge or GitHub.
