# What the level's own thread still walked -- 2026-11-04

Asked: speed the mod up further. The light-load round had ended with what was
left of a quiet tick being vanilla's own work on the level's thread, and named
the chunk loop's spawn checks as the next place to look. Two of the three
changes this round made from the profiles were measured, found not to pay, and
taken out again; the third is kept, with a fix from a pull request.

## Where it went

`bench/leg.py --jfr-period-ms 1` (2 ms on `mixed`) on 1.21.1 NeoForge, Skein as
of 4b04a8d, one leg each. Shares of the server thread's samples:

| | idle | quiet | survival | mixed |
| --- | --- | --- | --- | --- |
| the chunk loop's checks of each chunk | 10.2% | 8.5% | 2.3% | 6.7% |
| the ticket purge (`purgeStaleTickets`) | 6.8% | 7.8% | 5.1% | 3.2% |
| parked lookup tickets, added at the barriers | -- | -- | -- | 6.4% |

The chunk loop's checks are four lookups vanilla makes before it spawns in or
random-ticks each ticking chunk -- whether its entities tick, whether a player
is near enough, whether its tickets force it to tick, whether it ticks blocks --
each in a map the size of the loaded area. The purge goes through every chunk
position's tickets every tick for the ones past their timeout.

On `mixed` the server thread was busy 10.1 ms of each 10.7 ms tick while each
worker did 5.4 ms, so there it is the level's own thread that sets the tick
time. A sixteenth of it was adding the lookup tickets the workers had parked:
the one-tick ticket a chunk lookup leaves, which a worker cannot add itself.

## Kept

1. **Lookup tickets once per purge** (every line; `LookupTicketMixin`,
   `core/LookupTickets.java`). A worker's lookup that misses its own chunk cache
   parks the ticket vanilla's lookup would have added, and the level's thread
   adds it at the barrier. Several workers, pass after pass, park the same
   ticket. Adding one that went in since the last purge changes nothing in
   vanilla -- on 1.20.1 and 1.21.1 the set already holds an equal ticket and its
   created tick is set to the counter it already has; on 1.21.11 and 26.2 the
   list holds it and its countdown is reset to the value it was just reset to --
   so each one after the first is dropped. The first still goes in, at the same
   point in the drain. 1.20.1 and 1.21.1 count purges by vanilla's own ticket
   counter; 1.21.11 and 26.2 keep none, so the purge's first instruction keeps
   one there, and if that hook does not land every ticket is added as before.
2. **Dedicated servers and client-only classes** (every line; GitHub pull
   request #1, by JacyKu). At startup Skein asks each block class whether it
   overrides the methods entities react to (`SkeinConfig.overrides`), and
   asking resolves every type in the class's method signatures. A block whose
   methods name a client-only class -- Create's track block names `PoseStack` --
   makes the loader's dist cleaner throw a plain `RuntimeException` on a
   dedicated server where that class is on the classpath, and only
   `LinkageError` and `TypeNotPresentException` were caught: the server stopped
   during startup. It is caught now, here and in the two other probes that look
   methods up on other mods' classes (`CollisionQueries`, and `ChunkScan` on
   1.20.1 and 1.21.1), and such a class is treated as one that reacts, as
   before. A dedicated server with Create 6.0.10 alone booted with the old jar
   and the new one alike: the error needs the client class to be on the
   server's classpath, as it was on the reporter's.

## Tried, and taken out

- **A ticket purge that opens only the sets that can time out.** Every set
  that gains or loses a ticket passes through `getTickets`, so its position
  was watched from then on, and the purge, still visiting every position in
  the map's order, opened only the watched ones -- the same tickets expiring in
  the same order, unlike Lithium's off-by-default version, which visits only
  the watched positions. It passed the in-game suite on all three lines and
  measured nothing. Profiled, the purge had never been the walk: of its 7.8% on
  `quiet`, 4.2% was the chunk-level tracker's update and 1.7% the ticking
  tracker's, both for tickets that really do expire every tick -- the lookup
  tickets -- and 1.2% removing them. Passing over the sets that cannot time out
  had been about 0.7%, and the watch's own lookups cost 3%.
