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

package ae2.spatial;

import ae2.core.definitions.AEBlocks;
import ae2.init.worldgen.InitBiomes;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.EnumCreatureType;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkPrimer;
import net.minecraft.world.gen.IChunkGenerator;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.NotNull;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class SpatialStorageChunkGenerator implements IChunkGenerator {

    public static final int HEIGHT = 256;

    private final World world;

    public SpatialStorageChunkGenerator(World world) {
        this.world = world;
    }

    @Override
    public @NotNull Chunk generateChunk(int x, int z) {
        ChunkPrimer primer = new ChunkPrimer();
        IBlockState matrixFrame = AEBlocks.MATRIX_FRAME.block().getDefaultState();
        for (int localX = 0; localX < 16; localX++) {
            for (int localZ = 0; localZ < 16; localZ++) {
                for (int y = 0; y < HEIGHT; y++) {
                    primer.setBlockState(localX, y, localZ, matrixFrame);
                }
            }
        }
        Chunk chunk = new Chunk(this.world, primer, x, z);
        byte[] biomeArray = chunk.getBiomeArray();
        byte biomeId = (byte) Biome.getIdForBiome(InitBiomes.getSpatialBiome());
        Arrays.fill(biomeArray, biomeId);
        chunk.generateSkylightMap();
        return chunk;
    }

    @Override
    public void populate(int x, int z) {
    }

    @Override
    public boolean generateStructures(@NotNull Chunk chunkIn, int x, int z) {
        return false;
    }

    @Override
    public @NotNull List<Biome.SpawnListEntry> getPossibleCreatures(@NotNull EnumCreatureType creatureType, @NotNull BlockPos pos) {
        return Collections.emptyList();
    }

    @Nullable
    @Override
    public BlockPos getNearestStructurePos(@NotNull World worldIn, @NotNull String structureName, @NotNull BlockPos position,
                                           boolean findUnexplored) {
        return null;
    }

    @Override
    public void recreateStructures(@NotNull Chunk chunkIn, int x, int z) {
    }

    @Override
    public boolean isInsideStructure(@NotNull World worldIn, @NotNull String structureName, @NotNull BlockPos pos) {
        return false;
    }
}
