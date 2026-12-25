package ae2.api.features;

import ae2.core.AEConfig;
import ae2.server.services.compass.ServerCompassService;
import ae2.tile.misc.TileMysteriousCube;
import ae2.worldgen.MeteoriteWorldGen;
import ae2.worldgen.meteorite.MeteoritePlanning;
import ae2.worldgen.meteorite.MeteoriteStructure;
import ae2.worldgen.meteorite.MeteoritesWorldData;
import ae2.worldgen.meteorite.PlacedMeteoriteSettings;
import ae2.worldgen.meteorite.fallout.FalloutCopy;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import com.google.common.collect.MapMaker;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.BiomeDictionary;
import org.jetbrains.annotations.Nullable;

import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Natural meteorites for a host that owns generation, installation and durable commits. Only open,
 * close, climate and install require an owner thread. No planning result contains a world, chunk,
 * mutable section, biome or callback. The host owns the input revisions and the single writer lease.
 * Independent worlds keep the ordinary Forge generator and its existing save format.
 */
public final class MeteoriteTerrain {
    public static final int UNKNOWN = Integer.MIN_VALUE;
    public static final int EMPTY = Integer.MAX_VALUE;
    public static final int RADIUS = 4;
    private static final int DIAMETER = RADIUS * 2 + 1;
    public static final int TARGETS = DIAMETER * DIAMETER;
    public static final int FORMAT = 1;
    private static final Map<WorldServer, Scope> SCOPES = new MapMaker().weakKeys().makeMap();

    private MeteoriteTerrain() {
    }

    /** Identity is per open world. Persist only the stable fields, never this token. */
    public static final class Scope {
        private final String worldKey;
        private final long seed, rulesVersion;
        private final int dimension, seaLevel, minY, maxYExclusive;
        private final boolean flawlessOnly, presses;

        private Scope(WorldServer world, String worldKey, long rulesVersion, int minY, int maxYExclusive) {
            if (worldKey.isBlank() || worldKey.length() > 1024 || minY >= maxYExclusive
                || (long) maxYExclusive - minY > 65536 || minY < Integer.MIN_VALUE + 128
                || maxYExclusive > Integer.MAX_VALUE - 128) {
                throw new IllegalArgumentException("Invalid meteorite world key or height layout");
            }
            this.worldKey = worldKey;
            this.rulesVersion = rulesVersion;
            this.minY = minY;
            this.maxYExclusive = maxYExclusive;
            seed = world.getSeed();
            dimension = world.provider.getDimension();
            seaLevel = world.getSeaLevel();
            if (seaLevel < minY || seaLevel >= maxYExclusive) {
                throw new IllegalArgumentException("Sea level outside the meteorite layout");
            }
            flawlessOnly = AEConfig.instance().isSpawnFlawlessOnlyEnabled();
            presses = AEConfig.instance().isSpawnPressesInMeteoritesEnabled();
            MeteoritePlanning.initialize();
            MeteoriteJournal.initialize();
        }

        public String worldKey() { return worldKey; }
        public long seed() { return seed; }
        public long rulesVersion() { return rulesVersion; }
        public int dimension() { return dimension; }
        public int seaLevel() { return seaLevel; }
        public int minY() { return minY; }
        public int maxYExclusive() { return maxYExclusive; }
        public boolean flawlessOnly() { return flawlessOnly; }
        public boolean presses() { return presses; }
    }

    /** Frozen biome values for the center or the local fallout sample. */
    public static final class Climate {
        final float temperature;
        final boolean ocean, snow, rain;
        final FalloutMode fallout;
        private final IBlockState falloutBlock;

        private Climate(Biome biome) {
            temperature = biome.getDefaultTemperature();
            ocean = BiomeDictionary.hasType(biome, BiomeDictionary.Type.OCEAN);
            snow = biome.getEnableSnow();
            rain = biome.canRain();
            fallout = FalloutMode.fromBiome(biome);
            falloutBlock = FalloutCopy.material(biome);
        }

        public boolean ocean() { return ocean; }
        public IBlockState falloutBlock() { return falloutBlock; }
    }

