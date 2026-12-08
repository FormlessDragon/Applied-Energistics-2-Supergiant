package ae2.container.me.starmap;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.starmap.StarmapEncoders;
import ae2.container.AEBaseContainer;
import ae2.core.AELog;
import ae2.core.definitions.AEItems;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.starmap.StarmapGrid;
import ae2.util.inv.PlayerInternalInventory;
import com.google.common.collect.Iterators;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Server-thread transactions for physical copies held by the network, providers and the player.
 */
final class StarmapTransfers {
    private final AEBaseContainer menu;
    private final PlayerInternalInventory backpack;

    StarmapTransfers(AEBaseContainer menu) {
        this.menu = menu;
        this.backpack = new PlayerInternalInventory(menu.getPlayerInventory());
    }

    private static AEItemKey blankKey() {
        return AEItemKey.of(AEItems.BLANK_PATTERN.stack());
    }

    private static ItemStack withCount(ItemStack input, int count) {
        ItemStack stack = input.copy();
        stack.setCount(count);
        return stack;
    }

    @SuppressWarnings("SameParameterValue")
    static int extractSlot(InternalInventory inv, int slot, AEItemKey key, InternalInventory backpack) {
        return extractSlot(inv, slot, key, backpack, false);
    }

    private static int extractSlot(InternalInventory inv, int slot, AEItemKey key, InternalInventory backpack, boolean clear) {
        var original = inv.getStackInSlot(slot).copy();
        if (!key.matches(original)) return 0;
        var offered = inv.extractItem(slot, original.getCount(), true);
        if (!key.matches(offered)) return 0;
        int capacity = offered.getCount() - backpack.simulateAdd(clear ? AEItems.BLANK_PATTERN.stack(offered.getCount()) : offered).getCount();
        if (capacity <= 0) return 0;

        ItemStack extracted;
        try {
            extracted = inv.extractItem(slot, capacity, false);
        } catch (RuntimeException e) {
            AELog.warn(e, "Starmap extraction failed in slot %d", slot);
            restoreSlot(inv, slot, original);
            return 0;
        }
        if (!key.matches(extracted)) {
            restoreSlot(inv, slot, original);
            return 0;
        }
        int total = extracted.getCount();
        var excess = backpack.addItems(clear ? AEItems.BLANK_PATTERN.stack(total) : extracted);
        if (!excess.isEmpty()) {
            inv.setItemDirect(slot, key.toStack(inv.getStackInSlot(slot).getCount() + excess.getCount()));
        }
        return total - excess.getCount();
    }

    private static void restoreSlot(InternalInventory inventory, int slot, ItemStack original) {
        if (ItemStack.areItemStacksEqual(original, inventory.getStackInSlot(slot))) return;
        try {
            inventory.setItemDirect(slot, original);
        } catch (RuntimeException e) {
            // Inventory notifications may throw after the restored stack is already in the slot.
            if (!ItemStack.areItemStacksEqual(original, inventory.getStackInSlot(slot))) throw e;
            AELog.warn(e, "Starmap rollback notification failed in slot %d", slot);
        }
    }

    List<PatternContainer> targets(IGrid grid, ItemStack encoded, IPatternDetails details) {
        return new ObjectArrayList<>(StarmapTargets.available(grid, menu.getPlayer(), encoded, details));
    }

    @Nullable PatternContainer automaticTarget(IGrid grid, ItemStack encoded, IPatternDetails details) {
        if (details instanceof IAssemblerPattern && grid.getCraftingService().isKnownPattern(details.getDefinition()))
            return null;
        var available = StarmapTargets.available(grid, menu.getPlayer(), encoded, details);
        return available.hasNext() ? available.next() : null;
    }

