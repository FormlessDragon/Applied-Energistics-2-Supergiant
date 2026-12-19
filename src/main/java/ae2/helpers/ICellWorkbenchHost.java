package ae2.helpers;

import ae2.api.inventories.ISegmentedInventory;
import ae2.api.inventories.InternalInventory;
import ae2.api.storage.ISubGuiHost;
import ae2.api.storage.cells.IBasicCellItem;
import ae2.api.storage.cells.ICellWorkbenchItem;
import ae2.api.upgrades.IUpgradeableObject;
import ae2.api.util.IConfigurableObject;
import ae2.helpers.externalstorage.GenericStackInv;
import ae2.util.inv.InternalInventoryHost;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import org.jetbrains.annotations.Nullable;

public interface ICellWorkbenchHost extends IUpgradeableObject, IConfigurableObject, InternalInventoryHost, ISubGuiHost {

    @Nullable
    ICellWorkbenchItem getCell();

    default ItemStack getWorkbenchItem() {
        var cells = getSubInventory(ISegmentedInventory.CELLS);
        return cells == null || cells.size() == 0 ? ItemStack.EMPTY : cells.getStackInSlot(0);
    }

    default boolean canRestrictCell() {
        return getRestrictableCell(getWorkbenchItem()) != null;
    }

    static @Nullable IBasicCellItem getRestrictableCell(ItemStack stack) {
        return !stack.isEmpty() && stack.getItem() instanceof IBasicCellItem cell && cell.isStorageCell(stack)
            ? cell : null;
    }

    GenericStackInv getConfig();

    @Nullable
    InternalInventory getSubInventory(ResourceLocation id);

    void saveChanges();
}
