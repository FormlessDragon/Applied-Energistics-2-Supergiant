package ae2.container.implementations;

import ae2.api.behaviors.GenericStackDisplayInventory;
import ae2.api.inventories.BaseInternalInventory;
import ae2.api.inventories.InternalInventory;
import ae2.api.stacks.AEKey;
import ae2.helpers.ICellWorkbenchHost;
import ae2.helpers.externalstorage.GenericStackInv;
import ae2.util.ConfigGuiInventory;
import net.minecraft.item.ItemStack;
import org.jetbrains.annotations.Nullable;

final class CellWorkbenchPageInventory extends BaseInternalInventory implements GenericStackDisplayInventory {
    private final ICellWorkbenchHost host;
    private final int slotsPerPage;
    private int page;
    private GenericStackInv cachedConfig;
    private ConfigGuiInventory cachedGuiWrapper;

    CellWorkbenchPageInventory(ICellWorkbenchHost host, int slotsPerPage) {
        this.host = host;
        this.slotsPerPage = slotsPerPage;
    }

    void setPage(int page) {
        this.page = page;
    }

    private InternalInventory getDelegate() {
        GenericStackInv config = this.host.getConfig();
        if (this.cachedConfig != config || this.cachedGuiWrapper == null) {
            this.cachedConfig = config;
            this.cachedGuiWrapper = config.createGuiWrapper();
        }
        return this.cachedGuiWrapper;
    }

    private int translateSlot(int slot) {
        return this.page * this.slotsPerPage + slot;
    }

    private boolean isValidTranslatedSlot(InternalInventory delegate, int slot) {
        int translatedSlot = translateSlot(slot);
        return slot >= 0 && slot < this.slotsPerPage && translatedSlot >= 0 && translatedSlot < delegate.size();
    }

    @Override
    public int size() {
        return this.slotsPerPage;
    }

    @Override
    public int getSlotLimit(int slot) {
        var delegate = getDelegate();
        if (!isValidTranslatedSlot(delegate, slot)) {
            return 0;
        }
        return delegate.getSlotLimit(translateSlot(slot));
    }

    @Override
    public ItemStack getStackInSlot(int slotIndex) {
        var delegate = getDelegate();
        if (!isValidTranslatedSlot(delegate, slotIndex)) {
            return ItemStack.EMPTY;
        }
        return delegate.getStackInSlot(translateSlot(slotIndex));
    }

    @Override
    public boolean hasGenericDisplayStack(int slot) {
        InternalInventory delegate = getDelegate();
        return isValidTranslatedSlot(delegate, slot)
            && delegate instanceof GenericStackDisplayInventory displayInventory
            && displayInventory.hasGenericDisplayStack(translateSlot(slot));
    }

    @Override
    @Nullable
    public AEKey getDisplayKey(int slot) {
        InternalInventory delegate = getDelegate();
        if (!isValidTranslatedSlot(delegate, slot) || !(delegate instanceof GenericStackDisplayInventory displayInventory)) {
            return null;
        }
        return displayInventory.getDisplayKey(translateSlot(slot));
    }

    @Override
    public long getDisplayAmount(int slot) {
        InternalInventory delegate = getDelegate();
        if (!isValidTranslatedSlot(delegate, slot) || !(delegate instanceof GenericStackDisplayInventory displayInventory)) {
            return 0;
        }
        return displayInventory.getDisplayAmount(translateSlot(slot));
    }

    @Override
    public void setItemDirect(int slotIndex, ItemStack stack) {
        var delegate = getDelegate();
        if (isValidTranslatedSlot(delegate, slotIndex)) {
            delegate.setItemDirect(translateSlot(slotIndex), stack);
        }
    }

    @Override
    public boolean isItemValid(int slot, ItemStack stack) {
        var delegate = getDelegate();
        return isValidTranslatedSlot(delegate, slot) && delegate.isItemValid(translateSlot(slot), stack);
    }

    @Override
    public InternalInventory getSlotInv(int slotIndex) {
        var delegate = getDelegate();
        if (!isValidTranslatedSlot(delegate, slotIndex)) {
            return this;
        }
        return delegate.getSlotInv(translateSlot(slotIndex));
    }

    @Override
    public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
        var delegate = getDelegate();
        if (!isValidTranslatedSlot(delegate, slot)) {
            return stack;
        }
        return delegate.insertItem(translateSlot(slot), stack, simulate);
    }

    @Override
    public ItemStack extractItem(int slot, int amount, boolean simulate) {
        var delegate = getDelegate();
        if (!isValidTranslatedSlot(delegate, slot)) {
            return ItemStack.EMPTY;
        }
        return delegate.extractItem(translateSlot(slot), amount, simulate);
    }
}
