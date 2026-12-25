package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteTerrain;
import ae2.api.features.MeteoriteTerrain.Columns;
import ae2.api.features.MeteoriteTerrain.Scope;
import ae2.api.features.MeteoriteTerrain.Terrain;
import ae2.api.features.MeteoriteWarmup;
import ae2.core.definitions.AEBlocks;
import ae2.worldgen.MeteoriteWorldGen;
import ae2.worldgen.meteorite.fallout.Fallout;
import ae2.worldgen.meteorite.fallout.FalloutCopy;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import ae2.worldgen.meteorite.fallout.FalloutSand;
import ae2.worldgen.meteorite.fallout.FalloutSnow;
import com.google.common.math.StatsAccumulator;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Objects;
import java.util.Random;

/** Value-only survey and placement. The worker never owns an instance, generator, save or shared RNG. */
public final class MeteoritePlanning {
    private MeteoritePlanning() {
    }

    /** Resolve game definitions on the owner before any task may consult them. */
    public static void initialize() {
        CraterType.NORMAL.getFiller();
        AEBlocks.SKY_STONE_BLOCK.block().getDefaultState();
    }

    public static final class CenterSample {
        private final MeteoriteWarmup.Plan plan;
        private final int y;
        private final CraterType type;
        private final FalloutMode fallout;
        private final boolean pure;
        private final @Nullable int[] oceanFloor;

        private CenterSample(MeteoriteWarmup.Plan plan, int y, CraterType type, FalloutMode fallout,
                             boolean pure, @Nullable int[] oceanFloor) {
            this.plan = plan;
            this.y = y;
            this.type = type;
            this.fallout = fallout;
            this.pure = pure;
            this.oceanFloor = oceanFloor;
        }

        public MeteoriteWarmup.Plan plan() { return plan; }
        public int y() { return y; }

        int floor(int x, int z, Columns columns) {
            if (oceanFloor != null) {
                int r = plan.scanRadius(), width = 2 * r + 1;
                int dx = x - plan.centerX() + r, dz = z - plan.centerZ() + r;
                if (dx >= 0 && dx < width && dz >= 0 && dz < width) return oceanFloor[dx * width + dz];
            }
            return columns.oceanFloorY(x, z);
        }
    }

