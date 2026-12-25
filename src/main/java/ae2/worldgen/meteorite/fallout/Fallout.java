/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2015, AlgorithmX2, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.worldgen.meteorite.fallout;

import ae2.worldgen.meteorite.MeteoriteBlockPutter;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.Random;

public class Fallout {
    protected final MeteoriteBlockPutter putter;
    protected final IBlockState skyStone;
    protected final Random random;

    public Fallout(MeteoriteBlockPutter putter, IBlockState skyStone, Random random) {
        this.putter = putter;
        this.skyStone = skyStone;
        this.random = random;
    }

    public int adjustCrater() {
        return 0;
    }

    public void getRandomFall(World world, BlockPos pos) {
        putter.put(world, pos, fall(random.nextFloat()));
    }

    public static Block fall(float roll) {
        if (roll > 0.9f) return Blocks.STONE;
        if (roll > 0.8f) return Blocks.COBBLESTONE;
        return roll > 0.7f ? Blocks.DIRT : Blocks.GRAVEL;
    }

    public void getRandomInset(World world, BlockPos pos) {
        var block = inset(random.nextFloat());
        if (block == null) putter.put(world, pos, skyStone);
        else putter.put(world, pos, block);
    }

    /** Null selects the caller's exact sky stone state. */
    public static @Nullable Block inset(float roll) {
        if (roll > 0.9f) return Blocks.COBBLESTONE;
        if (roll > 0.8f) return Blocks.STONE;
        if (roll > 0.7f) return Blocks.GRASS;
        if (roll > 0.6f) return null;
        return roll > 0.5f ? Blocks.GRAVEL : Blocks.AIR;
    }
}
