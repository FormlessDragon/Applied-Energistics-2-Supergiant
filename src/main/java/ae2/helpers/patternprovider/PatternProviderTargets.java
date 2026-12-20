package ae2.helpers.patternprovider;

import ae2.api.AECapabilities;
import ae2.api.behaviors.ExternalStorageStrategy;
import ae2.api.config.Actionable;
import ae2.api.config.PatternProviderInsertionMode;
import ae2.api.implementations.blockentities.ICraftingMachine;
import ae2.api.implementations.blockentities.IPatternProviderBatchTarget;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKeyType;
import ae2.api.storage.MEStorage;
import ae2.parts.automation.StackWorldBehaviors;
import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.util.BitSet;
import java.util.Set;

/**
 * Internal helpers for resolving targets that a pattern provider can push inputs into.
 * <p>
 * This keeps the target semantics shared between the live pattern push path and UI-only target probing.
 */
@ApiStatus.Internal
public final class PatternProviderTargets {
    private PatternProviderTargets() {
    }

    @Nullable
    public static IPatternProviderBatchTarget batchTarget(TileEntity tile, ICraftingMachine machine, EnumFacing side) {
        if (tile instanceof IPatternProviderBatchTarget direct) return direct;
        var capability = tile.getCapability(AECapabilities.PATTERN_PROVIDER_BATCH_TARGET, side);
        return capability != null ? capability : machine instanceof IPatternProviderBatchTarget batch ? batch : null;
    }

    static Reference2ObjectMap<AEKeyType, ExternalStorageStrategy> extensions(WorldServer level, BlockPos pos,
                                                                             EnumFacing side) {
        return StackWorldBehaviors.createExternalStorageStrategies(level, pos, side,
            type -> type != AEKeyType.items() && type != AEKeyType.fluids());
    }

    @Nullable
    static PatternProviderTarget get(World level, BlockPos pos, EnumFacing side, IActionSource src) {
        if (!(level instanceof WorldServer serverLevel) || !level.isBlockLoaded(pos)) return null;
        return get(level.getTileEntity(pos), side, src, extensions(serverLevel, pos, side));
    }

    @Nullable
    public static PatternProviderTarget get(TileEntity tile, EnumFacing side, IActionSource src) {
        if (!(tile.getWorld() instanceof WorldServer level)) return null;
        return get(tile, side, src, extensions(level, tile.getPos(), side));
    }