    /** A consistent pre-feature snapshot. Missing required inputs return UNKNOWN, never a guessed height. */
    public interface Columns {
        /** Exact getTopSolidOrLiquidBlock Y, normally the first cell above a qualifying surface. */
        int surfaceY(int x, int z);

        /** Movement-blocking Y from sea level down to min(sea level, lowest section base).
         * An empty chunk has sea level as its ocean floor. */
        int oceanFloorY(int x, int z);

        /** Base Y of the lowest non-empty section of this chunk, or EMPTY. */
        int minSectionY(int chunkX, int chunkZ);

        /** Stable generation projection identity. A host with an external version vector may leave this zero. */
        default long revision() { return 0; }
    }

    /**
     * Optional adapter for a frozen generation height map. Coordinates are absolute. An unknown
     * movement height permits an exact private scan, an unknown block or foliage trait suspends it.
     * Borrow only for this call. No method is allowed to query a World.
     */
    public interface ColumnSource {
        /** Highest movement-blocking block plus one, including leaves. EMPTY if none, UNKNOWN if uncached. */
        int motionTop(int x, int z);
        @Nullable IBlockState get(int x, int y, int z);
        /** True for either leaves or foliage, null if no equivalent frozen trait is available. */
        @Nullable Boolean foliage(int x, int y, int z, IBlockState state);
    }

    /** The extended-height surface convention. Empty columns stop at the layout minimum. */
    public static int surfaceY(Scope scope, ColumnSource input, int x, int z) {
        int top = checkedTop(scope, input.motionTop(x, z));
        if (top == EMPTY) return scope.minY;
        int first = top == UNKNOWN ? scope.maxYExclusive - 1 : top - 1;
        for (int y = first; y >= scope.minY; y--) {
            var state = input.get(x, y, z);
            if (state == null) return UNKNOWN;
            if (state.getMaterial().blocksMovement()) {
                var foliage = input.foliage(x, y, z, state);
                if (foliage == null) return UNKNOWN;
                if (!foliage) return y + 1;
            }
        }
        return scope.minY;
    }

    /** A high overhang says nothing about the floor at or below sea level. */
    public static int oceanFloorY(Scope scope, ColumnSource input, int x, int z, int minSectionY) {
        if (minSectionY == UNKNOWN) return UNKNOWN;
        if (minSectionY == EMPTY) return scope.seaLevel;
        if ((minSectionY & 15) != 0 || minSectionY < (scope.minY & ~15) || minSectionY >= scope.maxYExclusive) {
            throw new IllegalArgumentException("Invalid ocean floor section");
        }
        if (minSectionY >= scope.seaLevel) return scope.seaLevel;
        int top = checkedTop(scope, input.motionTop(x, z));
        if (top == EMPTY) return minSectionY;
        if (top != UNKNOWN && top - 1 <= scope.seaLevel) {
            if (top <= minSectionY) throw new IllegalArgumentException("Height below the lowest occupied section");
            return top - 1;
        }
        for (int y = scope.seaLevel; y > minSectionY && y >= scope.minY; y--) {
            var state = input.get(x, y, z);
            if (state == null) return UNKNOWN;
            if (state.getMaterial().blocksMovement()) return y;
        }
        return minSectionY;
    }

    private static int checkedTop(Scope scope, int top) {
        if (top != UNKNOWN && top != EMPTY && (top <= scope.minY || top > scope.maxYExclusive)) {
            throw new IllegalArgumentException("Invalid movement-blocking height");
        }
        return top;
    }

    /** Immutable input of one physical target. All block positions, including Y, are absolute.
     * Supply worker-safe state behavior or override the traits below using frozen descriptors. */
    public interface Terrain {
        /** Highest non-empty section's inclusive top (base | 15), EMPTY or UNKNOWN. */
        int topY();

        /** Null means the input is not ready. Out-of-layout reads never reach this method. */
        @Nullable IBlockState get(int x, int y, int z);

        /** Required only for sand, terracotta and snow fallout. */
        @Nullable Climate climate(int x, int y, int z);

        default long revision() { return 0; }

        default boolean air(int x, int y, int z, IBlockState state) {
            return state.getBlock() == Blocks.AIR;
        }

        default boolean replaceable(int x, int y, int z, IBlockState state) {
            return state.getMaterial().isReplaceable();
        }

