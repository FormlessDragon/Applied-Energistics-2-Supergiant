package ae2.helpers.patternprovider;

import ae2.api.config.Actionable;
import ae2.api.config.PatternProviderInsertionMode;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AEKeyType;
import ae2.api.stacks.KeyCounter;
import ae2.helpers.patternprovider.PatternProviderTargets.InventoryTarget;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.fluids.capability.IFluidTankProperties;
import org.jetbrains.annotations.Nullable;

import java.util.BitSet;

final class PatternProviderMergeHelper {
    private PatternProviderMergeHelper() {
    }

    static AEKey2LongMap totals(KeyCounter[] slots) {
        var amounts = new AEKey2LongMap.LinkdOpenHashMap(slots.length);
        for (var slot : slots) slot.forEach(amounts::addTo);
        return amounts;
    }

    @Nullable
    static AEKey2LongMap definitionInputs(IPatternDetails pattern) {
        var slots = pattern.getInputs();
        var amounts = new AEKey2LongMap.LinkdOpenHashMap(slots.length);
        for (var slot : slots) {
            var variants = slot.possibleInputs();
            if (variants.length != 1) return null;
            var input = variants[0];
            long copies = slot.getMultiplier();
            if (copies <= 0 || input.amount() <= 0 || input.amount() > Long.MAX_VALUE / copies) return null;
            long amount = input.amount() * copies;
            if (amounts.addTo(input.what(), amount) > Long.MAX_VALUE - amount) return null;
        }
        return amounts;
    }

    static Reference2ObjectMap<AEKeyType, AEKey2LongMap> split(AEKey2LongMap inputs) {
        var byType = new Reference2ObjectArrayMap<AEKeyType, AEKey2LongMap>();
        for (var it = Object2LongMaps.fastIterator(inputs); it.hasNext(); ) {
            var entry = it.next();
            var key = entry.getKey();
            byType.computeIfAbsent(key.getType(), _ -> new AEKey2LongMap.LinkdOpenHashMap(2))
                .put(key, entry.getLongValue());
        }
        return byType;
    }

    static int findMaxExternalMultiplier(PatternProviderTarget target, KeyCounter[] inputs, int limit,
                                         PatternProviderInsertionMode mode) {
        return findMaxExternalMultiplier(target, totals(inputs), limit, mode, false);
    }

    /**
     * Amounts describe one copy when estimating and the entire extracted batch when committing.
     * Simulation is a throughput hint. A single push may be handed off in parts, but every ingredient
     * must have a destination before the first real insert.
     */
    static int findMaxExternalMultiplier(PatternProviderTarget target, AEKey2LongMap inputs, int limit,
                                         PatternProviderInsertionMode mode, boolean allowPartial) {
        if (limit <= 0 || inputs.isEmpty()) return 0;
        if (limit > 1 && (mode == PatternProviderInsertionMode.EMPTY_ONLY
            || mode == PatternProviderInsertionMode.PREFER_EMPTY && target.hasEmptySlots())) limit = 1;

        Reservations slots = target instanceof InventoryTarget forge && inputs.size() > 1
            ? Reservations.forInputs(forge, inputs) : null;
        int accepted = capacity(target, inputs, limit, mode, slots, allowPartial);
        if (accepted == limit) return accepted;

        // A large request can monopolize shared slots or be refused outright by a size-sensitive handler.
        // Only those cases need a search. A normal partial insert already tells us the capacity directly.
        if (accepted > 0 && (slots == null || !slots.contended)) return accepted;
        if (accepted == 0) {
            if (limit > 1) accepted = capacity(target, inputs, 1, mode, slots, allowPartial);
            if (accepted == 0 && slots != null && slots.contended && slots.assignItemSlots(inputs, mode)) {
                accepted = capacity(target, inputs, 1, mode, slots, allowPartial);
            }
            if (accepted == 0) return 0;
        }
        while (accepted + 1 < limit) {
            int mid = accepted + (limit - accepted) / 2;
            int fit = capacity(target, inputs, mid, mode, slots, false);
            if (fit == mid) accepted = mid;
            else limit = mid;
        }
        return accepted;
    }

    private static int capacity(PatternProviderTarget target, AEKey2LongMap inputs, int limit,
                                PatternProviderInsertionMode mode, @Nullable Reservations slots, boolean allowPartial) {
        if (slots != null) slots.reset();
        for (var it = Object2LongMaps.fastIterator(inputs); it.hasNext(); ) {
            var entry = it.next();
            long unit = entry.getLongValue();
            if (unit <= 0) return 0;
            if (unit > Long.MAX_VALUE / limit) limit = (int) (Long.MAX_VALUE / unit);
            AEKey key = entry.getKey();
            long request = unit * limit;
            long inserted;
            if (slots != null && key instanceof AEItemKey item && slots.inventory != null) {
                inserted = slots.insertItem(item, request, mode);
            } else {
                inserted = target.insert(key, request, Actionable.SIMULATE, mode);
                if (slots != null && key instanceof AEFluidKey fluid && slots.tanks != null && inserted > 0) {
                    inserted = slots.reserveFluid(fluid, inserted);
                }
            }
            if (inserted <= 0) return 0;
            if (inserted < request) {
                if (inserted < unit && !allowPartial) return 0;
                limit = (int) Math.max(1, inserted / unit);
            }
        }
        return limit;
    }