    Result upload(IGrid grid, ItemStack encoded, IPatternDetails details, @Nullable PatternContainer selected) {
        if (selected == null && details instanceof IAssemblerPattern
            && grid.getCraftingService().isKnownPattern(details.getDefinition())) {
            return Result.failed("duplicate");
        }
        var available = Iterators.filter(
            StarmapTargets.available(grid, menu.getPlayer(), encoded, details),
            provider -> selected == null || selected == provider);
        if (!available.hasNext()) return Result.failed("no_target");
        if (withdrawBlanks(grid, 1) == 0) return Result.failed("no_blank");

        boolean uploaded = false;
        try {
            do {
                var destination = available.next();
                if (destination.getGrid() == grid && StarmapTargets.insert(destination, encoded)) {
                    uploaded = true;
                    return Result.delivered(1);
                }
            } while (available.hasNext());
            return Result.failed("no_target");
        } finally {
            if (!uploaded) returnBlanks(grid, 1);
        }
    }

    Result cloneToBackpack(IGrid grid, IPatternDetails details) {
        if (!details.canCopy()) return Result.failed("cannot_copy");
        var material = details.getCopyMaterial();
        if (material == null) return Result.failed("cannot_copy");
        var result = details.copy();
        if (result == null) return Result.failed("cannot_copy");
        var copy = result.toStack(1);
        if (!backpack.simulateAdd(copy).isEmpty()) return Result.failed("inventory_full");
        var storage = grid.getStorageService().getInventory();
        if (storage.extract(material, 1, Actionable.MODULATE, menu.getActionSource()) == 0) {
            return Result.failed("no_copy_material");
        }
        boolean delivered = false;
        try {
            delivered = backpack.addItems(copy).isEmpty();
            return delivered ? Result.delivered(1) : Result.failed("inventory_full");
        } finally {
            if (!delivered) returnMaterial(grid, material, 1);
        }
    }

    Result take(IGrid grid, ItemStack encoded, boolean shift) {
        var cursor = menu.getPlayerInventory().getItemStack();
        var key = AEItemKey.of(encoded);
        if (key == null) return Result.failed("stale");
        int capacity;
        if (shift) {
            int limit = encoded.getMaxStackSize();
            capacity = limit - backpack.simulateAdd(withCount(encoded, limit)).getCount();
        } else {
            capacity = cursor.isEmpty() || key.matches(cursor) && cursor.getCount() < cursor.getMaxStackSize() ? 1 : 0;
        }
        if (capacity == 0) return Result.failed(shift ? "inventory_full" : "cursor_full");
        int blanks = withdrawBlanks(grid, capacity);
        if (blanks == 0) return Result.failed("no_blank");

        if (shift) {
            int left = backpack.addItems(withCount(encoded, blanks)).getCount();
            returnBlanks(grid, left);
            if (left == blanks) return Result.failed("inventory_full");
            blanks -= left;
        } else {
            menu.getPlayerInventory().setItemStack(withCount(encoded, cursor.getCount() + 1));
        }
        syncPlayer();
        return Result.delivered(blanks);
    }

    int withdrawBlanks(IGrid grid, int amount) {
        return (int) grid.getStorageService().getInventory().extract(blankKey(), amount, Actionable.MODULATE,
            menu.getActionSource());
    }

    void returnBlanks(IGrid grid, int count) {
        returnMaterial(grid, blankKey(), count);
    }

    private void returnMaterial(IGrid grid, AEKey material, int count) {
        if (count == 0) return;
        long inserted = grid.getStorageService().getInventory().insert(material, count, Actionable.MODULATE,
            menu.getActionSource());
        if (inserted < count) {
            var drops = new ObjectArrayList<ItemStack>();
            material.addDrops(count - inserted, drops, menu.getPlayer().world, menu.getPlayer().getPosition());
            for (int i = 0; i < drops.size(); i++) {
                var overflow = backpack.addItems(drops.get(i));
                if (!overflow.isEmpty()) menu.getPlayer().dropItem(overflow, false);
            }
            syncPlayer();
        }
    }

    Result extract(IGrid grid, AEItemKey original) {
        return extract(grid, original, grid.getService(StarmapGrid.class).sources(original), false);
    }