        /** Protect inventories, special hosts and reserved locations from replacement and copying. */
        default boolean protectedBlock(int x, int y, int z, IBlockState state) {
            return state.getBlock().hasTileEntity(state);
        }
    }

    /** Exclusive scratch page. Discard it on refusal or exception. Maintain all storage and effect metadata. */
    public interface Writer {
        int chunkX();
        int chunkZ();
        default long revision() { return 0; }
        boolean replace(int x, int y, int z, IBlockState expected, IBlockState result);
    }

    /** A center awaiting the rim. It can be shared across retries without retaining the sampled pages. */
    public static final class Center {
        private final Scope scope;
        private final MeteoritePlanning.CenterSample sample;
        private final long revision;

        private Center(Scope scope, MeteoritePlanning.CenterSample sample, long revision) {
            this.scope = scope;
            this.sample = sample;
            this.revision = revision;
        }

        public Scope scope() { return scope; }
        public long revision() { return revision; }
        public int centerY() { return sample.y(); }
        public MeteoriteWarmup.Plan plan() { return sample.plan(); }

        /** Enumerate just the possible rim columns for this height, in original query order. */
        public boolean visitRim(MeteoriteWarmup.ColumnVisitor visitor) {
            return plan().visitRim(centerY(), scope.seaLevel, visitor);
        }
    }

    /** One fully resolved source. Exactly 81 target slots, including any empty slices. */
    public static final class Site {
        final Scope scope;
        final PlacedMeteoriteSettings settings;
        final long revision;

        Site(Scope scope, PlacedMeteoriteSettings settings, long revision) {
            this.scope = scope;
            this.settings = settings;
            this.revision = revision;
        }

        public Scope scope() { return scope; }
        public long revision() { return revision; }
        public int centerX() { return settings.pos().getX(); }
        public int centerY() { return settings.pos().getY(); }
        public int centerZ() { return settings.pos().getZ(); }
        public int sourceX() { return centerX() >> 4; }
        public int sourceZ() { return centerZ() >> 4; }
        public float radius() { return settings.meteoriteRadius(); }
        public boolean craterLake() { return settings.craterLake(); }
        public boolean pureCrater() { return settings.pureCrater(); }
        public String crater() { return settings.craterType().name(); }
        public String fallout() { return settings.fallout().name(); }

        public int targetIndex(int chunkX, int chunkZ) {
            return MeteoritesWorldData.getCompletedChunkIndex(settings, chunkX, chunkZ);
        }

        public int targetX(int index) { return sourceX() + Objects.checkIndex(index, TARGETS) % DIAMETER - RADIUS; }
        public int targetZ(int index) { return sourceZ() + Objects.checkIndex(index, TARGETS) / DIAMETER - RADIUS; }

        /** Use with a host that persists its own whole-object decision and target completion bitmap. */
        public NBTTagCompound write() { return MeteoriteJournal.write(this); }

        public static Site read(Scope scope, NBTTagCompound tag) {
            return MeteoriteJournal.readSite(scope, tag);
        }

        boolean same(Site other) {
            return scope == other.scope && revision == other.revision && settings.equals(other.settings);
        }
    }

    /** Final changes in section and local Y/Z/X order. A position occurs at most once. */
    public static final class Slice {
        private final Site site;
        private final MeteoritePlanning.Delta delta;
        private final MeteoriteJournal.Effects effects;

        private Slice(Site site, MeteoritePlanning.Delta delta) {
            this.site = site;
            this.delta = delta;
            effects = MeteoriteJournal.effects(site, delta);
        }

        public Site site() { return site; }
        public int chunkX() { return delta.chunkX(); }
        public int chunkZ() { return delta.chunkZ(); }
        public long revision() { return delta.revision(); }
        public int size() { return delta.size(); }
        public int x(int index) { return delta.x(index); }
        public int y(int index) { return delta.y(index); }
        public int z(int index) { return delta.z(index); }
        public IBlockState before(int index) { return delta.before(index); }
        public IBlockState after(int index) { return delta.after(index); }
        public List<Effect> effects() { return effects; }

        /** Detached target payload for hosts with their own atomic decision, page and effect journal. */
        public Delivery delivery() {
            return new Delivery(site, effects, revision(), 0);
        }

