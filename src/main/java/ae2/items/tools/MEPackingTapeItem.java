package ae2.items.tools;

import ae2.api.parts.IPart;
import ae2.api.parts.IPartHost;
import ae2.core.definitions.AEItems;
import ae2.items.AEBaseItem;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumActionResult;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.jetbrains.annotations.NotNull;

public class MEPackingTapeItem extends AEBaseItem {
    public MEPackingTapeItem() {
        setMaxStackSize(1);
        setMaxDamage(64);
    }

    private static ItemStack packPart(World world, IPartHost host, Vec3d localHit) {
        var selected = host.selectPartLocal(localHit);
        IPart part = selected.part();
        if (part == null) {
            return ItemStack.EMPTY;
        }
        Item partItem = part.getPartItem().asItem();
        ResourceLocation id = ForgeRegistries.ITEMS.getKey(partItem);
        if (id == null) {
            return ItemStack.EMPTY;
        }
        NBTTagCompound packageTag = new NBTTagCompound();
        packageTag.setBoolean(MEPackageItem.IS_PART_TAG, true);
        packageTag.setString(MEPackageItem.ID_TAG, id.toString());
        NBTTagCompound partTag = new NBTTagCompound();
        part.writeToNBT(partTag);
        packageTag.setTag(MEPackageItem.DATA_TAG, partTag);
        if (!world.isRemote && !host.removePart(part)) {
            return ItemStack.EMPTY;
        }
        ItemStack result = AEItems.PACKAGE.stack();
        result.setTagCompound(packageTag);
        return result;
    }

    private static ItemStack packBlock(World world, BlockPos pos, TileEntity tile) {
        IBlockState state = world.getBlockState(pos);
        Block block = state.getBlock();
        ResourceLocation blockId = ForgeRegistries.BLOCKS.getKey(block);
        if (blockId == null || !block.hasTileEntity(state) || state.getBlockHardness(world, pos) < 0) {
            return ItemStack.EMPTY;
        }
        NBTTagCompound packageTag = new NBTTagCompound();
        packageTag.setBoolean(MEPackageItem.IS_PART_TAG, false);
        packageTag.setString(MEPackageItem.BLOCK_ID_TAG, blockId.toString());
        packageTag.setTag(MEPackageItem.STATE_TAG, NBTUtil.writeBlockState(new NBTTagCompound(), state));
        packageTag.setTag(MEPackageItem.DATA_TAG, tile.writeToNBT(new NBTTagCompound()));
        if (!world.isRemote) {
            world.removeTileEntity(pos);
            if (!world.setBlockToAir(pos)) {
                tile.validate();
                world.setTileEntity(pos, tile);
                return ItemStack.EMPTY;
            }
        }
        ItemStack result = AEItems.PACKAGE.stack();
        result.setTagCompound(packageTag);
        return result;
    }

    @Override
    public @NotNull EnumActionResult onItemUseFirst(EntityPlayer player, @NotNull World world, @NotNull BlockPos pos, @NotNull EnumFacing side, float hitX,
                                                    float hitY, float hitZ, @NotNull EnumHand hand) {
        if (!player.isSneaking()) {
            return EnumActionResult.PASS;
        }
        TileEntity tile = world.getTileEntity(pos);
        if (tile == null) {
            return EnumActionResult.PASS;
        }
        if (!world.isBlockModifiable(player, pos) || !player.canPlayerEdit(pos, side, player.getHeldItem(hand))) {
            return EnumActionResult.FAIL;
        }
        ItemStack packageStack;
        if (tile instanceof IPartHost partHost) {
            packageStack = packPart(world, partHost, new Vec3d(hitX, hitY, hitZ));
        } else {
            packageStack = packBlock(world, pos, tile);
        }
        if (packageStack.isEmpty()) {
            return EnumActionResult.PASS;
        }
        if (!world.isRemote) {
            if (!player.addItemStackToInventory(packageStack)) {
                player.dropItem(packageStack, false);
            }
            player.getHeldItem(hand).damageItem(1, player);
        }
        return EnumActionResult.SUCCESS;
    }
}
