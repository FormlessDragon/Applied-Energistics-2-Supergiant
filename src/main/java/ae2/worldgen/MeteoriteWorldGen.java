package ae2.worldgen;

import ae2.api.features.MeteoriteTerrain;
import ae2.api.features.MeteoriteWarmup;
import ae2.util.MeteoriteCompassSearch;
import ae2.worldgen.meteorite.MeteoriteStructure;
import ae2.worldgen.meteorite.MeteoritesWorldData;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.gen.IChunkGenerator;
import net.minecraftforge.fml.common.IWorldGenerator;
import org.jetbrains.annotations.Nullable;

import java.util.Random;

public final class MeteoriteWorldGen implements IWorldGenerator {
    private static final int GENERATION_SPACING = MeteoriteCompassSearch.REGION_SIZE_CHUNKS;
    private static final int GENERATION_SEPARATION = 8;
    private static final int COMPLETION_RADIUS = MeteoriteTerrain.RADIUS;
    private static final long SALT = 124895654L;
    private static final long LARGE_FEATURE_X_MULTIPLIER = 341873128712L;
    private static final long LARGE_FEATURE_Z_MULTIPLIER = 132897987541L;

    private static void generateChunk(World world, int chunkX, int chunkZ) {
        if (world.isRemote || (world instanceof WorldServer server && MeteoriteTerrain.managed(server))
            || !MeteoriteStructure.isDimensionAllowed(world)) {
            return;
        }

        MeteoritesWorldData worldData = MeteoritesWorldData.get(world);
        if (worldData.hasGenerated(chunkX, chunkZ) || worldData.hasPendingPlacement(chunkX, chunkZ)) {
            return;
        }

        long seed = world.getSeed();
        Random random = MeteoritesWorldData.placementRandom(placementSeed(seed, chunkX, chunkZ));
        if (!isCandidateChunk(seed, chunkX, chunkZ)) {
            worldData.completeChunk(world, chunkX, chunkZ, random);
            return;
        }

        if (world instanceof WorldServer server && worldData.deferCandidate(server, chunkX, chunkZ, random)) {
            return;
        }

        boolean spawned = MeteoriteStructure.trySpawn(world, chunkX, chunkZ, random, worldData);
        if (!spawned) {
            worldData.completeChunk(world, chunkX, chunkZ, random);
            return;
        }

        completeNearbyGeneratedChunks(world, worldData, chunkX, chunkZ);
    }

    /**
     * Predict the horizontal sampling plan from values alone. A null result means the region candidate or
     * the initial spawn roll rejected this chunk. Dimension restrictions and saved data are checked live.
     */
    public static @Nullable MeteoriteWarmup.Plan plan(long worldSeed, int chunkX, int chunkZ) {
        if (!isCandidateChunk(worldSeed, chunkX, chunkZ)) return null;
        return roll(worldSeed, chunkX, chunkZ);
    }

    /** Reverse lookup for a target piece. The last eight columns of each region cannot hold a center.
     * Thus even a 9-wide interval crossing a boundary can only intersect the later region's candidates. */
    public static @Nullable MeteoriteWarmup.Plan planForTarget(long worldSeed, int chunkX, int chunkZ) {
        if (chunkX != (chunkX << 4 >> 4) || chunkZ != (chunkZ << 4 >> 4)) return null;
        ChunkPos center = getRegionCandidate(worldSeed, chunkX + COMPLETION_RADIUS, chunkZ + COMPLETION_RADIUS);
        if (Math.abs(center.x - chunkX) > COMPLETION_RADIUS || Math.abs(center.z - chunkZ) > COMPLETION_RADIUS
            || center.x != (center.x << 4 >> 4) || center.z != (center.z << 4 >> 4)) {
            return null;
        }
        return roll(worldSeed, center.x, center.z);
    }

    private static @Nullable MeteoriteWarmup.Plan roll(long worldSeed, int chunkX, int chunkZ) {
        var random = new Random(placementSeed(worldSeed, chunkX, chunkZ));
        return random.nextBoolean() ? MeteoriteWarmup.Plan.draw(chunkX, chunkZ, random) : null;
    }

    private static boolean isCandidateChunk(long worldSeed, int chunkX, int chunkZ) {
        int spread = GENERATION_SPACING - GENERATION_SEPARATION;
        if (Math.floorMod(chunkX, GENERATION_SPACING) >= spread
            || Math.floorMod(chunkZ, GENERATION_SPACING) >= spread) return false;
        ChunkPos candidate = getRegionCandidate(worldSeed, chunkX, chunkZ);
        return candidate.x == chunkX && candidate.z == chunkZ;
    }

    private static ChunkPos getRegionCandidate(long worldSeed, int chunkX, int chunkZ) {
        int regionX = Math.floorDiv(chunkX, GENERATION_SPACING);
        int regionZ = Math.floorDiv(chunkZ, GENERATION_SPACING);
        Random random = createPlacementRandom(worldSeed, regionX, regionZ);
        int spread = GENERATION_SPACING - GENERATION_SEPARATION;
        int candidateX = regionX * GENERATION_SPACING + random.nextInt(spread);
        int candidateZ = regionZ * GENERATION_SPACING + random.nextInt(spread);
        return new ChunkPos(candidateX, candidateZ);
    }

    private static void completeNearbyGeneratedChunks(World world, MeteoritesWorldData worldData, int chunkX,
                                                      int chunkZ) {
        for (int nearbyChunkX = chunkX - COMPLETION_RADIUS; nearbyChunkX <= chunkX + COMPLETION_RADIUS; nearbyChunkX++) {
            for (int nearbyChunkZ = chunkZ - COMPLETION_RADIUS; nearbyChunkZ <= chunkZ + COMPLETION_RADIUS;
                 nearbyChunkZ++) {
                if (nearbyChunkX == chunkX && nearbyChunkZ == chunkZ) {
                    continue;
                }
                if (worldData.hasGenerated(nearbyChunkX, nearbyChunkZ)
                    || worldData.hasPendingPlacement(nearbyChunkX, nearbyChunkZ)) {
                    worldData.completeChunk(world, nearbyChunkX, nearbyChunkZ,
                        MeteoritesWorldData.placementRandom(placementSeed(world.getSeed(), nearbyChunkX, nearbyChunkZ)));
                }
            }
        }
    }

    /** Natural feature and neighbor placement seed. The center piece uses its separate historical XOR seed. */
    public static long placementSeed(long worldSeed, int chunkX, int chunkZ) {
        return getLargeFeatureSeed(worldSeed, chunkX, chunkZ, 0L);
    }

    private static Random createPlacementRandom(long worldSeed, int regionX, int regionZ) {
        return new Random(getLargeFeatureSeed(worldSeed, regionX, regionZ, SALT));
    }

    private static long getLargeFeatureSeed(long worldSeed, int x, int z, long salt) {
        return worldSeed + salt + (long) x * LARGE_FEATURE_X_MULTIPLIER + (long) z * LARGE_FEATURE_Z_MULTIPLIER;
    }

    @Override
    public void generate(Random random, int chunkX, int chunkZ, World world, IChunkGenerator chunkGenerator,
                         IChunkProvider chunkProvider) {
        generateChunk(world, chunkX, chunkZ);
    }
}
