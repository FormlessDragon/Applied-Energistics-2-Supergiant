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

package ae2.debug;

import ae2.core.localization.GuiText;
import ae2.core.localization.PlayerMessages;
import ae2.items.AEBaseItem;
import ae2.util.InteractionUtil;
import ae2.worldgen.meteorite.CraterType;
import ae2.worldgen.meteorite.MeteoritePlacer;
import ae2.worldgen.meteorite.MeteoritesWorldData;
import ae2.worldgen.meteorite.PlacedMeteoriteSettings;
import ae2.worldgen.meteorite.debug.MeteoriteSpawner;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.util.ActionResult;
import net.minecraft.util.EnumActionResult;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import org.jetbrains.annotations.NotNull;

public class MeteoritePlacerItem extends AEBaseItem {

    private static final String MODE_TAG = "mode";

    @Override
    public @NotNull ActionResult<ItemStack> onItemRightClick(World world, EntityPlayer player, @NotNull EnumHand hand) {
        ItemStack stack = player.getHeldItem(hand);

        if (!world.isRemote && InteractionUtil.isInAlternateUseMode(player)) {
            NBTTagCompound tag = stack.getTagCompound();
            if (tag == null) {
                tag = new NBTTagCompound();
                stack.setTagCompound(tag);
            }

            byte mode = (byte) ((getCraterType(stack).ordinal() + 1) % CraterType.values().length);
            tag.setByte(MODE_TAG, mode);
            player.sendMessage(PlayerMessages.MeteoriteModeSet.text(getCraterTypeName(getCraterType(stack))));
            return new ActionResult<>(EnumActionResult.SUCCESS, stack);
        }

        return new ActionResult<>(EnumActionResult.PASS, stack);
    }

    @Override
    public @NotNull EnumActionResult onItemUseFirst(@NotNull EntityPlayer player, World world, @NotNull BlockPos pos, @NotNull EnumFacing side, float hitX,
                                                    float hitY, float hitZ, @NotNull EnumHand hand) {
        if (world.isRemote || player == null) {
            return EnumActionResult.PASS;
        }

        ItemStack stack = player.getHeldItem(hand);
        float coreRadius = world.rand.nextFloat() * 6.0f + 2;
        boolean pureCrater = world.rand.nextFloat() > 0.5f;
        CraterType craterType = getCraterType(stack);

        MeteoriteSpawner spawner = new MeteoriteSpawner();
        PlacedMeteoriteSettings spawned = spawner.trySpawnMeteoriteAtSuitableHeight(world, pos, coreRadius, craterType,
            pureCrater);

        if (spawned == null) {
            player.sendMessage(PlayerMessages.MeteoriteUnsuitableLocation.text());
            return EnumActionResult.FAIL;
        }

        int range = (int) Math.ceil((coreRadius * 2 + 5) * 5f);
        StructureBoundingBox boundingBox = new StructureBoundingBox(pos.getX() - range, pos.getY() - 10,
            pos.getZ() - range, pos.getX() + range, pos.getY() + 10, pos.getZ() + range);

        MeteoritePlacer.place(world, spawned, boundingBox, world.rand);
        MeteoritesWorldData.get(world).addMeteorite((WorldServer) world, spawned);
        syncVisibleChunksToPlayer((WorldServer) world, (EntityPlayerMP) player, spawned.pos());
        player.sendMessage(PlayerMessages.MeteoriteSpawned.text(spawned.pos().getY(), range));
        return EnumActionResult.SUCCESS;
    }

    private void syncVisibleChunksToPlayer(WorldServer world, EntityPlayerMP player, BlockPos center) {
        ChunkPos centerChunk = new ChunkPos(center);
        for (int chunkX = centerChunk.x - 1; chunkX <= centerChunk.x + 1; chunkX++) {
            for (int chunkZ = centerChunk.z - 1; chunkZ <= centerChunk.z + 1; chunkZ++) {
                Chunk chunk = world.getChunk(chunkX, chunkZ);
                player.connection.sendPacket(new SPacketChunkData(chunk, 65535));
            }
        }
    }

    private CraterType getCraterType(ItemStack stack) {
        NBTTagCompound tag = stack.getTagCompound();
        return tag == null ? CraterType.NORMAL : CraterType.fromOrdinal(tag.getByte(MODE_TAG));
    }

    private ITextComponent getCraterTypeName(CraterType craterType) {
        return switch (craterType) {
            case NONE -> GuiText.MeteoriteCraterNone.text();
            case NORMAL -> GuiText.MeteoriteCraterNormal.text();
            case LAVA -> GuiText.MeteoriteCraterLava.text();
            case OBSIDIAN -> GuiText.MeteoriteCraterObsidian.text();
            case WATER -> GuiText.MeteoriteCraterWater.text();
            case SNOW -> GuiText.MeteoriteCraterSnow.text();
            case ICE -> GuiText.MeteoriteCraterIce.text();
        };
    }
}
