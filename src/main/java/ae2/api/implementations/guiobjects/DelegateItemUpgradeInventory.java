package ae2.api.implementations.guiobjects;

import ae2.api.upgrades.IUpgradeInventory;
import ae2.api.upgrades.IUpgradeableItem;
import ae2.api.upgrades.ItemUpgradeInventory;
import ae2.api.upgrades.UpgradeInventories;
import ae2.items.tools.powered.WirelessTerminals;
import ae2.items.tools.powered.WirelessUniversalTerminalUpgradeInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.function.Supplier;

public final class DelegateItemUpgradeInventory implements IUpgradeInventory {
    private final Supplier<ItemStack> stackSupplier;
    private @Nullable CachedView cached;

    public DelegateItemUpgradeInventory(Supplier<ItemStack> stackSupplier) {
        this.stackSupplier = stackSupplier;
    }

    private static IUpgradeInventory inventoryFromStack(ItemStack stack) {
        if (stack.getItem() instanceof IUpgradeableItem upgradeableItem) {
            return upgradeableItem.getUpgrades(stack);
        }
        return UpgradeInventories.empty();
    }

    @Override
    public Item getUpgradableItem() {
        return getDelegate().getUpgradableItem();
    }

    @Override
    public int getInstalledUpgrades(Item u) {
        return getDelegate().getInstalledUpgrades(u);
    }

    @Override
    public int getMaxInstalled(Item u) {
        return getDelegate().getMaxInstalled(u);
    }

    @Override
    public void readFromNBT(NBTTagCompound data, String subtag) {
        writableDelegate().readFromNBT(data, subtag);
    }

    @Override
    public void writeToNBT(NBTTagCompound data, String subtag) {
        getDelegate().writeToNBT(data, subtag);
    }

    @Override
    public int size() {
        return getDelegate().size();
    }

    @Override
    public ItemStack getStackInSlot(int slotIndex) {
        var delegate = getDelegate();
        var stack = delegate.getStackInSlot(slotIndex);
        // Previously each read decoded a fresh stack. Slot callers may shrink the result.
        return this.cached != null && !stack.isEmpty() ? stack.copy() : stack;
    }

    @Override
    public void setItemDirect(int slotIndex, ItemStack stack) {
        writableDelegate().setItemDirect(slotIndex, stack);
    }

    @Override
    public int getSlotLimit(int slot) {
        return getDelegate().getSlotLimit(slot);
    }

    @Override
    public boolean isItemValid(int slot, ItemStack stack) {
        return getDelegate().isItemValid(slot, stack);
    }

    @Override
    public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
        return (simulate ? getDelegate() : writableDelegate()).insertItem(slot, stack, simulate);
    }

    @Override
    public ItemStack extractItem(int slot, int amount, boolean simulate) {
        return (simulate ? getDelegate() : writableDelegate()).extractItem(slot, amount, simulate);
    }

    private IUpgradeInventory getDelegate() {
        var stack = this.stackSupplier.get();
        if (this.cached != null && this.cached.matches(stack)) {
            return this.cached.inventory;
        }
        this.cached = null;
        var inventory = inventoryFromStack(stack);
        if (inventory instanceof ItemUpgradeInventory || inventory instanceof WirelessUniversalTerminalUpgradeInventory) {
            var tag = stack.getTagCompound();
            this.cached = new CachedView(stack, inventory, snapshot(tag, ItemUpgradeInventory.TAG_UPGRADES),
                snapshot(tag, WirelessTerminals.TAG_INSTALLED_TERMINALS));
        }
        return inventory;
    }

    private IUpgradeInventory writableDelegate() {
        var inventory = getDelegate();
        this.cached = null;
        return inventory;
    }

    private static @Nullable NBTBase snapshot(@Nullable NBTTagCompound tag, String key) {
        var value = tag == null ? null : tag.getTag(key);
        return value == null ? null : value.copy();
    }

    // Keep only the two lists that determine the view. Power and cell contents can change every tick.
    private record CachedView(ItemStack stack, IUpgradeInventory inventory,
                              @Nullable NBTBase upgrades, @Nullable NBTBase terminals) {
        boolean matches(ItemStack current) {
            if (current != stack || current.isEmpty()) {
                return false;
            }
            var tag = current.getTagCompound();
            return Objects.equals(upgrades, tag == null ? null : tag.getTag(ItemUpgradeInventory.TAG_UPGRADES))
                && Objects.equals(terminals, tag == null ? null : tag.getTag(WirelessTerminals.TAG_INSTALLED_TERMINALS));
        }
    }
}
