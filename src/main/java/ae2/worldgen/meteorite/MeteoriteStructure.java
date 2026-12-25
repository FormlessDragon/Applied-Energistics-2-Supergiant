/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2021, TeamAppliedEnergistics, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteTerrain;
import ae2.api.features.MeteoriteWarmup;
import ae2.core.AEConfig;
import ae2.util.ChunkSections;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import com.google.common.math.StatsAccumulator;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.BiomeDictionary;
import net.minecraftforge.common.BiomeDictionary.Type;
import org.jetbrains.annotations.Nullable;

import java.util.Random;
import java.util.function.BooleanSupplier;

public class MeteoriteStructure {

    public static boolean trySpawn(World world, int chunkX, int chunkZ, Random random,
                                   MeteoritesWorldData worldData) {
        if ((world instanceof WorldServer server && MeteoriteTerrain.managed(server)) || !isDimensionAllowed(world)) {
            return false;
        }

        if (!random.nextBoolean()) {
            return false;
        }

        return forceSpawn(world, chunkX, chunkZ, random, worldData);
    }

    public static boolean forceSpawn(World world, int chunkX, int chunkZ, Random random,
                                     MeteoritesWorldData worldData) {
        if (!isDimensionAllowed(world)) {
            return false;
        }
        if (!(world instanceof WorldServer worldServer)) {
            return false;
        }

        var plan = MeteoriteWarmup.Plan.draw(chunkX, chunkZ, random);
        int centerX = plan.centerX();
        int centerZ = plan.centerZ();
        float radius = plan.radius();
        int yOffset = (int) Math.ceil(radius) + 1;
        MeteoriteWarmup.beforeCenter(worldServer, plan);
        Biome spawnBiome = world.getBiome(new BlockPos(centerX, world.getSeaLevel(), centerZ));
        int centerY = getMeteoriteCenterY(world, plan, yOffset, spawnBiome);

        BlockPos pos = new BlockPos(centerX, centerY, centerZ);
        boolean craterLake = locateWaterAroundTheCrater(world, plan, centerY);
        CraterType craterType = determineCraterType(spawnBiome, random);
        boolean pureCrater = random.nextFloat() > 0.9f;
        FalloutMode fallout = FalloutMode.fromBiome(spawnBiome);

        PlacedMeteoriteSettings settings = new PlacedMeteoriteSettings(pos, radius, craterType, fallout, pureCrater,
            craterLake);
        worldData.addMeteorite(worldServer, settings);
        var placement = MeteoritesWorldData.placementRandom(centerSeed(world, chunkX, chunkZ));
        worldData.completeChunk(world, chunkX, chunkZ, placement);
        return true;
    }

    static long centerSeed(World world, int chunkX, int chunkZ) {
        return centerSeed(world.getSeed(), chunkX, chunkZ);
    }

    static long centerSeed(long seed, int chunkX, int chunkZ) {
        return seed ^ ((long) chunkX * 341873128712L) ^ ((long) chunkZ * 132897987541L);
    }

    public static boolean isDimensionAllowed(World world) {
        int dim = world.provider.getDimension();
        int[] whitelist = getMeteoriteDimensionWhitelist();
        for (int allowed : whitelist) {
            if (allowed == dim) {
                return true;
            }
        }
        return false;
    }

    static boolean locateWaterAroundTheCrater(World world, BlockPos pos, float radius) {
        return locateWaterAroundTheCrater(world, new MeteoriteWarmup.Plan(pos.getX(), pos.getZ(), radius), pos.getY());
    }

    private static boolean locateWaterAroundTheCrater(World world, MeteoriteWarmup.Plan plan, int centerY) {
        int seaLevel = world.getSeaLevel();
        if (world instanceof WorldServer server) {
            MeteoriteWarmup.beforeRim(server, plan, centerY, seaLevel);
        }
        var oceanFloor = new OceanFloorScan(world);
        return plan.visitRim(centerY, seaLevel, (x, z) -> oceanFloor.find(x, z, seaLevel) < seaLevel);
    }

    static CraterType determineCraterType(Biome biome, Random random) {
        return determineCraterType(biome.getDefaultTemperature(), BiomeDictionary.hasType(biome, Type.OCEAN),
            biome::getEnableSnow, biome::canRain, random);
    }