- **The chunk loop's checks answered by the chunk walk.** The walk that finds
  each holder's ticking chunk on the pool asked each chunk the loop's four
  checks too and left the answers on it, and the loop took them where it would
  have asked (93,610 answers in the suite, every one the same as the check
  asked live). The checks left the level's thread -- 8.5% of `quiet` became
  2.9% -- but its own share of the walk's batch went from 6.3% to 10.6%, and
  the workers spent 0.2-0.6 ms more per tick on the same lookups, which miss
  the cache there too. With both of these and the kept change, against
  4b04a8d, three pairs each, machine load 6-11:

  | scenario | median pair ratio | pairs | CPU ratio |
  | --- | --- | --- | --- |
  | idle | 0.93 | 0.93, 0.93, 1.05 | 1.04 |
  | quiet | 0.98 | 0.96, 1.01, 0.98 | 1.08 |
  | survival | 1.01 | 1.01, 1.01, 1.08 | 1.04 |
  | entities | 1.00 | 1.03, 1.00, 0.94 | 1.00 |
  | mixed | 0.98 | 0.96, 0.99, 0.98 | 1.00 |

  More CPU on every quiet scenario, for a tick time inside the bench's noise
  (`bench/results/1.21.1-neoforge-ab-2026-11-04-level-thread-all.md`).

## Results

`bench/ab.py`, 1.21.1 NeoForge, 4b04a8d against the kept change, three pairs
per scenario in alternating order, eight workers, machine load 2-5
(`bench/results/1.21.1-neoforge-ab-2026-11-05-lookup-tickets.md`):

| scenario | 4b04a8d ms | this round | median pair ratio | pairs | CPU per tick | CPU ratio |
| --- | --- | --- | --- | --- | --- | --- |
| idle | 1.23 | 1.51 | 1.12 | 1.12, 1.07, 1.46 | 3.51 / 4.18 ms | 1.06 |
| quiet | 2.09 | 2.10 | 1.00 | 0.87, 1.00, 1.04 | 6.77 / 6.65 ms | 0.98 |
| entities | 5.72 | 5.76 | 1.01 | 0.97, 1.01, 1.01 | 24.7 / 25.3 ms | 1.00 |
| mixed | 8.67 | 7.95 | **0.92** | 1.07, 0.92, 0.89 | 42.4 / 40.3 ms | 0.93 |

On `mixed`, where the level's thread is what sets the tick, the tick is 8%
shorter for 7% less CPU. `quiet` and `entities` are where they were.

`idle` is a tick of about 1.3 ms in which the adaptive governor's choices are
most of the variance. One leg of each build profiled (`--jfr-period-ms 1`) put
the dropped repeats at 0.2% of the server thread, and the two legs came out the
other way round: 1.80 ms the old build, 1.20 ms the new. What differed between
them was which phases ran on the pool -- in one the random ticks on the pool and
the entities serial, in the other the reverse, the entities' serial figure
standing at 18.3 ms after one probe against 0.3 ms on the pool. Each probe
replaces the other path's figure with a single sample, so one slow sample
decides that phase for up to two minutes. That is for the next round.

A first run of this comparison, on 2026-11-04 at load 6-10, was cut short when
the machine restarted, and is not used.

## Verification

- Every line builds, and `coreTest` passes on every line.
- The in-game suite with SpeeDeeEntity 1.0.3 passes on 1.21.1, 1.21.11 and
  26.2 NeoForge, with a new check: every parked lookup ticket dropped as a
  repeat was in its chunk's set already, at its level -- 9,520, 10,300 and
  8,565 of them over the stress run.
- Every line boots on its own dedicated server (`bench/bootcheck.py`): every
  hook applied (193 on both 1.20.1 lines, 197 on Forge 1.21.1, 207 on NeoForge
  1.21.1, 198 on Forge and 208 on NeoForge 1.21.11 and 26.2 -- one more than
  before there, the purge's count), no errors but the offline auth-key fetch,
  all six phases.
- 1.21.1 NeoForge with Create 6.0.10 on a dedicated server, before and after
  the client-class catch: both boot.

## Files

- `mixin/LookupTicketMixin.java` and `core/LookupTickets.java`, and the parked
  ticket in `mixin/ServerChunkCacheMixin.java` -- every line; on 1.21.11 and
  26.2 also `Hooks.Feature.LOOKUP_TICKETS` and `SkeinConfig.Live.lookupTicketsOnce`.
- `SkeinConfig.java` (`overrides`' catch) and `core/CollisionQueries.java` --
  every line; `core/ChunkScan.java` -- 1.20.1 and 1.21.1.
- `ChunkScanVerification` (1.21.1) and `TickingWalkVerification` (1.21.11,
  26.2) in the in-game suite; the READMEs; `bench/bootcheck.py --extra-config`.
