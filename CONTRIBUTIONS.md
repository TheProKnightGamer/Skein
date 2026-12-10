# Contributions

People outside the project who have sent code, bug reports or suggestions, and what came of each.
Thank you all. Every fix listed here is carried into every version folder, and a check run before
each release confirms it is still there.

| When | Who | Where | What | Outcome | In release |
|---|---|---|---|---|---|
| 2026-11-01 | JacyKu | [GitHub pull request #1](https://github.com/TheProKnightGamer/Skein/pull/1) | Dedicated servers with client classes on the classpath crashed at startup: the block-override scan resolved client-only types (PoseStack), and NeoForge's dist cleaner throws a plain RuntimeException that was not caught. | Merged on GitHub (1e569d0). The same catch went into all eight lines, plus two similar lookups (CollisionQueries, ChunkScan). | 1.2.0 |
| 2026-11-17 | OverClockedLED | [GitHub issue #2](https://github.com/TheProKnightGamer/Skein/issues/2) | Integrated server hang on Forge 1.20.1 while pregenerating with Chunky and FastChunkGen, in a large pack. The log also shows the overworld dropping to serial ticking after a ClassCastException in mob spawning. | Fixed after 1.2.0: the spawn planner on the worker threads no longer casts level.getRandom() to Skein's own random; in that pack another mod hands non-server threads a different random there, the cast threw, and the overworld fell back to serial ticking. The hang itself: the server thread was waiting inside FastChunkGen's chunk wait for a chunk that Snow! Real Magic's block entity asked for while loading, with every Skein worker and every FastChunkGen worker idle; not reproduced here. | next |

Version folders checked: 1.20.1-forge, 1.20.1-neoforge, 1.21.1-forge, 1.21.1-neoforge, 1.21.11-forge, 1.21.11-neoforge, 26.2-forge, 26.2-neoforge, 26.3-forge, 26.3-neoforge.