        /** Dense effect ordinal unique across the source's 81 slots, independent of request order. */
        public int sourceOrdinal(int index) {
            return Objects.checkIndex(index, effects.size()) * TARGETS + site.targetIndex(chunkX(), chunkZ());
        }
    }

    /** The host persists the decision before any physical target can become visible. */
    public static final class Decision {
        final Site site;
        final boolean accepted;
        final long low, high;

        Decision(Site site, boolean accepted, long low, long high) {
            this.site = site;
            this.accepted = accepted;
            this.low = low;
            this.high = high;
        }

        public Site site() { return site; }
        public boolean accepted() { return accepted; }
        public int completedCount() { return Long.bitCount(low) + Long.bitCount(high); }

        public boolean completed(int x, int z) {
            int i = site.targetIndex(x, z);
            if (i < 0) throw new IllegalArgumentException("Target outside meteorite");
            return ((i < 64 ? low : high) & (1L << (i & 63))) != 0;
        }

        /**
         * Apply into a disposable private page under the host's single-writer lease. Null on writer conflict.
         * The returned decision, delivery and new page must be committed together using this decision as
         * the expected predecessor. Cancellation or a failed compare-and-set discards all three.
         */
        public @Nullable Commit apply(Slice slice, Writer writer) {
            int x = slice.chunkX(), z = slice.chunkZ();
            if (!accepted || !site.same(slice.site) || completed(x, z)) {
                throw new IllegalStateException("Rejected, mismatched or already committed meteorite slice");
            }
            if (writer.chunkX() != x || writer.chunkZ() != z || writer.revision() != slice.revision()) return null;
            for (int i = 0; i < slice.size(); i++) {
                if (!writer.replace(slice.x(i), slice.y(i), slice.z(i), slice.before(i), slice.after(i))) return null;
            }
            int i = site.targetIndex(x, z);
            var next = new Decision(site, true, i < 64 ? low | (1L << i) : low, i >= 64 ? high | (1L << (i - 64)) : high);
            return new Commit(next, slice.delivery());
        }

        public NBTTagCompound write() { return MeteoriteJournal.write(this); }

        public static Decision read(Scope scope, NBTTagCompound tag) {
            return MeteoriteJournal.readDecision(scope, tag);
        }
    }

    public record Commit(Decision decision, Delivery delivery) {}

    public enum Kind { CUBE, FLUID, WATER_TICK, FALLING, SUPPORT }

    /** The stable ordinal is scoped to the source, target and world rules. */
    public record Effect(int ordinal, Kind kind, int x, int y, int z, IBlockState expected) {}

    public record Operation(String worldKey, int dimension, long rulesVersion, int sourceX, int sourceZ,
                            int chunkX, int chunkZ, int ordinal) {}

    @FunctionalInterface
    public interface EffectSink {
        /** Durably accept or deduplicate a non-TE effect under this key. Return false to retry it later. */
        boolean accept(Operation operation, Effect effect);
    }

    /** Owner-confined during installation. Save a detached write() result alongside the exact chunk revision. */
    public static final class Delivery {
        final Site site;
        final MeteoriteJournal.Effects effects;
        final long revision;
        final BitSet retired = new BitSet();
        int next;
        private boolean running;

        Delivery(Site site, MeteoriteJournal.Effects effects, long revision, int next) {
            this.site = site;
            this.effects = effects;
            this.revision = revision;
            this.next = next;
        }

        public Site site() { return site; }
        public int chunkX() { return effects.chunkX; }
        public int chunkZ() { return effects.chunkZ; }
        public long revision() { return revision; }
        public int next() { return next; }
        public boolean finished() { return next == effects.size(); }
        public List<Effect> effects() { return effects; }

        /** Cancel an overwritten operation before installation, retaining all other stable ordinals. */
        public boolean retire(int index) {
            Objects.checkIndex(index, effects.size());
            if (running) throw new IllegalStateException("Installing meteorite effects");
            if (index < next || retired.get(index)) return false;
            retired.set(index);
            return true;
        }

        public boolean retired(int index) {
            return retired.get(Objects.checkIndex(index, effects.size()));
        }

