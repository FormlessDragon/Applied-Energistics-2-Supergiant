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

package ae2.worldgen.meteorite.fallout;

import ae2.worldgen.meteorite.MeteoriteBlockPutter;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraftforge.common.BiomeDictionary;
import net.minecraftforge.common.BiomeDictionary.Type;
import org.jetbrains.annotations.Nullable;

import java.util.Random;

public class FalloutCopy extends Fallout {
    private static final float SPECIFIED_BLOCK_THRESHOLD = 0.9f;
    private static final float AIR_BLOCK_THRESHOLD = 0.8f;
    public static final float BLOCK_THRESHOLD_STEP = 0.1f;

    private final IBlockState block;
    private final MeteoriteBlockPutter putter;

    public FalloutCopy(World world, BlockPos pos, MeteoriteBlockPutter putter, IBlockState skyStone,
                       Random random) {
        super(putter, skyStone, random);
        this.putter = putter;
        block = material(world.getBiome(pos));
    }

    public static IBlockState material(Biome biome) {
        if (BiomeDictionary.hasType(biome, Type.MESA)) {
            return Blocks.HARDENED_CLAY.getDefaultState();
        } else if (BiomeDictionary.hasType(biome, Type.SNOWY)) {
            return Blocks.SNOW.getDefaultState();
        } else if (BiomeDictionary.hasType(biome, Type.BEACH) || BiomeDictionary.hasType(biome, Type.SANDY)) {
            return Blocks.SAND.getDefaultState();
        } else if (BiomeDictionary.hasType(biome, Type.PLAINS) || BiomeDictionary.hasType(biome, Type.FOREST)) {
            return Blocks.DIRT.getDefaultState();
        } else {
            return Blocks.COBBLESTONE.getDefaultState();
        }
    }

    @Override
    public void getRandomFall(World world, BlockPos pos) {
        place(world, pos, false);
    }

    public void getOther(World world, BlockPos pos, float a) {
    }

    @Override
    public void getRandomInset(World world, BlockPos pos) {
        place(world, pos, true);
    }

    private void place(World world, BlockPos pos, boolean inset) {
        float a = random.nextFloat();
        var state = copied(block, a, inset);
        if (state != null) putter.put(world, pos, state);
        else getOther(world, pos, inset ? a - BLOCK_THRESHOLD_STEP : a);
    }

    public static @Nullable IBlockState copied(IBlockState block, float roll, boolean inset) {
        if (roll > SPECIFIED_BLOCK_THRESHOLD) return block;
        return inset && roll > AIR_BLOCK_THRESHOLD ? Blocks.AIR.getDefaultState() : null;
    }
}
