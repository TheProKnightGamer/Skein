package com.theproknightgamer.skein.core;

import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.SkeinConfig;
import com.theproknightgamer.skein.mixin.LocalMobCapCalculatorAccessor;
import com.theproknightgamer.skein.mixin.MobCountsInvoker;
import com.theproknightgamer.skein.mixin.NaturalSpawnerInvoker;
import com.theproknightgamer.skein.mixin.SpawnStateInvoker;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.Util;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.SpawnGroupData;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.event.ForgeEventFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Natural spawning, with the half that only reads the world on the pool.
 *
 * <p>Each tick the spawner visits every chunk near a player, in a shuffled
 * order, and for each mob category still under its cap there walks a few
 * random positions and asks each one a string of questions: is the nearest
 * player at the right distance, which mobs do the biome and the structures
 * here offer, are the blocks and the light right for this one, would it fit.
 * Nearly every position fails one of them. Only a position that passes them
 * all leads to a mob being created, checked against the entities already
 * there, finalized and added. Profiled with nine players on generated terrain
 * and spawning on, the questions were 28% of the level thread's time under
 * Skein; creating and adding the mobs was too little to measure.
 *
 * <p>The questions read blocks, light, biomes, structure references and the
 * players, and nothing the loop itself writes, so they are asked first, for
 * every chunk at once, on the pool. Each chunk and category gets a plan: the
 * positions that passed, in the order they were tried, in the spawner's own
 * groups. Then the level thread goes through the chunks in vanilla's shuffled
 * order and, at each one's turn, does exactly what vanilla does with each
 * position that reached the end of the questions: the cap, the spawn cost,
 * the mob, its own placement checks, {@code finalizeSpawn}, the add, and the
 * group and cluster limits. Everything that depends on what spawned earlier
 * in the loop -- the local caps, the spawn potential, a mob now standing in
 * the way -- is decided where vanilla decides it.
 *
 * <p>Only the categories under their caps when the loop begins are planned:
 * the level's and the local one, which 1.21.1 checks together. Counts only
 * rise during the loop, so one that is full then is full at its turn too. The workers tell which those are from the census's own
 * counts and player lists, read but not written; the level thread then makes
 * vanilla's cap check at each one's turn as usual, and whatever the workers
 * left unplanned that the check lets through -- only possible if another mod
 * changed how caps are counted -- gets vanilla's own attempt there and then.
 *
 * <p>What a plan cannot see is a spawn earlier in the same loop changing the
 * answer to one of its questions. None of vanilla's can: they are about
 * blocks, light and structures, and the one about entities,
 * {@code noCollision}, only counts the ones that can be collided with --
 * boats, minecarts, shulkers -- which natural spawning never makes. The check
 * that does look at mobs, {@code checkSpawnObstruction}, is in the level
 * thread's half.
 *
 * <p>The random draws in a plan are its thread's own, as everywhere in a
 * parallel pass, so which positions are tried is not the sequence vanilla's
 * source would have produced, but it has the same distribution.
 *
 * <p>A plan that throws -- a structure reference into a chunk that is not in
 * memory, which a worker may not load -- leaves that chunk and category to
 * vanilla: at its turn, the unchanged vanilla attempt runs on the level
 * thread.
 *
 * <p>The census before the loop, {@code createState}, is split the same way:
 * see {@link #census}.
 */
public final class NaturalSpawns {
    private NaturalSpawns() {}

    private static final int IDLE = 0;
    /** The order is known; nothing has spawned yet this tick. */
    private static final int OPEN = 1;
    /** Planned: every spawn this tick commits a plan. */
    private static final int PLANNED = 2;
    /** Vanilla's loop, unchanged, for the rest of this tick. */
    private static final int VANILLA = 3;

    /** A few chunks to a slice: one is several categories' worth of block and biome reads. */
    private static final int MIN_SLICE = 4;

    /** {@code NaturalSpawner.MAGIC_NUMBER}: a level's cap is this many chunks' worth per spawnable chunk. */
    private static final int MAGIC_NUMBER = 289;

    /**
     * Below this many entities the census stays on the level-owning thread. It
     * costs about a microsecond and a quarter an entity, so a small server's
     * census is well under a millisecond, and handing that out saved a fraction
     * of it in wall time for the price of waking the pool every tick: on the
     * bench's two-player server, more CPU for nothing anyone could see. Tests
     * lower it.
     */
    public static volatile int minCensusEntities = 1024;

    private static boolean eligible(ServerLevel level) {
        return Skein.pool() != null
                && SkeinConfig.Live.enabled
                && SkeinConfig.Live.spawning
                && level.getRandom() instanceof SkeinRandom
                && !TickContext.deferring()
                && !DimensionTicker.isQuarantined(level)
                && SkeinCompat.allows(TickMetrics.Phase.SPAWNING)
                && level.getServer().getProfiler() instanceof InactiveProfiler;
    }

    /** Vanilla's {@code canSpawn} on the local caps, reading the census's counts without filling its cache. */
    private static boolean underCap(List<ServerPlayer> players, Map<ServerPlayer, ?> counts, MobCategory category) {
        for (int i = 0; i < players.size(); i++) {
            Object mine = counts.get(players.get(i));
            if (mine == null || ((MobCountsInvoker) mine).skein$canSpawn(category)) {
                return true;
            }
        }
        return false;
    }

    /** One level's spawn loop. Lives on its chunk source and is reused every tick. */
    public static final class Loop {
        private int state = IDLE;
        private List<?> order = List.of();
        private NaturalSpawner.SpawnState spawnState;
        /** The categories {@code spawnForChunk} offers this tick, from its three switches, in its order. */
        private final List<MobCategory> categories = new ArrayList<>();
        private boolean friendlies;
        private boolean monsters;
        private boolean persistent;
        private int width;
        /** The index in {@link #order} of the first chunk planned. */
        private int from;
        /** Where to look for the next chunk vanilla spawns in. */
        private int cursor;
        /** The plan for chunk {@code from + i} is at {@code i}; kept, with what is in it, for the next tick. */
        private ChunkPlan[] plans = new ChunkPlan[0];
        private int planned;
        private boolean timed;
        private long started;
        private long planWall;
        private long planWork;
        private int slices;
        private int attempts;
        private int deferred;
        private int leftToVanilla;

        /** Vanilla has shuffled this tick's chunks; the loop over them starts now. */
        public void begin(List<?> order) {
            this.order = order;
            this.state = OPEN;
            this.cursor = 0;
        }

        /**
         * One chunk's spawn, at its turn in the loop.
         *
         * @return false, having done nothing, to have vanilla spawn there
         */
        public boolean spawn(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                             boolean friendlies, boolean monsters, boolean persistent) {
            if (this.state == OPEN) {
                open(level, chunk, state, friendlies, monsters, persistent);
            }
            if (this.state != PLANNED || state != this.spawnState || friendlies != this.friendlies
                    || monsters != this.monsters || persistent != this.persistent) {
                return false;
            }
            int index = find(chunk);
            if (index < this.from) {
                return false;
            }
            commit(level, chunk, state, this.plans[index - this.from]);
            return true;
        }

        /** The loop is over: what it cost goes to the governor, and the chunks are let go. */
        public void end(ServerLevel level) {
            if (this.timed) {
                ((SkeinLevel) level).skein$governor().finish(TickMetrics.Phase.SPAWNING);
                if (this.state == PLANNED) {
                    long wall = Util.getNanos() - this.started;
                    TickMetrics.recordPhaseWall(TickMetrics.Phase.SPAWNING, wall);
                    TickMetrics.recordPhaseWork(TickMetrics.Phase.SPAWNING,
                            this.planWork + Math.max(0L, wall - this.planWall));
                    TickMetrics.recordPhase(TickMetrics.Phase.SPAWNING, 1, this.slices, this.attempts,
                            this.leftToVanilla, this.deferred);
                }
            }
            for (int i = 0; i < this.planned; i++) {
                this.plans[i].chunk = null;
                this.plans[i].players = null;
            }
            this.planned = 0;
            this.timed = false;
            this.state = IDLE;
            this.order = List.of();
            this.spawnState = null;
            this.categories.clear();
        }

        private void open(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                          boolean friendlies, boolean monsters, boolean persistent) {
            this.state = VANILLA;
            int at = find(chunk);
            boolean eligible = at >= 0 && eligible(level)
                    && this.order.size() - at >= SkeinConfig.Live.minSpawnChunks;
            this.timed = true;
            this.started = Util.getNanos();
            if (!((SkeinLevel) level).skein$governor().begin(TickMetrics.Phase.SPAWNING, eligible)) {
                return;
            }
            // find() moved past the chunk; its own turn is next.
            this.cursor = at;
            this.from = at;
            this.spawnState = state;
            this.friendlies = friendlies;
            this.monsters = monsters;
            this.persistent = persistent;
            this.categories.clear();
            for (MobCategory category : NaturalSpawnerInvoker.skein$spawningCategories()) {
                if ((friendlies || !category.isFriendly()) && (monsters || category.isFriendly())
                        && (persistent || !category.isPersistent())) {
                    this.categories.add(category);
                }
            }
            this.width = this.categories.size();
            this.slices = 0;
            this.attempts = 0;
            this.deferred = 0;
            this.leftToVanilla = 0;
            this.planWork = 0;
            this.planWall = 0;
            plan(level, state);
            this.state = PLANNED;
        }

        /** Every chunk from the first one spawned in, across the pool; whatever a plan parks is applied here afterwards. */
        private void plan(ServerLevel level, NaturalSpawner.SpawnState state) {
            int size = this.order.size() - this.from;
            if (this.plans.length < size) {
                ChunkPlan[] grown = Arrays.copyOf(this.plans, Math.max(size, this.plans.length * 2));
                for (int i = this.plans.length; i < grown.length; i++) {
                    grown[i] = new ChunkPlan();
                }
                this.plans = grown;
            }
            ChunkPlan[] plans = this.plans;
            int width = this.width;
            for (int i = 0; i < size; i++) {
                plans[i].reset(((ChunkScan.Entry) this.order.get(this.from + i)).skein$chunk(), width);
            }
            this.planned = size;

            LocalMobCapCalculatorAccessor caps =
                    (LocalMobCapCalculatorAccessor) ((SpawnStateInvoker) state).skein$localMobCaps();
            Long2ObjectMap<List<ServerPlayer>> players = caps.skein$playersNearChunk();
            Map<ServerPlayer, ?> counts = caps.skein$playerMobCounts();
            ChunkMap chunkMap = level.getChunkSource().chunkMap;
            // The workers ask the natural-spawn tracker which chunks have a
            // player near, which first applies any update it has queued. The
            // census has just done that on this thread; asking once more here
            // leaves nothing for a worker to apply.
            LevelChunk first = plans[0].chunk;
            players.putIfAbsent(first.getPos().toLong(), chunkMap.getPlayersCloseForSpawning(first.getPos()));
            List<MobCategory> categories = this.categories;
            boolean[] open = new boolean[width];
            for (int k = 0; k < width; k++) {
                MobCategory category = categories.get(k);
                open[k] = state.getMobCategoryCounts().getInt(category)
                        < category.getMaxInstancesPerChunk() * state.getSpawnableChunkCount() / MAGIC_NUMBER;
            }

            long start = Util.getNanos();
            SkeinPool pool = Skein.pool();
            int slice = Math.max(MIN_SLICE, size / (pool.size() * 4) + 1);
            int slices = (size + slice - 1) / slice;
            DeferredBuffer[] parked = new DeferredBuffer[slices];
            long[] nanos = new long[slices];
            pool.invokeAll(slices, index -> {
                long t0 = Util.getNanos();
                DeferredBuffer buffer = new DeferredBuffer();
                parked[index] = buffer;
                TickContext.State previous = TickContext.enter(level, true, buffer);
                try {
                    // This thread's own source, as SkeinRandom would hand it out. Not read
                    // through level.getRandom(): a mod that hands other threads their own
                    // random there returns something that is not ours (issue #2).
                    RandomSource random = TickContext.random();
                    StructureManager structures = level.structureManager();
                    ChunkGenerator generator = level.getChunkSource().getGenerator();
                    BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                    for (int i = index * slice, end = Math.min(size, i + slice); i < end; i++) {
                        plans[i].plan(level, chunkMap, players, counts, categories, open, random, structures,
                                generator, pos);
                    }
                } finally {
                    TickContext.exit(previous);
                    nanos[index] = Util.getNanos() - t0;
                }
            });
            this.planWall = Util.getNanos() - start;
            this.slices = slices;
            for (long n : nanos) {
                this.planWork += n;
            }
            for (DeferredBuffer buffer : parked) {
                if (buffer != null && !buffer.isEmpty()) {
                    this.deferred += buffer.size();
                    buffer.drain(level);
                }
            }
            // The player lists the workers made are the ones the cap checks
            // below would make, chunk by chunk, the first time they are asked.
            for (int i = 0; i < size; i++) {
                ChunkPlan plan = plans[i];
                this.attempts += plan.attempts;
                if (plan.players != null) {
                    players.putIfAbsent(plan.chunk.getPos().toLong(), plan.players);
                }
            }
        }

        private int find(LevelChunk chunk) {
            List<?> order = this.order;
            for (int i = this.cursor; i < order.size(); i++) {
                if (((ChunkScan.Entry) order.get(i)).skein$chunk() == chunk) {
                    this.cursor = i + 1;
                    return i;
                }
            }
            return -1;
        }

        /** Vanilla's {@code spawnForChunk}, at this chunk's turn, with each category's attempt taken from its plan. */
        private void commit(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state, ChunkPlan plan) {
            SpawnStateInvoker caps = (SpawnStateInvoker) state;
            ChunkPos pos = chunk.getPos();
            for (int k = 0; k < this.width; k++) {
                MobCategory category = this.categories.get(k);
                if (!caps.skein$canSpawnForCategory(category, pos)) {
                    continue;
                }
                Attempt attempt = plan.planned(k);
                if (attempt == null) {
                    this.leftToVanilla++;
                    NaturalSpawner.spawnCategoryForChunk(category, level, chunk, caps::skein$canSpawn,
                            caps::skein$afterSpawn);
                    continue;
                }
                attempt.commit(level, chunk, caps);
            }
        }
    }

    /** One chunk's attempts, one per category under its cap when the loop began. */
    static final class ChunkPlan {
        LevelChunk chunk;
        /** Worked out here when the cap cache did not have it yet; handed to the cache afterwards. */
        List<ServerPlayer> players;
        int attempts;
        private Attempt[] byCategory = new Attempt[0];

        void reset(LevelChunk chunk, int width) {
            this.chunk = chunk;
            this.players = null;
            this.attempts = 0;
            if (this.byCategory.length < width) {
                this.byCategory = Arrays.copyOf(this.byCategory, width);
            }
            for (int k = 0; k < width; k++) {
                if (this.byCategory[k] != null) {
                    this.byCategory[k].planned = false;
                }
            }
        }

        /** The attempt planned for category {@code k}, if it was and planning it did not throw. */
        Attempt planned(int k) {
            Attempt attempt = this.byCategory[k];
            return attempt != null && attempt.planned && attempt.ready ? attempt : null;
        }

        void plan(ServerLevel level, ChunkMap chunkMap, Long2ObjectMap<List<ServerPlayer>> cachedPlayers,
                  Map<ServerPlayer, ?> counts, List<MobCategory> categories, boolean[] open, RandomSource random,
                  StructureManager structures, ChunkGenerator generator, BlockPos.MutableBlockPos pos) {
            LevelChunk chunk = this.chunk;
            ChunkPos at = chunk.getPos();
            // The loop's own tests before it spawns in a chunk: a chunk that
            // fails them is never offered, or is only by a forced ticket, and
            // then gets vanilla's attempt at its turn.
            if (!level.isNaturalSpawningAllowed(at) || !level.getWorldBorder().isWithinBounds(at)) {
                return;
            }
            List<ServerPlayer> players = cachedPlayers.get(at.toLong());
            if (players == null) {
                players = chunkMap.getPlayersCloseForSpawning(at);
                this.players = players;
            }
            for (int k = 0; k < categories.size(); k++) {
                MobCategory category = categories.get(k);
                if (!open[k] || !underCap(players, counts, category)) {
                    continue;
                }
                Attempt attempt = this.byCategory[k];
                if (attempt == null) {
                    attempt = this.byCategory[k] = new Attempt();
                }
                attempt.planned = true;
                attempt.plan(level, chunk, category, random, structures, generator, pos);
                this.attempts++;
            }
        }
    }

    /**
     * One chunk and category's attempt: {@code spawnCategoryForChunk}, split
     * where the loop stops reading the world and starts acting on it.
     */
    static final class Attempt {
        boolean planned;
        /** Planned without throwing; otherwise vanilla makes this attempt itself at its turn. */
        boolean ready;
        private int y;
        private int size;
        private int[] group = new int[8];
        private int[] x = new int[8];
        private int[] z = new int[8];
        private double[] distance = new double[8];
        private MobSpawnSettings.SpawnerData[] data = new MobSpawnSettings.SpawnerData[8];

        void plan(ServerLevel level, LevelChunk chunk, MobCategory category, RandomSource random,
                  StructureManager structures, ChunkGenerator generator, BlockPos.MutableBlockPos pos) {
            this.ready = false;
            this.size = 0;
            try {
                positions(level, chunk, category, random, structures, generator, pos);
                this.ready = true;
            } catch (RuntimeException leftToVanilla) {
                this.size = 0;
            }
        }

        /** Vanilla's walk, up to the point each position would be handed to the spawn state. */
        private void positions(ServerLevel level, LevelChunk chunk, MobCategory category, RandomSource random,
                               StructureManager structures, ChunkGenerator generator, BlockPos.MutableBlockPos pos) {
            BlockPos start = NaturalSpawnerInvoker.skein$getRandomPosWithin(level, chunk);
            if (start.getY() < level.getMinBuildHeight() + 1) {
                return;
            }
            int y = start.getY();
            this.y = y;
            if (chunk.getBlockState(start).isRedstoneConductor(chunk, start)) {
                return;
            }
            for (int group = 0; group < 3; group++) {
                int x = start.getX();
                int z = start.getZ();
                MobSpawnSettings.SpawnerData data = null;
                int max = Mth.ceil(random.nextFloat() * 4.0F);
                for (int step = 0; step < max; step++) {
                    x += random.nextInt(6) - random.nextInt(6);
                    z += random.nextInt(6) - random.nextInt(6);
                    pos.set(x, y, z);
                    double xx = x + 0.5;
                    double zz = z + 0.5;
                    Player nearest = level.getNearestPlayer(xx, y, zz, -1.0, false);
                    if (nearest == null) {
                        continue;
                    }
                    double distance = nearest.distanceToSqr(xx, y, zz);
                    if (!NaturalSpawnerInvoker.skein$isRightDistanceToPlayerAndSpawnPoint(level, chunk, pos, distance)) {
                        continue;
                    }
                    if (data == null) {
                        Optional<MobSpawnSettings.SpawnerData> next = NaturalSpawnerInvoker.skein$getRandomSpawnMobAt(
                                level, structures, generator, category, random, pos);
                        if (next.isEmpty()) {
                            break;
                        }
                        data = next.get();
                        max = data.minCount + random.nextInt(1 + data.maxCount - data.minCount);
                    }
                    if (NaturalSpawnerInvoker.skein$isValidSpawnPositionForType(level, category, structures, generator,
                            data, pos, distance)) {
                        add(group, x, z, distance, data);
                    }
                }
            }
        }

        private void add(int group, int x, int z, double distance, MobSpawnSettings.SpawnerData data) {
            if (this.size == this.x.length) {
                int grown = this.size * 2;
                this.group = Arrays.copyOf(this.group, grown);
                this.x = Arrays.copyOf(this.x, grown);
                this.z = Arrays.copyOf(this.z, grown);
                this.distance = Arrays.copyOf(this.distance, grown);
                this.data = Arrays.copyOf(this.data, grown);
            }
            int i = this.size++;
            this.group[i] = group;
            this.x[i] = x;
            this.z[i] = z;
            this.distance[i] = distance;
            this.data[i] = data;
        }

        /**
         * The rest of vanilla's walk, on the level thread, for the positions
         * that reached the spawn state: its spawn-cost check, the mob, the
         * mob's own checks against the level as it is now, and the limits on
         * a group and on the whole attempt.
         */
        void commit(ServerLevel level, LevelChunk chunk, SpawnStateInvoker caps) {
            int cluster = 0;
            int group = -1;
            int groupSize = 0;
            boolean groupFull = false;
            SpawnGroupData groupData = null;
            int y = this.y;
            for (int i = 0; i < this.size; i++) {
                if (this.group[i] != group) {
                    group = this.group[i];
                    groupSize = 0;
                    groupFull = false;
                    groupData = null;
                }
                if (groupFull) {
                    continue;
                }
                EntityType<?> type = this.data[i].type;
                if (!caps.skein$canSpawn(type, new BlockPos(this.x[i], y, this.z[i]), chunk)) {
                    continue;
                }
                Mob mob = NaturalSpawnerInvoker.skein$getMobForSpawn(level, type);
                if (mob == null) {
                    return;
                }
                mob.moveTo(this.x[i] + 0.5, y, this.z[i] + 0.5, level.getRandom().nextFloat() * 360.0F, 0.0F);
                if (!NaturalSpawnerInvoker.skein$isValidPositionForMob(level, mob, this.distance[i])) {
                    continue;
                }
                // Forge's coremod sends vanilla's own call here; this class is not one it rewrites.
                groupData = ForgeEventFactory.onFinalizeSpawn(mob, level,
                        level.getCurrentDifficultyAt(mob.blockPosition()), MobSpawnType.NATURAL, groupData, null);
                cluster++;
                groupSize++;
                level.addFreshEntityWithPassengers(mob);
                caps.skein$afterSpawn(mob, chunk);
                if (cluster >= ForgeEventFactory.getMaxSpawnPackSize(mob)) {
                    return;
                }
                if (mob.isMaxGroupSizeReached(groupSize)) {
                    groupFull = true;
                }
            }
        }
    }

    /** Where one level's census keeps its working arrays between ticks. */
    public static final class Census {
        private Entity[] entities = new Entity[0];
        private MobCategory[] category = new MobCategory[0];
        private LevelChunk[] chunk = new LevelChunk[0];
        private boolean[] costed = new boolean[0];
        private double[] charge = new double[0];

        private void ensure(int size) {
            if (this.entities.length < size) {
                int grown = size + (size >> 2);
                this.entities = new Entity[grown];
                this.category = new MobCategory[grown];
                this.chunk = new LevelChunk[grown];
                this.costed = new boolean[grown];
                this.charge = new double[grown];
            }
        }
    }

    /**
     * {@code NaturalSpawner.createState}, with its per-entity lookups on the pool.
     *
     * <p>The census walks every entity in the level, and for each one that
     * counts looks up its chunk, its biome's spawn cost and, for a mob, which
     * players are close enough for it to count against their caps. Those are
     * reads, and they run in slices; what they find is then added up on this
     * thread in the entities' own order -- the charges into the spawn
     * potential, each mob into the local caps, each category's count -- so
     * the state is the one vanilla builds, down to the order of its charges.
     *
     * @return null, having done nothing, to have vanilla take the census
     */
    public static NaturalSpawner.SpawnState census(Census census, ServerLevel level, int spawnableChunks,
                                                   Iterable<Entity> entities, NaturalSpawner.ChunkGetter chunks,
                                                   LocalMobCapCalculator caps) {
        if (!eligible(level)) {
            return null;
        }
        int size = 0;
        Entity[] all = census.entities;
        for (Entity entity : entities) {
            if (size == all.length) {
                census.ensure(size + 1);
                Entity[] grown = census.entities;
                System.arraycopy(all, 0, grown, 0, size);
                all = grown;
            }
            all[size++] = entity;
        }
        if (size < minCensusEntities) {
            Arrays.fill(all, 0, size, null);
            return null;
        }
        census.ensure(size);
        long start = Util.getNanos();
        int count = size;
        Entity[] list = census.entities;
        MobCategory[] category = census.category;
        LevelChunk[] chunk = census.chunk;
        boolean[] costed = census.costed;
        double[] charge = census.charge;
        ChunkMap chunkMap = level.getChunkSource().chunkMap;
        SkeinPool pool = Skein.pool();
        int slice = Math.max(64, count / (pool.size() * 4) + 1);
        int slices = (count + slice - 1) / slice;
        @SuppressWarnings("unchecked")
        Long2ObjectOpenHashMap<List<ServerPlayer>>[] near = new Long2ObjectOpenHashMap[slices];
        long[] nanos = new long[slices];
        DeferredBuffer[] parked = new DeferredBuffer[slices];
        pool.invokeAll(slices, index -> {
            long t0 = Util.getNanos();
            DeferredBuffer buffer = new DeferredBuffer();
            parked[index] = buffer;
            Long2ObjectOpenHashMap<List<ServerPlayer>> mine = new Long2ObjectOpenHashMap<>();
            near[index] = mine;
            Found found = new Found();
            TickContext.State previous = TickContext.enter(level, true, buffer);
            try {
                for (int i = index * slice, end = Math.min(count, i + slice); i < end; i++) {
                    category[i] = null;
                    Entity entity = list[i];
                    if (entity instanceof Mob mob && (mob.isPersistenceRequired() || mob.requiresCustomPersistence())) {
                        continue;
                    }
                    MobCategory kind = entity.getClassification(true);
                    if (kind == MobCategory.MISC) {
                        continue;
                    }
                    BlockPos pos = entity.blockPosition();
                    found.chunk = null;
                    chunks.query(ChunkPos.asLong(pos), found);
                    LevelChunk in = found.chunk;
                    if (in == null) {
                        continue;
                    }
                    MobSpawnSettings.MobSpawnCost cost = NaturalSpawnerInvoker.skein$getRoughBiome(pos, in)
                            .getMobSettings().getMobSpawnCost(entity.getType());
                    costed[i] = cost != null;
                    charge[i] = cost != null ? cost.charge() : 0.0;
                    chunk[i] = in;
                    category[i] = kind;
                    if (entity instanceof Mob) {
                        long key = in.getPos().toLong();
                        if (!mine.containsKey(key)) {
                            mine.put(key, chunkMap.getPlayersCloseForSpawning(in.getPos()));
                        }
                    }
                }
            } finally {
                TickContext.exit(previous);
                nanos[index] = Util.getNanos() - t0;
            }
        });
        for (DeferredBuffer buffer : parked) {
            if (buffer != null && !buffer.isEmpty()) {
                buffer.drain(level);
            }
        }
        long work = 0;
        for (long n : nanos) {
            work += n;
        }
        long parallelWall = Util.getNanos() - start;
        // The player lists each mob's chunk would have been given on its first addMob.
        Long2ObjectMap<List<ServerPlayer>> cache = ((LocalMobCapCalculatorAccessor) caps).skein$playersNearChunk();
        for (Long2ObjectOpenHashMap<List<ServerPlayer>> mine : near) {
            if (mine != null) {
                for (Long2ObjectMap.Entry<List<ServerPlayer>> entry : mine.long2ObjectEntrySet()) {
                    cache.putIfAbsent(entry.getLongKey(), entry.getValue());
                }
            }
        }
        PotentialCalculator potential = new PotentialCalculator();
        Object2IntOpenHashMap<MobCategory> counts = new Object2IntOpenHashMap<>();
        for (int i = 0; i < count; i++) {
            MobCategory kind = category[i];
            if (kind == null) {
                continue;
            }
            Entity entity = list[i];
            if (costed[i]) {
                potential.addCharge(entity.blockPosition(), charge[i]);
            }
            if (entity instanceof Mob) {
                caps.addMob(chunk[i].getPos(), kind);
            }
            counts.addTo(kind, 1);
        }
        Arrays.fill(list, 0, count, null);
        Arrays.fill(chunk, 0, count, null);
        long wall = Util.getNanos() - start;
        TickMetrics.recordPhaseWall(TickMetrics.Phase.SPAWNING, wall);
        TickMetrics.recordPhaseWork(TickMetrics.Phase.SPAWNING, work + (wall - parallelWall));
        return SpawnStateInvoker.skein$create(spawnableChunks, counts, potential, caps);
    }

    /** The chunk a census lookup found, reused for every entity in a slice. */
    private static final class Found implements Consumer<LevelChunk> {
        LevelChunk chunk;

        @Override
        public void accept(LevelChunk chunk) {
            this.chunk = chunk;
        }
    }
}