        /** Retire the local activation and any explicit tick at this absolute position. */
        public int retireAt(int x, int y, int z) {
            if (x >> 4 != chunkX() || z >> 4 != chunkZ() || y < site.scope.minY || y >= site.scope.maxYExclusive) {
                throw new IllegalArgumentException("Invalid meteorite effect position");
            }
            int key = ((y - site.scope.minY) << 8) | ((z & 15) << 4) | (x & 15);
            int state = effects.find(key, false);
            int tick = y == site.scope.seaLevel - 1 ? effects.find(key, true) : -1;
            int count = state >= 0 && retire(state) ? 1 : 0;
            return tick >= 0 && retire(tick) ? count + 1 : count;
        }

        public Operation operation(int index) {
            var scope = site.scope;
            return new Operation(scope.worldKey, scope.dimension, scope.rulesVersion, site.sourceX(), site.sourceZ(),
                chunkX(), chunkZ(), Objects.checkIndex(index, effects.size()));
        }

        public NBTTagCompound write() { return MeteoriteJournal.write(this); }

        public static Delivery read(Decision decision, NBTTagCompound tag) {
            if (!decision.accepted || !decision.completed(tag.getInteger("chunkX"), tag.getInteger("chunkZ"))) {
                throw new IllegalArgumentException("Uncommitted meteorite target");
            }
            return read(decision.site, tag);
        }

        /** Host-managed mode. The host must verify its own decision and target commit before installation. */
        public static Delivery read(Site site, NBTTagCompound tag) {
            return MeteoriteJournal.readDelivery(site, tag);
        }
    }

    /**
     * Acquire natural generation for this world before admitting work, independently of the standalone
     * tick budget. A null result means the dimension is disabled. Old pending standalone journals must
     * be drained independently. A second owner cannot replace an open session.
     */
    public static @Nullable Scope open(WorldServer world, String worldKey, long rulesVersion, int minY,
                                       int maxYExclusive) {
        requireOwner(world);
        if (!MeteoriteStructure.isDimensionAllowed(world)) return null;
        if (world.getPerWorldStorage().getOrLoadData(MeteoritesWorldData.class, MeteoritesWorldData.ID)
            instanceof MeteoritesWorldData data && data.pendingPlacementCount() != 0) {
            throw new IllegalStateException("Pending standalone meteorite work");
        }
        var scope = new Scope(world, worldKey, rulesVersion, minY, maxYExclusive);
        if (SCOPES.putIfAbsent(world, scope) != null) throw new IllegalStateException("Meteorite world already owned");
        MeteoriteWarmup.clear(world);
        return scope;
    }

    public static void close(WorldServer world, Scope scope) {
        requireOwner(world);
        SCOPES.remove(world, scope);
    }

    public static boolean managed(WorldServer world) {
        return SCOPES.containsKey(world);
    }

    /** Called by the world unload hook even if the host is interrupted. */
    public static void unload(WorldServer world) {
        SCOPES.remove(world);
    }

    private static void requireOwner(WorldServer world) {
        var server = world.getMinecraftServer();
        if (server == null || !server.isCallingFromMinecraftThread() || world.isRemote) {
            throw new IllegalStateException("Meteorite world access requires its server thread");
        }
    }

    /** Freeze while biome registries are stable, before issuing worker jobs. */
    public static Climate climate(Biome biome) {
        return new Climate(biome);
    }

    /** Pure reverse lookup. Null is a conclusive empty result for this target. */
    public static MeteoriteWarmup.@Nullable Plan candidate(long seed, int targetChunkX, int targetChunkZ) {
        return MeteoriteWorldGen.planForTarget(seed, targetChunkX, targetChunkZ);
    }

    /** Use the center chunk from candidate(). Null denotes a missing required sample. */
    public static @Nullable Site survey(Scope scope, int centerChunkX, int centerChunkZ, Climate climate,
                                        Columns columns) {
        var center = sampleCenter(scope, centerChunkX, centerChunkZ, climate, columns);
        return center == null ? null : finishSurvey(center, columns);
    }

