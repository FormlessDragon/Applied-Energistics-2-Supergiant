package ae2.client.gui.me.common;

import ae2.api.behaviors.ContainerItemStrategies;
import ae2.api.behaviors.EmptyingAction;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.container.me.common.ContainerMEStorage;
import ae2.container.me.common.GridInventoryEntry;
import ae2.core.localization.ButtonToolTips;
import ae2.helpers.InventoryAction;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.ClickType;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.input.Keyboard;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class TerminalGridInteraction {
    private final ContainerMEStorage container;
    private final Repo repo;
    private final InventoryPlayer playerInventory;
    private final Minecraft mc = Minecraft.getMinecraft();
    private final BooleanSupplier canInteract, viewOnlyCraftable;
    private final Runnable refreshView;

    public TerminalGridInteraction(ContainerMEStorage container, Repo repo, BooleanSupplier canInteract,
                                   BooleanSupplier viewOnlyCraftable, Runnable refreshView) {
        this.container = container;
        this.repo = repo;
        this.playerInventory = container.getPlayerInventory();
        this.canInteract = canInteract;
        this.viewOnlyCraftable = viewOnlyCraftable;
        this.refreshView = refreshView;
    }

    public boolean handlePlayerInventoryPinShortcut(@Nullable Slot slot, int mouseButton, ClickType clickType,
                                                    Consumer<Slot> quickMove) {
        if (!canInteract.getAsBoolean() || slot == null || mouseButton != 0 || !GuiScreen.isCtrlKeyDown()
            || !container.isPlayerSideSlot(slot) || !slot.getHasStack()) return false;
        var key = keyFromItemStack(slot.getStack());
        if (key == null) return false;
        if (clickType == ClickType.QUICK_MOVE || GuiScreen.isShiftKeyDown()) {
            quickMove.accept(slot);
            if (canAutoPinToCurrentPlayerCapacity(key)) autoPin(key);
        } else if (clickType == ClickType.PICKUP) {
            if (PinnedKeys.isPlayerPinned(key)) toggleAutoPin(key);
            else if (canAutoPinToCurrentPlayerCapacity(key)) autoPin(key);
            else return false;
        } else return false;
        return true;
    }

    private boolean handleGridInventoryEntryPinShortcut(@Nullable GridInventoryEntry entry,
                                                        boolean autoPinAfterAction) {
        if (autoPinAfterAction
            || entry == null
            || entry.what() == null
            || !GuiScreen.isCtrlKeyDown()) {
            return false;
        }

        AEKey key = entry.what();
        if (PinnedKeys.isPlayerPinned(key)) {
            toggleAutoPin(key);
            return true;
        }

        if (!canAutoPinToCurrentPlayerCapacity(key)) {
            return false;
        }

        autoPin(key);
        return true;
    }

    public void handleRepoSlotMouseClick(RepoSlot repoSlot, int mouseButton, ClickType clickType) {
        if (clickType == ClickType.PICKUP && repoSlot.isEmptyUserPinSlot()) {
            if (manualPinCarriedStack(repoSlot.getUserPinSlotIndex(), mouseButton)) {
                return;
            }
        }

        handleGridInventoryEntryMouseClick(repoSlot.getEntry(), mouseButton, clickType);
    }

    public void handleGridInventoryEntryMouseClick(@Nullable GridInventoryEntry entry, int mouseButton,
                                                   ClickType clickType) {
        if (!canInteract.getAsBoolean()) {
            return;
        }

        if (mouseButton == 2 && clickType == ClickType.CLONE && entry != null && entry.what() != null
            && GuiScreen.isCtrlKeyDown()) {
            acceptAutoPin(entry.what());
            return;
        }

        boolean autoPinAfterAction = shouldAutoPinAfterGridAction(entry, mouseButton, clickType);
        if (mouseButton == 0
            && clickType == ClickType.PICKUP
            && handleGridInventoryEntryPinShortcut(entry, autoPinAfterAction)) {
            return;
        }

        GridInventoryEntry displayed = entry;
        entry = this.repo.resolveInteractionEntry(displayed);
        if (displayed != null && displayed.what() != null && entry == null) {
            return;
        }

        if (mouseButton == 0
            && clickType == ClickType.PICKUP
            && entry != null
            && TerminalGridRenderer.craftOnly(entry, viewOnlyCraftable.getAsBoolean())
            && this.playerInventory.getItemStack().isEmpty()) {
            this.container.handleInteraction(entry.serial(), InventoryAction.AUTO_CRAFT);
            autoPinAfterGridAction(entry, autoPinAfterAction);
            return;
        }

        if (mouseButton == 0 && entry != null && ContainerItemStrategies.isKeySupported(entry.what())) {
            InventoryAction action = clickType != ClickType.QUICK_MOVE
                ? InventoryAction.FILL_ITEM
                : this.playerInventory.getItemStack().isEmpty() ? InventoryAction.FILL_ENTIRE_ITEM_MOVE_TO_PLAYER
                : InventoryAction.FILL_ENTIRE_ITEM;
            this.container.handleInteraction(entry.serial(), action);
            autoPinAfterGridAction(entry, autoPinAfterAction);
            return;
        }

        if (mouseButton == 1 && !this.playerInventory.getItemStack().isEmpty()) {
            EmptyingAction emptyingAction = ContainerItemStrategies.getEmptyingAction(this.playerInventory.getItemStack());
            if (emptyingAction != null && this.container.isKeyVisible(emptyingAction.what())) {
                this.container.handleInteraction(-1,
                    clickType == ClickType.QUICK_MOVE ? InventoryAction.EMPTY_ENTIRE_ITEM
                        : InventoryAction.EMPTY_ITEM);
                return;
            }
        }

        if (entry == null) {
            if (clickType == ClickType.PICKUP && !this.playerInventory.getItemStack().isEmpty()) {
                this.container.handleInteraction(-1,
                    mouseButton == 1 ? InventoryAction.SPLIT_OR_PLACE_SINGLE : InventoryAction.PICKUP_OR_SET_DOWN);
            }
            return;
        }

        if (Keyboard.isKeyDown(Keyboard.KEY_SPACE)) {
            this.container.handleInteraction(entry.serial(), InventoryAction.MOVE_REGION);
            autoPinAfterGridAction(entry, autoPinAfterAction);
            return;
        }

        InventoryAction action = null;
        switch (clickType) {
            case PICKUP ->
                action = mouseButton == 1 ? InventoryAction.SPLIT_OR_PLACE_SINGLE : InventoryAction.PICKUP_OR_SET_DOWN;
            case QUICK_MOVE -> action = mouseButton == 1 ? InventoryAction.PICKUP_SINGLE : InventoryAction.SHIFT_CLICK;
            case CLONE -> {
                if (entry.craftable()) {
                    this.container.handleInteraction(entry.serial(), InventoryAction.AUTO_CRAFT);
                    autoPinAfterGridAction(entry, autoPinAfterAction);
                    return;
                }
                if (this.mc.player.capabilities.isCreativeMode) {
                    action = InventoryAction.CREATIVE_DUPLICATE;
                }
            }
            default -> {
            }
        }

        if (action != null) {
            this.container.handleInteraction(entry.serial(), action);
            autoPinAfterGridAction(entry, autoPinAfterAction);
        }
    }

    private boolean shouldAutoPinAfterGridAction(@Nullable GridInventoryEntry entry, int mouseButton,
                                                 ClickType clickType) {
        return mouseButton == 0
            && entry != null
            && entry.what() != null
            && GuiScreen.isCtrlKeyDown()
            && (GuiScreen.isShiftKeyDown() || clickType == ClickType.QUICK_MOVE)
            && canAutoPinToCurrentPlayerCapacity(entry.what());
    }

    private void autoPinAfterGridAction(GridInventoryEntry entry, boolean autoPinAfterAction) {
        if (autoPinAfterAction) {
            autoPin(entry.what());
        }
    }

    private boolean manualPinCarriedStack(int slotIndex, int mouseButton) {
        AEKey key = keyFromCarriedStackForManualPin(this.playerInventory.getItemStack(), mouseButton);
        return key != null && manualPin(key, slotIndex);
    }

    public boolean acceptManualPinGhost(AEKey key, RepoSlot repoSlot) {
        if (!canInteract.getAsBoolean() || !repoSlot.isEmptyUserPinSlot()) {
            return false;
        }
        return manualPin(key, repoSlot.getUserPinSlotIndex());
    }

    public void acceptAutoPin(AEKey key) {
        if (!canInteract.getAsBoolean()) return;
        if (PinnedKeys.pinIngredient(key, repo.getRowSize())) {
            refreshPin(key);
        } else {
            playerInventory.player.sendStatusMessage(ButtonToolTips.PlayerPinFull.text(), true);
        }
    }

    private boolean manualPin(AEKey key, int slotIndex) {
        if (slotIndex < 0 || slotIndex >= this.repo.getPlayerPinCapacity()) {
            return false;
        }
        if (PinnedKeys.manualPin(key, slotIndex)) {
            refreshPin(key);
            return true;
        }
        return false;
    }

    public void toggleAutoPin(AEKey key) {
        if (PinnedKeys.togglePlayerPin(key, getCurrentPlayerPinCapacity())) {
            refreshPin(key);
        }
    }

    public void autoPin(AEKey key) {
        if (PinnedKeys.autoPin(key, getCurrentPlayerPinCapacity())) {
            refreshPin(key);
        }
    }

    private void refreshPin(AEKey key) {
        repo.invalidateFrozenPin(key);
        refreshView.run();
    }

    public boolean canAutoPinToCurrentPlayerCapacity(AEKey key) {
        return PinnedKeys.isPlayerPinned(key) || PinnedKeys.hasRoomForPin(repo.getPlayerPinCapacity());
    }

    private int getCurrentPlayerPinCapacity() {
        return Math.min(this.repo.getPlayerPinCapacity(), PinnedKeys.MAX_PLAYER_PIN_ROWS * PinnedKeys.MAX_PINNED);
    }

    @Nullable
    public AEKey keyFromItemStack(ItemStack stack) {
        GenericStack genericStack = GenericStack.unwrapItemStack(stack);
        if (genericStack != null) {
            return genericStack.what();
        }
        return AEItemKey.of(stack);
    }

    @Nullable
    private AEKey keyFromCarriedStackForManualPin(ItemStack carried, int mouseButton) {
        if (carried.isEmpty()) {
            return null;
        }

        if (mouseButton == 1) {
            EmptyingAction emptyingAction = ContainerItemStrategies.getEmptyingAction(carried);
            if (emptyingAction != null && this.container.isKeyVisible(emptyingAction.what())) {
                return emptyingAction.what();
            }
            return null;
        }

        if (mouseButton == 0) {
            return keyFromItemStack(carried);
        }

        return null;
    }
}