    public static @Nullable CenterSample sampleCenter(Scope scope, int cx, int cz, float temperature,
                                                       boolean ocean, boolean snow, boolean rain,
                                                       FalloutMode fallout, Columns columns) {
        var plan = MeteoriteWorldGen.plan(scope.seed(), cx, cz);
        if (plan == null || plan.centerX() >> 4 != cx || plan.centerZ() >> 4 != cz) {
            throw new IllegalArgumentException("Not a natural meteorite source");
        }
        int radius = plan.scanRadius(), width = 2 * radius + 1;
        int[] floors = ocean ? new int[width * width] : null;
        var stats = new StatsAccumulator();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int x = plan.centerX() + dx, z = plan.centerZ() + dz;
                int value = ocean ? columns.oceanFloorY(x, z) : columns.surfaceY(x, z);
                if (value == MeteoriteTerrain.UNKNOWN) return null;
                checkColumn(scope, value, ocean);
                if (floors != null) floors[(dx + radius) * width + dz + radius] = value;
                stats.add(value);
            }
        }
        int base = columns.minSectionY(cx, cz);
        if (base == MeteoriteTerrain.UNKNOWN) return null;
        if (base != MeteoriteTerrain.EMPTY && ((base & 15) != 0 || base < (scope.minY() & ~15)
            || base >= scope.maxYExclusive())) throw new IllegalArgumentException("Invalid minimum section Y");
        int centerY = MeteoriteStructure.centerY(stats, base, (int) Math.ceil(plan.radius()) + 1);
        // Recreate the original spawn draw, including the horizontal offsets and floating-point radius.
        var random = new MeteoriteRandom(MeteoriteWorldGen.placementSeed(scope.seed(), cx, cz));
        random.nextBoolean();
        MeteoriteWarmup.Plan.draw(cx, cz, random);
        var type = MeteoriteStructure.determineCraterType(temperature, ocean, () -> snow, () -> rain, random);
        return new CenterSample(plan, centerY, type, fallout, random.nextFloat() > 0.9f, floors);
    }

    public static @Nullable PlacedMeteoriteSettings finishSurvey(Scope scope, CenterSample center, Columns columns) {
        var plan = center.plan;
        var rim = new Rim(scope, center, columns);
        boolean lake = plan.visitRim(center.y, scope.seaLevel(), rim);
        if (rim.missing) return null;
        return new PlacedMeteoriteSettings(new BlockPos(plan.centerX(), center.y, plan.centerZ()), plan.radius(),
            center.type, center.fallout, center.pure, lake);
    }

    private static void checkColumn(Scope scope, int y, boolean ocean) {
        // Vanilla's unsuccessful top search can end one cell below the layout. The ocean scan
        // terminates at the section base, which may lie below a partial first section.
        if (y < (ocean ? scope.minY() & ~15 : scope.minY() - 1)
            || y > (ocean ? scope.seaLevel() : scope.maxYExclusive())) {
            throw new IllegalArgumentException("Invalid meteorite column Y");
        }
    }

    private static final class Rim implements MeteoriteWarmup.ColumnVisitor {
        private final Scope scope;
        private final CenterSample center;
        private final Columns columns;
        boolean missing;

        Rim(Scope scope, CenterSample center, Columns columns) {
            this.scope = scope;
            this.center = center;
            this.columns = columns;
        }

        @Override
        public boolean visit(int x, int z) {
            int height = center.floor(x, z, columns);
            if (height == MeteoriteTerrain.UNKNOWN) {
                missing = true;
                return true;
            }
            checkColumn(scope, height, true);
            return height < scope.seaLevel();
        }
    }

    public static @Nullable Delta prepare(Scope scope, PlacedMeteoriteSettings settings, int x, int z, Terrain input) {
        long revision = input.revision();
        int bx = x << 4, bz = z << 4;
        var bounds = new StructureBoundingBox(bx, scope.minY(), bz, bx + 15, scope.maxYExclusive() - 1, bz + 15);
        boolean center = settings.pos().getX() >> 4 == x && settings.pos().getZ() >> 4 == z;
        long seed = center ? MeteoriteStructure.centerSeed(scope.seed(), x, z)
            : MeteoriteWorldGen.placementSeed(scope.seed(), x, z);
        var random = new MeteoriteRandom(seed);
        try {
            var overlay = new Overlay(scope, input, bounds, settings, random, seed);
            new MeteoritePlacer(overlay, settings, bounds, random, null, scope.flawlessOnly(), scope.presses()).place();
            return revision == input.revision() ? new Delta(overlay, revision) : null;
        } catch (MissingInput ignored) {
            return null;
        }
    }

    /** Sorted, compact output. Neither the scratch pages nor the read view escape this call. */
    public static final class Delta {
        private final int chunkX, chunkZ, minY;
        private final long revision;
        private final int[] keys;
        private final IBlockState[] before, after;
        private final long[] water;
        private final BitSet enclosedWater = new BitSet();

        private Delta(Overlay overlay, long revision) {
            chunkX = overlay.chunkX;
            chunkZ = overlay.chunkZ;
            minY = overlay.scope.minY();
            this.revision = revision;
            this.water = overlay.water;
            int n = 0;
            for (int i = 0; i < overlay.size; i++) {
                if (overlay.before[i] != overlay.after[i]) overlay.keys[n++] = overlay.keys[i];
            }
            keys = Arrays.copyOf(overlay.keys, n);
            Arrays.sort(keys);
            before = new IBlockState[n];
            after = new IBlockState[n];
            for (int i = 0; i < n; i++) {
                int j = overlay.index(keys[i]);
                before[i] = overlay.before[j];
                after[i] = overlay.after[j];
                if (after[i] == Blocks.WATER.getDefaultState() && overlay.enclosedWater(keys[i])) {
                    enclosedWater.set(i);
                }
            }
        }

        public int chunkX() { return chunkX; }
        public int chunkZ() { return chunkZ; }
        public long revision() { return revision; }
        public int size() { return keys.length; }
        public int x(int i) { return (chunkX << 4) | (keys[i] & 15); }
        public int y(int i) { return minY + (keys[i] >>> 8); }
        public int z(int i) { return (chunkZ << 4) | ((keys[i] >>> 4) & 15); }
        public IBlockState before(int i) { return before[i]; }
        public IBlockState after(int i) { return after[i]; }

        /** All six neighbors are proven source water in this very slice. */
        public boolean enclosedWater(int i) { return enclosedWater.get(i); }

        public boolean waterTick(int column) {
            Objects.checkIndex(column, 256);
            return (water[column >>> 6] & (1L << column)) != 0;
        }
    }

    /** Cheap, stackless abort. A partial overlay is never exposed as a valid slice. */
    private static final class MissingInput extends RuntimeException {
        private static final MissingInput INSTANCE = new MissingInput();

        private MissingInput() {
            super(null, null, false, false);
        }
    }

    private static final class Overlay implements MeteoriteTarget {
        private final Scope scope;
        private final Terrain input;
        private final int chunkX, chunkZ;
        private final Random random, magma;
        private final FalloutMode mode;
        private final @Nullable IBlockState material;
        // One index page per changed group of 16 levels. Never allocate a record for a voxel.
        private final int[][] pages;
        private final long[] water = new long[4];
        private int[] keys = new int[64];
        private IBlockState[] before = new IBlockState[64], after = new IBlockState[64];
        private int size;

        Overlay(Scope scope, Terrain input, StructureBoundingBox bounds, PlacedMeteoriteSettings settings,
                Random random, long seed) {
            this.scope = scope;
            this.input = input;
            this.chunkX = bounds.minX >> 4;
            this.chunkZ = bounds.minZ >> 4;
            this.random = random;
            // The live implementation uses World.rand here. A distinct stable substream makes private
            // lava pillars independent of other targets' completion order and unrelated game ticks.
            magma = new MeteoriteRandom(seed ^ 0x4D41474D415FL);
            mode = settings.fallout();
            if (mode == FalloutMode.DEFAULT || mode == FalloutMode.NONE) {
                material = null;
            } else {
                var sample = MeteoritePlacer.sample(settings, bounds);
                var climate = input.climate(sample.getX(), sample.getY(), sample.getZ());
                if (climate == null) throw MissingInput.INSTANCE;
                material = climate.falloutBlock();
            }
            pages = new int[(scope.maxYExclusive() - scope.minY() + 15) >>> 4][];
        }

        private int key(BlockPos pos) {
            if (pos.getX() >> 4 != chunkX || pos.getZ() >> 4 != chunkZ) {
                throw new IllegalStateException("Meteorite operation outside its target");
            }
            return (pos.getY() - scope.minY()) << 8 | (pos.getZ() & 15) << 4 | (pos.getX() & 15);
        }

        private int index(int key) {
            var page = pages[key >>> 12];
            return page == null ? -1 : page[key & 4095] - 1;
        }

        // A still water cell surrounded by six still sources has no edge to activate. Never infer
        // that across a target boundary, from an absent read, or from the original terrain alone.
        private boolean enclosedWater(int key) {
            int x = key & 15, z = (key >>> 4) & 15, y = key >>> 8;
            return x > 0 && x < 15 && z > 0 && z < 15 && y > 0 && y + 1 < scope.maxYExclusive() - scope.minY()
                && source(key - 1) && source(key + 1) && source(key - 16) && source(key + 16)
                && source(key - 256) && source(key + 256);
        }

        private boolean source(int key) {
            int i = index(key);
            return i >= 0 && after[i] == Blocks.WATER.getDefaultState();
        }

        private boolean inside(BlockPos pos) {
            return pos.getY() >= scope.minY() && pos.getY() < scope.maxYExclusive();
        }

        @Override
        public int seaLevel() {
            return scope.seaLevel();
        }

        @Override
        public int craterTop(int x, int z, int fallback) {
            int top = input.topY();
            if (top == MeteoriteTerrain.UNKNOWN) throw MissingInput.INSTANCE;
            if (top == MeteoriteTerrain.EMPTY) return scope.minY() - 1;
            if ((top & 15) != 15 || top < scope.minY() || top > ((scope.maxYExclusive() - 1) | 15)) {
                throw new IllegalArgumentException("Invalid maximum section Y");
            }
            // Above a proven empty section there can only be redundant air writes in this first pass.
            return Math.min(top, scope.maxYExclusive() - 1);
        }

        @Override
        public IBlockState get(BlockPos pos) {
            if (!inside(pos)) return Blocks.AIR.getDefaultState();
            int i = index(key(pos));
            if (i >= 0) return after[i];
            var state = input.get(pos.getX(), pos.getY(), pos.getZ());
            if (state == null) throw MissingInput.INSTANCE;
            return state;
        }

        @Override
        public boolean isAir(BlockPos pos) {
            return isAir(pos, get(pos));
        }

        @Override
        public boolean isAir(BlockPos pos, IBlockState state) {
            return !inside(pos) || input.air(pos.getX(), pos.getY(), pos.getZ(), state);
        }

        @Override
        public boolean replaceable(BlockPos pos, IBlockState state) {
            return inside(pos) && input.replaceable(pos.getX(), pos.getY(), pos.getZ(), state);
        }

        @Override
        public boolean protectedBlock(BlockPos pos, IBlockState state) {
            return !inside(pos) || state.getBlock() == AEBlocks.MYSTERIOUS_CUBE.block()
                || input.protectedBlock(pos.getX(), pos.getY(), pos.getZ(), state);
        }

        @Override
        public boolean snapshots() {
            return false;
        }

        @Override
        public boolean magma() {
            return magma.nextFloat() < 0.075f;
        }

        @Override
        public void waterTick(BlockPos pos) {
            if (inside(pos) && get(pos) == Blocks.WATER.getDefaultState()) {
                int column = key(pos) & 255;
                water[column >>> 6] |= 1L << column;
            }
        }

        @Override
        public void fall(BlockPos pos) {
            fallout(pos, false);
        }

        @Override
        public void inset(BlockPos pos) {
            fallout(pos, true);
        }

        private void fallout(BlockPos pos, boolean inset) {
            float roll = random.nextFloat();
            if (material == null) {
                var block = inset ? Fallout.inset(roll) : Fallout.fall(roll);
                if (block == null) put(pos, AEBlocks.SKY_STONE_BLOCK.block().getDefaultState());
                else {
                    var old = get(pos);
                    if (old.getBlock() != block) put(pos, old, block.getDefaultState());
                }
                return;
            }
            var state = FalloutCopy.copied(material, roll, inset);
            if (state == null) {
                if (inset) roll -= FalloutCopy.BLOCK_THRESHOLD_STEP;
                if (mode == FalloutMode.SAND && roll > FalloutSand.GLASS_THRESHOLD) state = Blocks.GLASS.getDefaultState();
                if (mode == FalloutMode.ICE_SNOW) state = FalloutSnow.other(roll);
            }
            if (state != null) put(pos, state);
        }

        @Override
        public void put(BlockPos pos, IBlockState old, IBlockState state) {
            if (old == state || old.getBlock() == Blocks.BEDROCK || protectedBlock(pos, old)) return;
            int key = key(pos);
            int i = index(key);
            if (i < 0) {
                if (size == keys.length) {
                    keys = Arrays.copyOf(keys, size << 1);
                    before = Arrays.copyOf(before, size << 1);
                    after = Arrays.copyOf(after, size << 1);
                }
                int page = key >>> 12;
                if (pages[page] == null) pages[page] = new int[4096];
                i = size++;
                pages[page][key & 4095] = i + 1;
                keys[i] = key;
                before[i] = old;
            }
            after[i] = state;
        }

        @Override
        public void copy(BlockPos pos, IBlockState old, IBlockState state) {
            put(pos, old, state);
        }
    }
}
