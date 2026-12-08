package ae2.container.slot;

import ae2.api.behaviors.ContainerItemStrategies;
import ae2.api.behaviors.EmptyingAction;
import ae2.api.config.Actionable;
import ae2.api.inventories.InternalInventory;
import ae2.api.stacks.GenericStack;
import ae2.core.network.InitNetwork;
import ae2.core.network.serverbound.InventoryActionPacket;
import ae2.helpers.InventoryAction;
import ae2.util.ConfigGuiInventory;
import ae2.util.ConfigInventory;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import org.jetbrains.annotations.NotNull;

public class FakeSlot extends AppEngSlot {
    public FakeSlot(InternalInventory inventory, int slotIndex, int x, int y) {
        super(inventory, slotIndex, x, y);
    }

    @Override
    public @NotNull ItemStack onTake(@NotNull EntityPlayer player, @NotNull ItemStack stack) {
        return stack;
    }

    @Override
    public @NotNull ItemStack decrStackSize(int amount) {
        return ItemStack.EMPTY;
    }

    @Override
    public boolean isItemValid(@NotNull ItemStack stack) {
        return false;
    }

    @Override
    public void putStack(@NotNull ItemStack stack) {
        if (!canSetFilterTo(stack)) {
            return;
        }

        if (stack.isEmpty()) {
            super.putStack(ItemStack.EMPTY);
            return;
        }

        ItemStack copy = stack.copy();
        super.putStack(copy);
    }

    @Override
    public boolean canTakeStack(@NotNull EntityPlayer player) {
        return false;
    }

    public boolean canSetFilterTo(ItemStack stack) {
        return getSlotIndex() < getInventory().size() && getInventory().isItemValid(getSlotIndex(), stack);
    }

    public void increase(ItemStack stack) {
        if (getInventory() instanceof ConfigGuiInventory configInv) {
            var realInv = configInv.getDelegate();
            if (realInv.getMode() == ConfigInventory.Mode.CONFIG_STACKS) {
                var newFilter = configInv.convertToSuitableStack(stack);
                if (newFilter != null && newFilter.what().equals(realInv.getKey(getSlotIndex()))) {
                    long inserted = realInv.insert(getSlotIndex(), newFilter.what(), newFilter.amount(),
                        Actionable.MODULATE);
                    if (inserted > 0) {
                        onSlotChanged();
                    }
                    return;
                }
            }
        }

        putStack(stack);
    }

    public void decrease(ItemStack stack) {
        if (getInventory() instanceof ConfigGuiInventory configInv) {
            var realInv = configInv.getDelegate();
            if (realInv.getMode() == ConfigInventory.Mode.CONFIG_STACKS) {
                var newFilter = configInv.convertToSuitableStack(stack);
                if (newFilter != null) {
                    long extracted = realInv.extract(getSlotIndex(), newFilter.what(), newFilter.amount(),
                        Actionable.MODULATE);
                    if (extracted > 0) {
                        onSlotChanged();
                    }
                    return;
                }
            }
        }

        var current = getStack();
        if (stack.isEmpty()) {
            current = current.copy();
            current.shrink(1);
            putStack(current);
        } else if (ItemStack.areItemsEqual(current, stack) && ItemStack.areItemStackTagsEqual(current, stack)) {
            current = current.copy();
            current.grow(1);
            putStack(current);
        } else {
            var copy = stack.copy();
            copy.setCount(1);
            putStack(copy);
        }
    }

    public void applyAction(InventoryAction action, ItemStack hand) {
        switch (action) {
            case PICKUP_OR_SET_DOWN -> this.increase(hand);
            case PLACE_SINGLE -> {
                if (!hand.isEmpty()) {
                    ItemStack stack = hand.copy();
                    stack.setCount(1);
                    this.increase(stack);
                }
            }
            case SPLIT_OR_PLACE_SINGLE -> {
                ItemStack stack = this.getStack();
                if (!stack.isEmpty()) {
                    this.decrease(hand);
                } else if (!hand.isEmpty()) {
                    stack = hand.copy();
                    stack.setCount(1);
                    this.putStack(stack);
                }
            }
            case EMPTY_ITEM -> {
                EmptyingAction emptyingAction = ContainerItemStrategies.getEmptyingAction(hand);
                if (emptyingAction != null) {
                    this.setGenericFilter(new GenericStack(emptyingAction.what(), emptyingAction.maxAmount()));
                }
            }
            default -> {
            }
        }
    }

    public void setFilterTo(ItemStack stack) {
        InitNetwork.sendToServer(new InventoryActionPacket(this.getContainer().windowId, InventoryAction.SET_FILTER,
            this.slotNumber, stack));
    }

    public void setGenericFilter(GenericStack stack) {
        putStack(GenericStack.wrapInItemStack(stack));
    }
}
