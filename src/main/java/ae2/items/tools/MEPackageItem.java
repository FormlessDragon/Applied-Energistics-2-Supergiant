package ae2.items.tools;

import ae2.api.parts.IPart;
import ae2.api.parts.IPartItem;
import ae2.api.parts.PartHelper;
import ae2.core.localization.InGameTooltip;
import ae2.items.AEBaseItem;
import ae2.parts.PartPlacement;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.util.ITooltipFlag;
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
import net.minecraft.util.text.TextFormatting;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.jetbrains.annotations.NotNull;

import java.util.List;

public class MEPackageItem extends AEBaseItem {
    static final String IS_PART_TAG = "isPart";
    static final String ID_TAG = "id";
    static final String BLOCK_ID_TAG = "blockId";
    static final String STATE_TAG = "state";
    static final String DATA_TAG = "data";

    public MEPackageItem() {
        setMaxStackSize(1);
    }

    private static boolean restoreBlock(World world, BlockPos pos, NBTTagCompound tag) {
        if (!tag.hasKey(BLOCK_ID_TAG, 8) || !tag.hasKey(STATE_TAG, 10) || !tag.hasKey(DATA_TAG, 10)) {
            return false;
        }

        ResourceLocation blockId = getResourceLocation(tag.getString(BLOCK_ID_TAG));
        Block block = blockId == null ? null : ForgeRegistries.BLOCKS.getValue(blockId);
        if (block == null || !world.mayPlace(block, pos, false, EnumFacing.UP, null)) {
            return false;
        }
        IBlockState state = NBTUtil.readBlockState(tag.getCompoundTag(STATE_TAG));
        if (state.getBlock() != block || !block.hasTileEntity(state)) {
            return false;
        }
        if (world.isRemote) {
            return true;
        }
        IBlockState previousState = world.getBlockState(pos);
        if (!world.setBlockState(pos, state, 3)) {
            return false;
        }
        TileEntity tile = world.getTileEntity(pos);
        if (tile == null) {
            world.setBlockState(pos, previousState, 3);
            return false;
        }
        NBTTagCompound data = tag.getCompoundTag(DATA_TAG).copy();
        data.setInteger("x", pos.getX());
        data.setInteger("y", pos.getY());
        data.setInteger("z", pos.getZ());
        tile.readFromNBT(data);
        tile.markDirty();
        world.notifyBlockUpdate(pos, state, state, 3);
        return true;
    }

    private static String getPackedDeviceName(ItemStack stack) {
        NBTTagCompound tag = stack.getTagCompound();
        if (tag == null) {
            return null;
        }

        if (tag.getBoolean(IS_PART_TAG)) {
            Item item = getItem(tag.getString(ID_TAG));
            if (item == null) {
                return null;
            }
            return new ItemStack(item).getDisplayName();
        }

        Block block = getBlock(tag.getString(BLOCK_ID_TAG));
        if (block == null) {
            return null;
        }
        return new ItemStack(block).getDisplayName();
    }

    private static Item getItem(String id) {
        ResourceLocation resourceLocation = getResourceLocation(id);
        return resourceLocation == null ? null : ForgeRegistries.ITEMS.getValue(resourceLocation);
    }

    private static Block getBlock(String id) {
        ResourceLocation resourceLocation = getResourceLocation(id);
        return resourceLocation == null ? null : ForgeRegistries.BLOCKS.getValue(resourceLocation);
    }

    private static ResourceLocation getResourceLocation(String id) {
        try {
            return new ResourceLocation(id);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    protected void addCheckedInformation(ItemStack stack, World world, List<String> lines,
                                         ITooltipFlag advancedTooltips) {
        super.addCheckedInformation(stack, world, lines, advancedTooltips);

        String deviceName = getPackedDeviceName(stack);
        if (deviceName == null) {
            lines.add(TextFormatting.RED + InGameTooltip.PackagedDeviceInvalid.getLocal());
            return;
        }

        lines.add(TextFormatting.GRAY + InGameTooltip.PackagedDevice.getLocal(deviceName));
    }

    @Override
    public @NotNull EnumActionResult onItemUseFirst(EntityPlayer player, @NotNull World world, @NotNull BlockPos pos, @NotNull EnumFacing side, float hitX,
                                                    float hitY, float hitZ, @NotNull EnumHand hand) {
        ItemStack stack = player.getHeldItem(hand);
        NBTTagCompound tag = stack.getTagCompound();
        if (tag == null) {
            return EnumActionResult.PASS;
        }
        if (tag.getBoolean(IS_PART_TAG)) {
            if (!tag.hasKey(ID_TAG, 8) || !tag.hasKey(DATA_TAG, 10)) {
                return EnumActionResult.FAIL;
            }

            ResourceLocation itemId = getResourceLocation(tag.getString(ID_TAG));
            Item item = itemId == null ? null : ForgeRegistries.ITEMS.getValue(itemId);
            if (!(item instanceof IPartItem<?>)) {
                return EnumActionResult.FAIL;
            }
            ItemStack partStack = new ItemStack(item);
            PartPlacement.Placement placement = PartPlacement.getPartPlacement(player, world, partStack, pos, side,
                new Vec3d(pos.getX() + hitX, pos.getY() + hitY, pos.getZ() + hitZ));
            if (placement == null) {
                return EnumActionResult.FAIL;
            }
            if (!world.isBlockModifiable(player, placement.pos())
                || !player.canPlayerEdit(placement.pos(), placement.side(), stack)) {
                return EnumActionResult.FAIL;
            }
            if (!world.isRemote) {
                IPart restoredPart = PartPlacement.placePart(player, world, partStack, placement.pos(), placement.side());
                if (restoredPart == null) {
                    return EnumActionResult.FAIL;
                }
                restoredPart.readFromNBT(tag.getCompoundTag(DATA_TAG).copy());
                var host = PartHelper.getPartHost(world, placement.pos());
                if (host != null) {
                    host.markForSave();
                    host.markForUpdate();
                }
            }
            if (!world.isRemote && !player.capabilities.isCreativeMode) {
                stack.shrink(1);
            }
            return EnumActionResult.SUCCESS;
        }
        BlockPos target = pos.offset(side);
        if (!world.isBlockModifiable(player, target) || !player.canPlayerEdit(target, side, stack)) {
            return EnumActionResult.FAIL;
        }
        boolean success = restoreBlock(world, target, tag);
        if (!success) {
            return EnumActionResult.FAIL;
        }
        if (!world.isRemote && !player.capabilities.isCreativeMode) {
            stack.shrink(1);
        }
        return EnumActionResult.SUCCESS;
    }
}
