package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteWarmup;
import ae2.api.features.MeteoriteWarmup.Plan;
import ae2.worldgen.MeteoriteWorldGen;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import com.google.common.math.StatsAccumulator;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.util.Constants.NBT;

import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** One natural candidate. Only values cross tick and save boundaries, never a world, biome or chunk. */
final class MeteoriteSurvey {
    private final long seed;
    private final Plan plan;
    private final long randomState;
    private final int width;
    private CraterType crater;
    private FalloutMode fallout;
    private boolean pure;
    // Keep the original ordered samples until the height is final. At most 31 x 31 ints.
    private int[] heights;
    private int sampled;
    private int centerY, seaLevel;
    private int[] rim;
    private int nextRim;
    private boolean lake;

    MeteoriteSurvey(long seed, int x, int z, MeteoriteRandom random) {
        this.seed = seed;
        plan = Plan.draw(x, z, random);
        randomState = random.state();
        width = 2 * plan.scanRadius() + 1;
    }

    Plan plan() {
        return plan;
    }

    boolean finished() {
        return rim != null && (lake || nextRim == rim.length);
    }

    PlacedMeteoriteSettings settings() {
        if (!finished()) throw new IllegalStateException("Incomplete meteorite survey");
        return new PlacedMeteoriteSettings(new BlockPos(plan.centerX(), centerY, plan.centerZ()), plan.radius(),
            crater, fallout, pure, lake);
    }

    // RIM preserves the original short circuit. A missing column is neither dry land nor water.
    int advance(WorldServer world, Chunk center, int limit, long deadline, BooleanSupplier open) {
        var provider = world.getChunkProvider();
        if (crater == null) {
            var biome = world.getBiome(new BlockPos(plan.centerX(), world.getSeaLevel(), plan.centerZ()));
            if (!open.getAsBoolean()) return 0;
            var random = MeteoriteRandom.restore(randomState);
            crater = MeteoriteStructure.determineCraterType(biome, random);
            pure = random.nextFloat() > 0.9f;
            fallout = FalloutMode.fromBiome(biome);
            heights = new int[width * width];
            return 1;
        }

        int steps = 0;
        BlockPos.MutableBlockPos surface = null;
        MeteoriteStructure.OceanFloorScan ocean = null;
        while (steps < limit && open.getAsBoolean()) {
            if (steps > 0 && (steps & 7) == 0 && System.nanoTime() - deadline >= 0) break;
            if (rim == null && sampled == heights.length) {
                var stats = new StatsAccumulator();
                for (int height : heights) stats.add(height);
                centerY = MeteoriteStructure.centerY(stats, center, (int) Math.ceil(plan.radius()) + 1);
                seaLevel = world.getSeaLevel();
                MeteoriteWarmup.beforeRim(world, plan, centerY, seaLevel);
                if (!open.getAsBoolean()) return steps;
                rim = rimColumns();
                heights = null;
                return steps + 1;
            }
            int x, z;
            if (rim == null) {
                x = plan.centerX() - plan.scanRadius() + sampled / width;
                z = plan.centerZ() - plan.scanRadius() + sampled % width;
            } else {
                int offset = rim[nextRim];
                x = plan.centerX() + (offset >> 8) - 32;
                z = plan.centerZ() + (offset & 255) - 32;
            }
            long key = ChunkPos.asLong(x >> 4, z >> 4);
            Chunk chunk = provider.loadedChunks.get(key);
            if (!MeteoritePlacementQueue.ready(chunk)) break;
            int height;
            if (rim != null || crater == CraterType.NONE) {
                if (ocean == null) ocean = new MeteoriteStructure.OceanFloorScan(world);
                height = ocean.find(x, z, rim == null ? Integer.MIN_VALUE : seaLevel, chunk);
            } else {
                // Modded worlds can override the surface definition and vertical bounds.
                if (surface == null) surface = new BlockPos.MutableBlockPos();
                height = world.getTopSolidOrLiquidBlock(surface.setPos(x, 0, z)).getY();
            }
            if (!open.getAsBoolean() || !MeteoritePlacementQueue.ready(chunk)
                || provider.loadedChunks.get(key) != chunk) break;
            if (rim == null) {
                heights[sampled++] = height;
            } else {
                lake = height < seaLevel;
                nextRim++;
                if (finished()) return steps + 1;
            }
            steps++;
        }
        return steps;
    }

    private int[] rimColumns() {
        var columns = new IntArrayList();
        plan.visitRim(centerY, seaLevel, (x, z) -> {
            columns.add(((x - plan.centerX() + 32) << 8) | (z - plan.centerZ() + 32));
            return false;
        });
        return columns.toIntArray();
    }

    NBTTagCompound write(long key) {
        var row = new NBTTagCompound();
        row.setLong("chunk", key);
        row.setLong("seed", seed);
        if (crater != null) {
            row.setString("crater", crater.name());
            row.setString("fallout", fallout.name());
            row.setBoolean("pure", pure);
            if (rim == null) {
                row.setIntArray("heights", Arrays.copyOf(heights, sampled));
            } else {
                row.setInteger("centerY", centerY);
                row.setInteger("seaLevel", seaLevel);
                row.setInteger("nextRim", nextRim);
            }
        }
        return row;
    }

    static MeteoriteSurvey read(NBTTagCompound row) {
        if (!row.hasKey("chunk", NBT.TAG_LONG) || !row.hasKey("seed", NBT.TAG_LONG)) {
            throw new IllegalArgumentException("Invalid meteorite survey origin");
        }
        long key = row.getLong("chunk"), seed = row.getLong("seed");
        int x = (int) key, z = (int) (key >>> 32);
        var random = new MeteoriteRandom(MeteoriteWorldGen.placementSeed(seed, x, z));
        if (!random.nextBoolean() || MeteoriteWorldGen.plan(seed, x, z) == null) {
            throw new IllegalArgumentException("Invalid meteorite survey candidate");
        }
        var result = new MeteoriteSurvey(seed, x, z, random);
        if (!row.hasKey("crater") && row.getKeySet().size() == 2) return result;
        if (!row.hasKey("crater", NBT.TAG_STRING) || !row.hasKey("fallout", NBT.TAG_STRING)
            || !row.hasKey("pure", NBT.TAG_BYTE)) throw new IllegalArgumentException("Invalid meteorite survey biome");
        result.crater = CraterType.valueOf(row.getString("crater"));
        result.fallout = FalloutMode.valueOf(row.getString("fallout"));
        result.pure = row.getBoolean("pure");
        if (row.hasKey("heights", NBT.TAG_INT_ARRAY) && !row.hasKey("centerY") && !row.hasKey("seaLevel")
            && !row.hasKey("nextRim")) {
            int[] heights = row.getIntArray("heights");
            int count = result.width * result.width;
            if (heights.length > count) throw new IllegalArgumentException("Too many meteorite surface samples");
            result.heights = Arrays.copyOf(heights, count);
            result.sampled = heights.length;
        } else {
            if (row.hasKey("heights") || !row.hasKey("centerY", NBT.TAG_INT)
                || !row.hasKey("seaLevel", NBT.TAG_INT) || !row.hasKey("nextRim", NBT.TAG_INT)) {
                throw new IllegalArgumentException("Incomplete meteorite rim survey");
            }
            result.centerY = row.getInteger("centerY");
            result.seaLevel = row.getInteger("seaLevel");
            result.rim = result.rimColumns();
            result.nextRim = row.getInteger("nextRim");
            if (result.nextRim < 0 || result.nextRim >= result.rim.length) {
                throw new IllegalArgumentException("Invalid meteorite rim cursor");
            }
        }
        return result;
    }
}
