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

package ae2.helpers.patternprovider;

import ae2.api.behaviors.ExternalStorageStrategy;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEKeyType;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import org.jetbrains.annotations.Nullable;

class PatternProviderTargetCache {
    private final EnumFacing side;
    private final IActionSource src;
    private final Reference2ObjectMap<AEKeyType, ExternalStorageStrategy> strategies;

    PatternProviderTargetCache(WorldServer level, BlockPos pos, EnumFacing side, IActionSource src) {
        this.side = side;
        this.src = src;
        this.strategies = PatternProviderTargets.extensions(level, pos, side);
    }

    @Nullable
    PatternProviderTarget find(@Nullable TileEntity tile) {
        return PatternProviderTargets.get(tile, this.side, this.src, this.strategies);
    }
}