    Result extract(IGrid grid, AEItemKey original, List<StarmapGrid.Source> sources, boolean clear) {
        if (sources.isEmpty()) return Result.failed("stale");
        int delivered = 0;
        int skipped = 0;
        var retained = new ObjectArrayList<String>();
        for (var source : sources) {
            int moved = 0;
            var target = source.target();
            if (target != null && source.writable() && target.getGrid() == grid) {
                var inv = target.getTerminalPatternInventory();
                for (var slots = source.slots().iterator(); slots.hasNext(); ) {
                    int slot = slots.nextInt();
                    if (target.isReadOnly() || target.getGrid() != grid || slot >= inv.size()) break;
                    moved += extractSlot(inv, slot, original, backpack, clear);
                }
            }
            int remaining = source.count() - moved;
            if (remaining > 0) {
                skipped += remaining;
                retained.add(source.name() + " ×" + remaining);
            }
            delivered += moved;
        }
        if (delivered > 0 && !clear) syncPlayer();
        return new Result(delivered, skipped, "", retained);
    }

    Result replace(IGrid grid, AEItemKey original, ItemStack encoded, IPatternDetails details) {
        return replace(grid, original, encoded, details, grid.getService(StarmapGrid.class).sources(original));
    }

    Result replace(IGrid grid, AEItemKey original, ItemStack encoded, IPatternDetails details, List<StarmapGrid.Source> sources) {
        if (sources.isEmpty()) return Result.failed("stale");
        var form = StarmapEncoders.open(details);
        var encoder = form == null ? null : StarmapEncoders.get(form.type());
        if (encoder == null) return Result.failed("incompatible");

        var changes = new ObjectArrayList<Replacement>();
        int skipped = 0;
        for (var source : sources) {
            var target = source.target();
            if (target == null || !source.writable()) {
                skipped += source.count();
                continue;
            }
            if (target.getGrid() != grid) return Result.failed("stale");
            if (!encoder.accepts(target, details)) return Result.failed("incompatible");
            var inventory = target.getTerminalPatternInventory();
            for (var slots = source.slots().iterator(); slots.hasNext(); ) {
                int slot = slots.nextInt();
                var previous = inventory.getStackInSlot(slot);
                if (!original.matches(previous)) return Result.failed("stale");
                var updated = withCount(encoded, previous.getCount());
                if (updated.getCount() > Math.min(updated.getMaxStackSize(), inventory.getSlotLimit(slot))
                    || !inventory.isItemValid(slot, updated)) return Result.failed("incompatible");
                changes.add(new Replacement(target, inventory, slot, previous.copy(), updated));
            }
        }
        if (changes.isEmpty()) return new Result(0, skipped, "readonly", ObjectLists.emptyList());

        int delivered = 0;
        Object[] replacements = changes.elements();
        for (int i = 0, size = changes.size(); i < size; i++) {
            var change = (Replacement) replacements[i];
            if (!change.apply(grid)) {
                for (int j = i - 1; j >= 0; j--) ((Replacement) replacements[j]).restore();
                return Result.failed("incompatible");
            }
            delivered += change.updated.getCount();
        }
        return new Result(delivered, skipped, "", ObjectLists.emptyList());
    }

    void syncPlayer() {
        menu.getPlayerInventory().markDirty();
        if (menu.getPlayer() instanceof EntityPlayerMP player) menu.syncInventoryActionState(player);
    }

    record Result(int changed, int skipped, String reason, List<String> retained) {
        static Result failed(String reason) {
            return new Result(0, 0, reason, ObjectLists.emptyList());
        }

        static Result delivered(int count) {
            return new Result(count, 0, "", ObjectLists.emptyList());
        }
    }

    private record Replacement(PatternContainer provider, InternalInventory inventory, int slot, ItemStack original,
                               ItemStack updated) {
        boolean apply(IGrid grid) {
            if (provider.isReadOnly() || provider.getGrid() != grid || slot >= inventory.size()
                || !ItemStack.areItemStacksEqual(original, inventory.getStackInSlot(slot))) return false;
            try {
                var extracted = inventory.extractItem(slot, original.getCount(), false);
                if (ItemStack.areItemStacksEqual(original, extracted)
                    && inventory.insertItem(slot, updated, false).isEmpty()) return true;
            } catch (RuntimeException e) {
                AELog.warn(e, "Starmap replacement failed in slot %d", slot);
                if (ItemStack.areItemStacksEqual(updated, inventory.getStackInSlot(slot))) return true;
            }
            restore();
            return false;
        }

        void restore() {
            restoreSlot(inventory, slot, original);
        }
    }
}
