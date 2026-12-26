package ae2.api.movable;

import ae2.api.movable.BlockEntityMoveStrategies.MoveId;
import ae2.core.AppEng;
import ae2.helpers.Splotch;
import ae2.tile.AEBaseTile;
import ae2.tile.misc.TileLightDetector;
import ae2.tile.misc.TileMysteriousCube;
import ae2.tile.misc.TilePaint;
import ae2.tile.storage.TileSkyChest;
import ae2.tile.storage.TileSkyStoneTank;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import org.jetbrains.annotations.Nullable;

import static net.minecraftforge.common.util.Constants.NBT.TAG_COMPOUND;
import static net.minecraftforge.common.util.Constants.NBT.TAG_LIST;

/**
 * Audited fallback for AE tiles whose persistent state is local to the block.
 * The ordinary mover still resolves through the original strategy list.
 */
final class NativeSpatialBlockEntityMoveStrategy extends DefaultBlockEntityMoveStrategy
    implements ITransactionalBlockEntityMoveStrategy {
    static final ResourceLocation ID = AppEng.makeId("spatial_native_v1");
    private static final String SKY_CHEST = AppEng.MOD_ID + ":sky_chest";
    private static final String SKY_STONE_TANK = AppEng.MOD_ID + ":sky_stone_tank";
    private static final String LIGHT_DETECTOR = AppEng.MOD_ID + ":light_detector";
    private static final String MYSTERIOUS_CUBE = AppEng.MOD_ID + ":mysterious_cube";
    private static final String PAINT = AppEng.MOD_ID + ":paint";

    @Override
    public ResourceLocation strategyId() {
        return ID;
    }

    @Override
    public boolean canHandle(Class<? extends TileEntity> type) {
        return nativeType(type) != null;
    }

    private static @Nullable String nativeType(Class<? extends TileEntity> type) {
        if (type == TileSkyChest.class) return SKY_CHEST;
        if (type == TileSkyStoneTank.class) return SKY_STONE_TANK;
        if (type == TileLightDetector.class) return LIGHT_DETECTOR;
        if (type == TileMysteriousCube.class) return MYSTERIOUS_CUBE;
        if (type == TilePaint.class) return PAINT;
        return null;
    }

    @Override
    public @Nullable NBTTagCompound capture(MoveId id, TileEntity tile) {
        if (!isSupportedTile(tile)) return null;
        var snapshot = tile.writeToNBT(new NBTTagCompound());
        return isSupportedSnapshot(snapshot) ? snapshot : null;
    }

    static boolean isSupportedTile(TileEntity tile) {
        var type = nativeType(tile.getClass());
        var registeredType = TileEntity.getKey(tile.getClass());
        // Check before serialization so capture never invokes attached capability providers.
        if (type == null || registeredType == null || !type.equals(registeredType.toString())
            || tile.capabilities != null || !(tile instanceof AEBaseTile nativeTile)
            || nativeTile.hasNativeSpatialCustomData()) return false;
        switch (tile) {
            case TileSkyChest chest -> {
                if (!chest.isIdleForSpatialMove()) return false;
                var inventory = chest.getInternalInventory();
                for (int i = 0; i < inventory.size(); i++) {
                    var stack = inventory.getStackInSlot(i);
                    if (!stack.isEmpty() && stack.capabilities != null) return false;
                }
            }
            case TileSkyStoneTank tank -> {
                var tankData = tank.getTank();
                if (tankData.getCapacity() != TileSkyStoneTank.BUCKET_CAPACITY * Fluid.BUCKET_VOLUME) return false;
                var stack = tankData.getFluid();
                if (stack != null) {
                    if (stack.getClass() != FluidStack.class || stack.amount <= 0 || stack.amount > tankData.getCapacity()
                        || stack.tag != null && !stack.tag.isEmpty()) return false;
                    var fluid = stack.getFluid();
                    if (fluid == null || fluid.getClass() != Fluid.class && fluid != FluidRegistry.WATER
                        && fluid != FluidRegistry.LAVA) return false;
                }
            }
            case TilePaint paint -> {
                var dots = paint.getDots();
                // TilePaint's persisted format is limited to 21 dots and four bits for color.
                if (dots.size() > 21) return false;
                for (Object dot : dots) {
                    if (!(dot instanceof Splotch splotch) || splotch.getClass() != Splotch.class
                        || splotch.getSide() == null || splotch.getColor() == null || splotch.getColor().ordinal() > 15)
                        return false;
                }
            }
            default -> {
            }
        }
        return true;
    }

    @Override
    public @Nullable NBTTagCompound relocate(MoveId id, NBTTagCompound captured) {
        if (!isSupportedSnapshot(captured)) return null;
        var target = captured.copy();
        var pos = id.targetPosition();
        target.setInteger("x", pos.getX());
        target.setInteger("y", pos.getY());
        target.setInteger("z", pos.getZ());
        return target;
    }

    private static boolean isSupportedSnapshot(NBTTagCompound tag) {
        if (tag.hasKey("ForgeCaps") || tag.hasKey("ForgeData")
            && (!tag.hasKey("ForgeData", TAG_COMPOUND) || !tag.getCompoundTag("ForgeData").isEmpty())) return false;
        return switch (tag.getString("id")) {
            case SKY_CHEST -> {
                if (tag.hasKey("inv") && !tag.hasKey("inv", TAG_LIST)) yield false;
                var items = tag.getTagList("inv", TAG_COMPOUND);
                boolean known = true;
                for (int i = 0; i < items.tagCount(); i++) {
                    if (items.getCompoundTagAt(i).hasKey("ForgeCaps")) {
                        known = false;
                        break;
                    }
                }
                yield known;
            }
            case SKY_STONE_TANK -> {
                if (tag.hasKey("tank") && !tag.hasKey("tank", TAG_COMPOUND)) yield false;
                var tank = tag.getCompoundTag("tank");
                yield !tank.hasKey("Tag") || tank.hasKey("Tag", TAG_COMPOUND) && tank.getCompoundTag("Tag").isEmpty();
            }
            case LIGHT_DETECTOR, MYSTERIOUS_CUBE, PAINT -> true;
            default -> false;
        };
    }
}