    static CraterType determineCraterType(float temp, boolean ocean, BooleanSupplier snowEnabled,
                                          BooleanSupplier rain, Random random) {
        if (ocean) {
            return CraterType.NONE;
        }

        boolean specialMeteor = random.nextFloat() > 0.5f;
        if (!specialMeteor) {
            return CraterType.NORMAL;
        }

        boolean canSnow = snowEnabled.getAsBoolean();
        if (temp >= 1.0f) {
            boolean lava = random.nextFloat() > 0.5f;
            if (!rain.getAsBoolean()) {
                return lava ? CraterType.LAVA : CraterType.NORMAL;
            } else if (!canSnow) {
                boolean obsidian = random.nextFloat() > 0.75f;
                CraterType alternativeObsidian = obsidian ? CraterType.OBSIDIAN : CraterType.LAVA;
                return lava ? alternativeObsidian : CraterType.NORMAL;
            }
        }

        if (temp < 1.0f && temp >= 0.2f) {
            boolean lake = random.nextFloat() > 0.25f;
            boolean lava = random.nextFloat() > 0.8f;
            if (!rain.getAsBoolean()) {
                return lava ? CraterType.LAVA : CraterType.NORMAL;
            } else if (!canSnow) {
                boolean obsidian = random.nextFloat() > 0.75f;
                CraterType alternativeObsidian = obsidian ? CraterType.OBSIDIAN : CraterType.LAVA;
                CraterType craterLake = lake ? CraterType.WATER : CraterType.NORMAL;
                return lava ? alternativeObsidian : craterLake;
            } else {
                boolean snow = random.nextFloat() > 0.75f;
                CraterType water = lake ? CraterType.WATER : CraterType.NORMAL;
                return snow ? CraterType.SNOW : water;
            }
        }

        if (temp < 0.2f) {
            boolean lake = random.nextFloat() > 0.25f;
            boolean lava = random.nextFloat() > 0.95f;
            boolean frozen = random.nextFloat() > 0.25f;
            if (!rain.getAsBoolean()) {
                return lava ? CraterType.LAVA : CraterType.NORMAL;
            } else if (!canSnow) {
                CraterType frozenLake = frozen ? CraterType.ICE : CraterType.WATER;
                CraterType craterLake = lake ? frozenLake : CraterType.NORMAL;
                return lava ? CraterType.LAVA : craterLake;
            } else {
                CraterType snowCovered = lake ? CraterType.SNOW : CraterType.NORMAL;
                return lava ? CraterType.LAVA : snowCovered;
            }
        }

        return CraterType.NORMAL;
    }

    static int getMeteoriteCenterY(World world, int centerX, int centerZ, float radius, int yOffset,
                                   Biome spawnBiome) {
        return getMeteoriteCenterY(world, new MeteoriteWarmup.Plan(centerX, centerZ, radius), yOffset, spawnBiome);
    }

    private static int getMeteoriteCenterY(World world, MeteoriteWarmup.Plan plan, int yOffset, Biome spawnBiome) {
        int centerX = plan.centerX();
        int centerZ = plan.centerZ();
        boolean ocean = BiomeDictionary.hasType(spawnBiome, Type.OCEAN);
        StatsAccumulator stats = new StatsAccumulator();
        int scanRadius = plan.scanRadius();
        var oceanFloor = ocean ? new OceanFloorScan(world) : null;
        var surfacePos = new BlockPos.MutableBlockPos();
        for (int x = -scanRadius; x <= scanRadius; x++) {
            for (int z = -scanRadius; z <= scanRadius; z++) {
                int height = ocean ? oceanFloor.find(centerX + x, centerZ + z, Integer.MIN_VALUE)
                    : world.getTopSolidOrLiquidBlock(surfacePos.setPos(centerX + x, 0, centerZ + z)).getY();
                stats.add(height);
            }
        }

        return centerY(stats, world.getChunk(centerX >> 4, centerZ >> 4), yOffset);
    }

    static int centerY(StatsAccumulator stats, Chunk centerChunk, int yOffset) {
        return centerY(stats, ChunkSections.minBlockY(centerChunk, Integer.MAX_VALUE), yOffset);
    }

    static int centerY(StatsAccumulator stats, int minSectionY, int yOffset) {
        int centerY = (int) stats.mean();
        if (stats.populationVariance() > 5.0d) {
            centerY -= (int) Math.round((stats.mean() - stats.min()) * 0.75d);
        }

        int floorY = minSectionY == Integer.MAX_VALUE ? centerY : minSectionY;
        return Math.max(floorY + yOffset, centerY - yOffset);
    }

    static final class OceanFloorScan {
        private final World world;
        private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        private int chunkX = Integer.MIN_VALUE;
        private int chunkZ;
        private int lowestSectionY;

        OceanFloorScan(World world) {
            this.world = world;
        }

        int find(int x, int z, int stopBelow) {
            return find(x, z, stopBelow, null);
        }

        int find(int x, int z, int stopBelow, @Nullable Chunk loaded) {
            int seaLevel = world.getSeaLevel();
            // Loading a different chunk can populate the previous one. Only reuse the section bound for
            // consecutive columns in this chunk, and never share it between the center and rim scans.
            if (chunkX != (x >> 4) || chunkZ != (z >> 4)) {
                chunkX = x >> 4;
                chunkZ = z >> 4;
                var chunk = loaded != null ? loaded : world.getChunk(chunkX, chunkZ);
                lowestSectionY = ChunkSections.minBlockY(chunk, Integer.MAX_VALUE);
            }
            int minY = Math.min(seaLevel, lowestSectionY == Integer.MAX_VALUE ? world.getSeaLevel() : lowestSectionY);
            for (int y = seaLevel; y > minY; y--) {
                // A custom block query can unload its own chunk. The survey discards this column on return.
                if (loaded != null && !MeteoritePlacementQueue.ready(loaded)) break;
                // The rim only needs to know whether the floor is below the original sea level.
                if (y < stopBelow || world.getBlockState(cursor.setPos(x, y, z)).getMaterial().blocksMovement()) {
                    return y;
                }
            }
            return minY;
        }
    }

    private static int[] getMeteoriteDimensionWhitelist() {
        return AEConfig.instance().getMeteoriteDimensionWhitelist();
    }
}