    /** Only allocated when different keys compete for slots of the same Forge handler. */
    private static final class Reservations {
        @Nullable
        final InventoryTarget inventory;
        @Nullable
        final IFluidTankProperties[] tanks;
        final BitSet usedItems;
        final BitSet usedTanks;
        boolean contended;

        private Reservations(@Nullable InventoryTarget inventory, @Nullable IFluidTankProperties[] tanks) {
            this.inventory = inventory;
            this.tanks = tanks;
            usedItems = new BitSet(inventory == null ? 0 : inventory.items.getSlots());
            usedTanks = new BitSet(tanks == null ? 0 : tanks.length);
        }

        @Nullable
        static Reservations forInputs(InventoryTarget target, AEKey2LongMap inputs) {
            int items = 0, fluids = 0;
            for (var it = Object2LongMaps.fastIterator(inputs); it.hasNext(); ) {
                var key = it.next().getKey();
                if (key instanceof AEItemKey) items++;
                else if (key instanceof AEFluidKey) fluids++;
            }
            var inventory = items > 1 && target.items != null ? target : null;
            var tanks = fluids > 1 && target.fluids != null ? target.fluids.getTankProperties() : null;
            if (tanks != null && tanks.length == 0) tanks = null;
            if (inventory == null && tanks == null) return null;
            return new Reservations(inventory, tanks);
        }

        void reset() {
            usedItems.clear();
            usedTanks.clear();
            contended = false;
        }

        long insertItem(AEItemKey key, long amount, PatternProviderInsertionMode mode) {
            boolean shared = !usedItems.isEmpty();
            long inserted = inventory.insertItem(key, amount, true, mode, usedItems);
            if (shared && inserted < amount) contended = true;
            return inserted;
        }

        // Only needed if first-to-last insertion could not fit even one recipe. Find a distinct
        // usable slot for each key, moving an earlier key out of a later key's only slot if needed.
        // The full simulation then checks quantities. Actual writes keep the pattern's input order.
        boolean assignItemSlots(AEKey2LongMap inputs, PatternProviderInsertionMode mode) {
            if (inventory == null) return false;
            int slots = inventory.items.getSlots();
            if (slots < 2) return false;
            var owners = new AEItemKey[slots];
            for (var it = Object2LongMaps.fastIterator(inputs); it.hasNext(); ) {
                if (!(it.next().getKey() instanceof AEItemKey key)) continue;
                usedItems.clear();
                if (!assign(key, inputs, mode, owners)) return false;
            }
            inventory.reservedFor = owners;
            return true;
        }

        private boolean assign(AEItemKey key, AEKey2LongMap inputs, PatternProviderInsertionMode mode,
                               AEItemKey[] owners) {
            int request = (int) Math.min(inputs.getLong(key), Integer.MAX_VALUE);
            var stack = key.toStack(request);
            var handler = inventory.items;
            for (int slot = 0; slot < owners.length; slot++) {
                if (usedItems.get(slot)) continue;
                if (mode == PatternProviderInsertionMode.EMPTY_ONLY && !handler.getStackInSlot(slot).isEmpty()) continue;
                if (handler.insertItem(slot, stack, true).getCount() == request) continue;
                usedItems.set(slot);
                if (owners[slot] == null || assign(owners[slot], inputs, mode, owners)) {
                    owners[slot] = key;
                    return true;
                }
            }
            return false;
        }

        long reserveFluid(AEFluidKey key, long amount) {
            long remaining = amount;
            boolean shared = !usedTanks.isEmpty();
            // A partially filled tank can only serve its existing fluid. Use it before claiming
            // an empty tank that another ingredient may need.
            for (int pass = 0; pass < 2 && remaining > 0; ++pass) {
                for (int i = 0; i < tanks.length && remaining > 0; ++i) {
                    if (usedTanks.get(i)) continue;
                    var tank = tanks[i];
                    var contents = tank.getContents();
                    boolean empty = contents == null || contents.amount <= 0;
                    if (empty != (pass == 1) || !empty && !key.matches(contents)) continue;
                    if (!tank.canFill() || !tank.canFillFluidType(key.getReadOnlyStack())) continue;
                    int free = tank.getCapacity() - (empty ? 0 : contents.amount);
                    if (free <= 0) continue;
                    usedTanks.set(i);
                    remaining -= Math.min(remaining, free);
                }
            }
            if (shared && remaining > 0) contended = true;
            return amount - remaining;
        }
    }

    record ExternalTarget(EnumFacing direction, PatternProviderTarget target) {
    }
}
