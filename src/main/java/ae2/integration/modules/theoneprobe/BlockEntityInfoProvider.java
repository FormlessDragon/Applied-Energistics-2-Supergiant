/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2014, AlgorithmX2, All rights reserved.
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

package ae2.integration.modules.theoneprobe;

import ae2.api.integrations.igtooltip.BlockTooltipTarget;
import ae2.api.integrations.igtooltip.TooltipContext;
import ae2.api.integrations.theoneprobe.TopBlockContext;
import ae2.core.AppEng;
import ae2.integration.modules.igtooltip.NetworkDebugProvider;
import ae2.integration.modules.igtooltip.TooltipProviderRegistry;
import mcjty.theoneprobe.api.IProbeHitData;
import mcjty.theoneprobe.api.IProbeInfo;
import mcjty.theoneprobe.api.IProbeInfoProvider;
import mcjty.theoneprobe.api.ProbeMode;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;

/**
 * Handles both ordinary blocks and tile entities.
 */
public final class BlockEntityInfoProvider implements IProbeInfoProvider {
    private final TooltipProviderRegistry providers;

    public BlockEntityInfoProvider() {
        this(new TooltipProviderRegistry(true, true));
    }

    public BlockEntityInfoProvider(TooltipProviderRegistry providers) {
        this.providers = providers;
    }

    @Override
    public String getID() {
        return AppEng.MOD_ID + ":block_entity";
    }

    @Override
    public void addProbeInfo(ProbeMode mode, IProbeInfo probeInfo, EntityPlayer player, World world,
                             IBlockState state, IProbeHitData hit) {
        var target = new BlockTooltipTarget(world, hit.getPos(), state, world.getTileEntity(hit.getPos()));
        var serverData = new NBTTagCompound();
        if (player instanceof EntityPlayerMP) {
            providers.collectBlockData(player, target, serverData);
            if (target.blockEntity() != null) {
                NetworkDebugProvider.provideServerData(player, target.blockEntity(), serverData);
            }
        }
        var context = new TooltipContext(serverData, hit.getHitVec(), player);
        var builder = new TopTooltipBuilder(new TopBlockContext(mode, probeInfo, player, world, state, hit));
        providers.buildBlockBody(target, context, builder);
        if (target.blockEntity() != null) {
            NetworkDebugProvider.addProbeInfoFromServerData(target.blockEntity(), hit.getHitVec(), serverData, builder);
        }
    }
}