    @Nullable
    static PatternProviderTarget get(@Nullable TileEntity tile, EnumFacing side, IActionSource src,
                                     Reference2ObjectMap<AEKeyType, ExternalStorageStrategy> strategies) {
        if (tile != null) {
            var storage = tile.getCapability(AECapabilities.ME_STORAGE, side);
            if (storage != null) return wrapMeStorage(storage, src);
        }

        // Keep the Forge handlers' slot and tank information for joint simulation. Other key types
        // continue to use their registered storage strategies.
        IItemHandler items = tile == null ? null : tile.getCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, side);
        IFluidHandler fluids = tile == null ? null : tile.getCapability(CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY, side);
        Reference2ObjectMap<AEKeyType, MEStorage> other = null;
        for (var it = Reference2ObjectMaps.fastIterator(strategies); it.hasNext(); ) {
            var entry = it.next();
            var storage = entry.getValue().createWrapper(false, () -> {});
            if (storage == null) continue;
            if (other == null) other = new Reference2ObjectArrayMap<>(strategies.size());
            other.put(entry.getKey(), storage);
        }
        return items == null && fluids == null && other == null ? null : new InventoryTarget(items, fluids, other, src);
    }

    public static boolean hasTarget(World level, BlockPos pos, EnumFacing side) {
        return get(level, pos, side, IActionSource.empty()) != null;
    }

    static PatternProviderTarget wrapMeStorage(MEStorage storage, IActionSource src) {
        return new StorageTarget(storage, src);
    }

    private record StorageTarget(MEStorage storage, IActionSource source) implements PatternProviderTarget {
        @Override
        public long insert(AEKey what, long amount, Actionable type) {
            return storage.insert(what, amount, type, source);
        }

        @Override
        public long insert(AEKey what, long amount, Actionable type, PatternProviderInsertionMode mode) {
            return insert(what, amount, type);
        }

        @Override
        public boolean containsPatternInput(Set<AEKey> patternInputs) {
            return storage.getAvailableStacks().anyMatch((key, amount) -> patternInputs.contains(key.dropSecondary()));
        }

        @Override
        public boolean containsAnyStack() {
            return !storage.getAvailableStacks().isEmpty();
        }

        @Override
        public boolean hasEmptySlots() {
            return false;
        }
    }

    // Resolved afresh for each attempt. Only the storage strategies survive a probe or a commit.
    static final class InventoryTarget implements PatternProviderTarget {
        @Nullable final IItemHandler items;
        @Nullable final IFluidHandler fluids;
        @Nullable private final Reference2ObjectMap<AEKeyType, MEStorage> other;
        private final IActionSource source;
        @Nullable AEItemKey[] reservedFor;

        InventoryTarget(@Nullable IItemHandler items, @Nullable IFluidHandler fluids,
                        @Nullable Reference2ObjectMap<AEKeyType, MEStorage> other, IActionSource source) {
            this.items = items;
            this.fluids = fluids;
            this.other = other;
            this.source = source;
        }

        @Override
        public long insert(AEKey what, long amount, Actionable type) {
            return insert(what, amount, type, PatternProviderInsertionMode.DEFAULT);
        }

        @Override
        public long insert(AEKey what, long amount, Actionable type, PatternProviderInsertionMode mode) {
            if (what instanceof AEItemKey item) {
                return items == null ? 0 : insertItem(item, amount, type == Actionable.SIMULATE, mode, null);
            }
            if (what instanceof AEFluidKey fluid) {
                int request = (int) Math.min(amount, Integer.MAX_VALUE);
                return fluids == null ? 0 : fluids.fill(fluid.toStack(request), type.getFluidAction());
            }
            var storage = other == null ? null : other.get(what.getType());
            return storage == null ? 0 : storage.insert(what, amount, type, source);
        }

        long insertItem(AEItemKey item, long amount, boolean simulate, PatternProviderInsertionMode mode,
                        @Nullable BitSet claimed) {
            int request = (int) Math.min(amount, Integer.MAX_VALUE);
            var remaining = item.toStack(request);
            int slots = items.getSlots();
            // A real insert can resize a handler. Only the slots in this attempt's plan were probed.
            if (reservedFor != null) slots = Math.min(slots, reservedFor.length);
            int passes = mode == PatternProviderInsertionMode.PREFER_EMPTY ? 2 : 1;
            for (int pass = 0; pass < passes && !remaining.isEmpty(); pass++) {
                for (int slot = 0; slot < slots && !remaining.isEmpty(); slot++) {
                    if (claimed != null && claimed.get(slot)) continue;
                    if (reservedFor != null && reservedFor[slot] != null && !reservedFor[slot].equals(item)) continue;
                    if (mode != PatternProviderInsertionMode.DEFAULT
                        && items.getStackInSlot(slot).isEmpty() != (pass == 0)) continue;
                    int offered = remaining.getCount();
                    remaining = items.insertItem(slot, remaining, simulate);
                    if (claimed != null && remaining.getCount() < offered) claimed.set(slot);
                }
            }
            return request - remaining.getCount();
        }

        @Override
        public boolean containsPatternInput(Set<AEKey> inputs) {
            return contains(inputs);
        }

        @Override
        public boolean containsAnyStack() {
            return contains(null);
        }

        private boolean contains(@Nullable Set<AEKey> inputs) {
            if (items != null) {
                for (int slot = 0, size = items.getSlots(); slot < size; slot++) {
                    ItemStack stack = items.getStackInSlot(slot);
                    if (!stack.isEmpty() && (inputs == null || inputs.contains(AEItemKey.of(stack).dropSecondary()))) {
                        return true;
                    }
                }
            }
            if (fluids != null) {
                for (var tank : fluids.getTankProperties()) {
                    var stack = tank.getContents();
                    if (stack != null && stack.amount > 0
                        && (inputs == null || inputs.contains(AEFluidKey.of(stack).dropSecondary()))) return true;
                }
            }
            if (other != null) {
                for (var it = Reference2ObjectMaps.fastIterator(other); it.hasNext(); ) {
                    var contents = it.next().getValue().getAvailableStacks();
                    if (inputs == null ? !contents.isEmpty()
                        : contents.anyMatch((key, amount) -> inputs.contains(key.dropSecondary()))) return true;
                }
            }
            return false;
        }

        @Override
        public boolean hasEmptySlots() {
            if (items == null) return false;
            for (int slot = 0, size = items.getSlots(); slot < size; slot++) {
                if (items.getStackInSlot(slot).isEmpty()) return true;
            }
            return false;
        }
    }
}
