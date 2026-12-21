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

import ae2.core.AEConfig;
import ae2.util.ChunkSections;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import com.google.common.math.StatsAccumulator;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraftforge.common.BiomeDictionary;
import net.minecraftforge.common.BiomeDictionary.Type;

import java.util.Random;

public class MeteoriteStructure {

    public static boolean trySpawn(World world, int chunkX, int chunkZ, Random random,
                                   MeteoritesWorldData worldData) {
        if (!isDimensionAllowed(world)) {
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

        int centerX = (chunkX << 4) + random.nextInt(16);
        int centerZ = (chunkZ << 4) + random.nextInt(16);
        float radius = 2.0f + random.nextFloat() * 6.0f;
        int yOffset = (int) Math.ceil(radius) + 1;
        Biome spawnBiome = world.getBiome(new BlockPos(centerX, world.getSeaLevel(), centerZ));
        int centerY = getMeteoriteCenterY(world, centerX, centerZ, radius, yOffset, spawnBiome);

        BlockPos pos = new BlockPos(centerX, centerY, centerZ);
        boolean craterLake = locateWaterAroundTheCrater(world, pos, radius);
        CraterType craterType = determineCraterType(spawnBiome, random);
        boolean pureCrater = random.nextFloat() > 0.9f;
        FalloutMode fallout = FalloutMode.fromBiome(spawnBiome);

        PlacedMeteoriteSettings settings = new PlacedMeteoriteSettings(pos, radius, craterType, fallout, pureCrater,
            craterLake);
        worldData.addMeteorite(worldServer, settings);
        worldData.completeChunk(world, chunkX, chunkZ, createChunkRandom(world, chunkX, chunkZ));
        return true;
    }

    private static Random createChunkRandom(World world, int chunkX, int chunkZ) {
        long seed = world.getSeed() ^ ((long) chunkX * 341873128712L) ^ ((long) chunkZ * 132897987541L);
        return new Random(seed);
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
        int seaLevel = world.getSeaLevel();
        int maxY = seaLevel - 1;
        double h = pos.getY() - radius + 1;
        var oceanFloor = new OceanFloorScan(world);
        for (int dx = -32; dx <= 32; dx++) {
            int dxSquared = dx * dx;
            // Reject rows outside the ring using the closest and farthest possible z, without rounding radii.
            if (maxY <= h + dxSquared * 0.0175 || maxY >= h + (dxSquared + 32 * 32) * 0.02) {
                continue;
            }
            for (int dz = -32; dz <= 32; dz++) {
                int distanceFrom = dxSquared + dz * dz;
                if (maxY > h + distanceFrom * 0.0175 && maxY < h + distanceFrom * 0.02
                    && oceanFloor.find(pos.getX() + dx, pos.getZ() + dz, seaLevel) < seaLevel) {
                    return true;
                }
            }
        }
        return false;
    }

    private static CraterType determineCraterType(Biome biome, Random random) {
        float temp = biome.getDefaultTemperature();
        if (BiomeDictionary.hasType(biome, Type.OCEAN)) {
            return CraterType.NONE;
        }

        boolean specialMeteor = random.nextFloat() > 0.5f;
        if (!specialMeteor) {
            return CraterType.NORMAL;
        }

        boolean canSnow = biome.getEnableSnow();
        if (temp >= 1.0f) {
            boolean lava = random.nextFloat() > 0.5f;
            if (!biome.canRain()) {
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
            if (!biome.canRain()) {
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
            if (!biome.canRain()) {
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
        boolean ocean = BiomeDictionary.hasType(spawnBiome, Type.OCEAN);
        StatsAccumulator stats = new StatsAccumulator();
        int scanRadius = Math.max(1, (int) (radius * 2.0f));
        var oceanFloor = ocean ? new OceanFloorScan(world) : null;
        var surfacePos = new BlockPos.MutableBlockPos();
        for (int x = -scanRadius; x <= scanRadius; x++) {
            for (int z = -scanRadius; z <= scanRadius; z++) {
                int height = ocean ? oceanFloor.find(centerX + x, centerZ + z, Integer.MIN_VALUE)
                    : world.getTopSolidOrLiquidBlock(surfacePos.setPos(centerX + x, 0, centerZ + z)).getY();
                stats.add(height);
            }
        }

        int centerY = (int) stats.mean();
        if (stats.populationVariance() > 5.0d) {
            centerY -= (int) Math.round((stats.mean() - stats.min()) * 0.75d);
        }

        int floorY = ChunkSections.minBlockY(world.getChunk(centerX >> 4, centerZ >> 4), centerY);
        return Math.max(floorY + yOffset, centerY - yOffset);
    }

    private static final class OceanFloorScan {
        private final World world;
        private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        private int chunkX = Integer.MIN_VALUE;
        private int chunkZ;
        private int lowestSectionY;

        private OceanFloorScan(World world) {
            this.world = world;
        }

        private int find(int x, int z, int stopBelow) {
            int seaLevel = world.getSeaLevel();
            // Loading a different chunk can populate the previous one. Only reuse the section bound for
            // consecutive columns in this chunk, and never share it between the center and rim scans.
            if (chunkX != (x >> 4) || chunkZ != (z >> 4)) {
                chunkX = x >> 4;
                chunkZ = z >> 4;
                lowestSectionY = ChunkSections.minBlockY(world.getChunk(chunkX, chunkZ), Integer.MAX_VALUE);
            }
            int minY = Math.min(seaLevel, lowestSectionY == Integer.MAX_VALUE ? world.getSeaLevel() : lowestSectionY);
            for (int y = seaLevel; y > minY; y--) {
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