    /** Freeze the height and RNG result once, before requesting the exact rim footprint. */
    public static @Nullable Center sampleCenter(Scope scope, int centerChunkX, int centerChunkZ, Climate climate,
                                                Columns columns) {
        long revision = columns.revision();
        var sample = MeteoritePlanning.sampleCenter(scope, centerChunkX, centerChunkZ, climate.temperature, climate.ocean,
            climate.snow, climate.rain, climate.fallout, columns);
        return sample == null || columns.revision() != revision ? null : new Center(scope, sample, revision);
    }

    /** The center and the rim must belong to the same immutable generation projection. */
    public static @Nullable Site finishSurvey(Center center, Columns columns) {
        if (columns.revision() != center.revision) return null;
        var settings = MeteoritePlanning.finishSurvey(center.scope, center.sample, columns);
        return settings == null || columns.revision() != center.revision ? null
            : new Site(center.scope, settings, center.revision);
    }

    /** The host resolves whole-object conflicts and event gates once. Never reject a cancelled task as empty. */
    public static Decision decide(Site site, boolean accepted) {
        return new Decision(site, accepted, 0, 0);
    }

    /** Pure, all-or-nothing planning. Null means an input is missing or changed. An empty slice is valid. */
    public static @Nullable Slice prepare(Site site, int chunkX, int chunkZ, Terrain terrain) {
        if (site.targetIndex(chunkX, chunkZ) < 0) throw new IllegalArgumentException("Target outside meteorite");
        var delta = MeteoritePlanning.prepare(site.scope, site.settings, chunkX, chunkZ, terrain);
        return delta == null ? null : new Slice(site, delta);
    }

    /**
     * Run under the host's current, irreversible installation lease, using only the supplied instance.
     * The host verifies the chunk generation and content revision before entry. Overwritten effects are
     * retired. The cube drops its four presses only when it is broken.
     */
    public static boolean install(WorldServer world, Chunk chunk, Delivery delivery, EffectSink sink) {
        return install(world, chunk, delivery, sink, () -> true, Integer.MAX_VALUE);
    }

    /** Bounded variant. Recheck the host's installation lease before touching the instance and after callbacks. */
    public static boolean install(WorldServer world, Chunk chunk, Delivery delivery, EffectSink sink,
                                  BooleanSupplier currentLease, int limit) {
        requireOwner(world);
        if (delivery.running || limit <= 0 || !current(world, chunk, delivery)) return false;
        delivery.running = true;
        try {
            if (!currentLease.getAsBoolean() || !current(world, chunk, delivery)) return false;
            while (!delivery.finished() && limit-- > 0) {
                if (delivery.retired.get(delivery.next)) {
                    delivery.next++;
                    continue;
                }
                var effect = delivery.effects.get(delivery.next);
                var pos = new BlockPos(effect.x(), effect.y(), effect.z());
                if (chunk.getBlockState(pos) == effect.expected()) {
                    if (effect.kind() == Kind.CUBE) {
                        var tile = chunk.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK);
                        if (tile == null) {
                            tile = TileMysteriousCube.install(chunk, pos, effect.expected());
                        }
                        if (!(tile instanceof TileMysteriousCube) || tile.getWorld() != world || !pos.equals(tile.getPos())
                            || tile.isInvalid() || chunk.getTileEntityMap().get(pos) != tile) {
                            throw new IllegalStateException("Meteorite cube tile conflict at " + pos);
                        }
                        ServerCompassService.updateArea(world, chunk);
                    } else if (!sink.accept(delivery.operation(delivery.next), effect)) {
                        return false;
                    }
                } else delivery.retired.set(delivery.next);
                delivery.next++;
                if (!currentLease.getAsBoolean() || !current(world, chunk, delivery)) return false;
            }
            return delivery.finished();
        } finally {
            delivery.running = false;
        }
    }

    private static boolean current(WorldServer world, Chunk chunk, Delivery delivery) {
        if (SCOPES.get(world) != delivery.site.scope || chunk.getWorld() != world || chunk.unloadQueued
            || chunk.x != delivery.chunkX() || chunk.z != delivery.chunkZ()
            || world.captureBlockSnapshots || world.restoringBlockSnapshots) return false;
        // Never use getLoadedChunk here. It can cancel the old instance's queued unload.
        var resident = world.getChunkProvider().loadedChunks.get(ChunkPos.asLong(chunk.x, chunk.z));
        return resident == null || resident == chunk;
    }
}
