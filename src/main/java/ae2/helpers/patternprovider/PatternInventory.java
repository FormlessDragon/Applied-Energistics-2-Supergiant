package ae2.helpers.patternprovider;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.inventories.BaseInternalInventory;
import ae2.api.inventories.VersionedInternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.core.definitions.AEItems;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.me.service.CraftingService;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.InternalInventoryHost;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Single-pattern slots shared by providers and assemblers. Physical keys change immediately, even when
 * publication to the crafting service is batched. Only the slot that was written loses its decoded value.
 */
public final class PatternInventory extends AppEngInternalInventory {
    private final Supplier<World> level;
    private final Supplier<IGrid> grid;
    private final boolean assembler;
    private final Entry[] entries;
    private long changes;
    private final Object2IntOpenHashMap<AEItemKey> occurrences = new Object2IntOpenHashMap<>();

    public PatternInventory(InternalInventoryHost host, int size, boolean assembler, Supplier<World> level,
                            Supplier<IGrid> grid) {
        super(host, size, 1);
        this.level = level;
        this.grid = grid;
        this.assembler = assembler;
        this.entries = new Entry[size];
    }

    @Override
    public void readFromNBT(NBTTagCompound data, String name) {
        super.readFromNBT(data, name);
        changes++;
        occurrences.clear();
        for (int i = 0; i < entries.length; i++) {
            var key = AEItemKey.of(getStackInSlot(i));
            entries[i] = key == null ? null : new Entry(key);
            if (key != null) occurrences.addTo(key, 1);
        }
    }

    @Override
    public void setItemDirect(int slot, ItemStack stack) {
        var key = AEItemKey.of(stack);
        var existing = entries[slot];
        if (key == null && existing == null) return;
        if (existing != null && existing.key.equals(key)) {
            super.setItemDirect(slot, stack);
            return;
        }
        store(slot, stack, key == null ? null : new Entry(key));
    }

    @Override
    protected void onContentsChanged(int slot) {
        changes++;
        super.onContentsChanged(slot);
    }

    private void store(int slot, ItemStack stack, @Nullable Entry entry) {
        var previous = entries[slot];
        if (previous != null && occurrences.addTo(previous.key, -1) == 1) {
            occurrences.removeInt(previous.key);
        }
        entries[slot] = entry;
        if (entry != null) occurrences.addTo(entry.key, 1);
        super.setItemDirect(slot, stack);
    }

    private boolean accepts(@Nullable IPatternDetails details) {
        return details != null && (details instanceof IAssemblerPattern) == assembler;
    }

    private boolean canPlace(int slot, AEItemKey key) {
        int count = occurrences.getInt(key);
        return count == 0 || count == 1 && entries[slot] != null && key.equals(entries[slot].key);
    }

    @Override
    public boolean isItemValid(int slot, ItemStack stack) {
        return prepare(slot, stack) != null;
    }

    @Nullable
    private Entry prepare(int slot, ItemStack stack) {
        if (stack.isEmpty() || !super.isItemValid(slot, stack)) return null;
        var key = AEItemKey.of(stack);
        if (!canPlace(slot, key)) return null;
        var current = entries[slot];
        if (current != null && current.key.equals(key)) return getPattern(slot, level.get());
        return decode(new Entry(key), level.get());
    }

    @Override
    public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
        if (!getStackInSlot(slot).isEmpty()) return stack;
        var entry = prepare(slot, stack);
        if (entry == null) return stack;
        if (!simulate) {
            if (!getStackInSlot(slot).isEmpty()) return stack;
            store(slot, entry.key.toStack(), entry);
        }
        return stack.getCount() == 1 ? ItemStack.EMPTY : entry.key.toStack(stack.getCount() - 1);
    }

    @Nullable
    public Entry getPattern(int slot, @Nullable World world) {
        var entry = entries[slot];
        if (entry == null || world == null) return null;
        if (entry.world == world) return entry.details == null ? null : entry;
        if (entry.world != null) entries[slot] = entry = new Entry(entry.key);
        return decode(entry, world);
    }

    @Nullable
    private Entry decode(Entry entry, @Nullable World world) {
        if (world == null) return null;
        // Mark the in-flight decode so a reentrant lookup cannot recurse. A failed lookup must not
        // hide the slot on subsequent rebuilds in the same world.
        entry.world = world;
        try {
            var details = resolve(entry.key, world, grid.get());
            if (!accepts(details)) return null;
            entry.details = details;
            return entry;
        } finally {
            if (entry.details == null) entry.world = null;
        }
    }

    @Nullable
    private static Class<? extends IPatternDetails> builtInType(AEItemKey key) {
        if (AEItems.CRAFTING_PATTERN.is(key)) return AECraftingPattern.class;
        if (AEItems.PROCESSING_PATTERN.is(key)) return AEProcessingPattern.class;
        return null;
    }

    @Nullable
    private static IPatternDetails resolve(AEItemKey key, World world, @Nullable IGrid grid) {
        // Only the two native decoders are known to depend solely on the definition. Third-party
        // decoders can inspect the world or implement only the ItemStack overload.
        var type = builtInType(key);
        if (type == null) return PatternDetailsHelper.decodePattern(key.toStack(), world);
        if (grid != null && grid.getCraftingService() instanceof CraftingService crafting) {
            var saved = crafting.findCachedPatternDefinition(key);
            if (saved != null) {
                var base = PseudoPatternDetails.unwrap(saved);
                if (base.getClass() == type) return base;
            }
        }
        return PatternDetailsHelper.decodePattern(key, world);
    }

    public static final class Entry {
        public final AEItemKey key;
        private World world;
        private IPatternDetails details;
        private IPatternDetails pseudo;
        private AEKey[] inputs;

        private Entry(AEItemKey key) {
            this.key = key;
        }

        public IPatternDetails details() {
            return details;
        }

        IPatternDetails pseudo() {
            if (pseudo == null) pseudo = PseudoPatternDetails.wrap(details);
            return pseudo;
        }

        AEKey[] inputs() {
            if (inputs == null) {
                var allInputs = details.getInputs();
                var keys = new ObjectArrayList<AEKey>(allInputs.length);
                for (var input : allInputs) {
                    for (var candidate : input.possibleInputs()) keys.add(candidate.what().dropSecondary());
                }
                inputs = keys.toArray(AEKey[]::new);
            }
            return inputs;
        }
    }

    /** One transfer, with one decode per world, including worlds that reject this pattern. */
    public static final class Transfer {
        private final AEItemKey key;
        private final IPatternDetails details;
        private final World source;
        private Reference2ObjectOpenHashMap<World, IPatternDetails> otherWorlds;

        private Transfer(AEItemKey key, IPatternDetails details, World source) {
            this.key = key;
            this.details = details;
            this.source = source;
        }

        /** Reuse a definition already decoded on the server in the given world. */
        public static Transfer fromDecoded(IPatternDetails details, World source) {
            return new Transfer(details.getDefinition(), details, source);
        }

        @Nullable
        public static Transfer decode(ItemStack stack, World source, @Nullable IGrid grid) {
            var key = AEItemKey.of(stack);
            if (key == null) return null;
            var details = resolve(key, source, grid);
            return details == null ? null : new Transfer(key, details, source);
        }

        public AEItemKey key() {
            return key;
        }

        public IPatternDetails details() {
            return details;
        }

        public boolean isAssembler() {
            return details instanceof IAssemblerPattern;
        }

        @Nullable
        private IPatternDetails in(World target) {
            if (target == source || details.getClass() == builtInType(key)) return details;
            if (otherWorlds == null) otherWorlds = new Reference2ObjectOpenHashMap<>(1);
            if (!otherWorlds.containsKey(target)) {
                otherWorlds.put(target, PatternDetailsHelper.decodePattern(key.toStack(), target));
            }
            return otherWorlds.get(target);
        }
    }

    /** Stable terminal view that honors the capacity cards currently installed. */
    public final class Active extends BaseInternalInventory implements VersionedInternalInventory {
        private final IntSupplier size;
        private final LongSupplier version;

        public Active(IntSupplier size, LongSupplier version) {
            this.size = size;
            this.version = version;
        }

        @Override
        public long getContentsVersion() {
            // Physical edits can precede publication when several writes share a batch.
            return changes + version.getAsLong();
        }

        @Override
        public int size() {
            return size.getAsInt();
        }

        private boolean enabled(int slot) {
            return slot >= 0 && slot < size();
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            return enabled(slot) ? PatternInventory.this.getStackInSlot(slot) : ItemStack.EMPTY;
        }

        @Override
        public void setItemDirect(int slot, ItemStack stack) {
            if (enabled(slot)) PatternInventory.this.setItemDirect(slot, stack);
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return enabled(slot) && PatternInventory.this.isItemValid(slot, stack);
        }

        @Override
        public int getSlotLimit(int slot) {
            return PatternInventory.this.getSlotLimit(slot);
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            return enabled(slot) ? PatternInventory.this.insertItem(slot, stack, simulate) : stack;
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            return enabled(slot) ? PatternInventory.this.extractItem(slot, amount, simulate) : ItemStack.EMPTY;
        }

        @Nullable
        public IPatternDetails getPatternDetails(int slot) {
            var entry = getPattern(slot, level.get());
            return entry == null ? null : entry.details;
        }

        /** The terminal only reads this snapshot. Identity stays stable across unrelated slot edits. */
        public ItemStack getDisplayStack(int slot, boolean assemblerContainer) {
            if (assembler != assemblerContainer) return ItemStack.EMPTY;
            var entry = getPattern(slot, level.get());
            if (entry == null) return ItemStack.EMPTY;
            int count = PatternInventory.this.getStackInSlot(slot).getCount();
            return count == 1 ? entry.key.getReadOnlyStack() : entry.key.toStack(count);
        }

        public boolean contains(AEItemKey key) {
            return occurrences.containsKey(key);
        }

        public boolean canInsert(int slot, Transfer pattern) {
            if (!enabled(slot) || entries[slot] != null || contains(pattern.key)) return false;
            var world = level.get();
            return world != null && accepts(pattern.in(world))
                && PatternInventory.super.isItemValid(slot, pattern.key.getReadOnlyStack());
        }

        public boolean setPattern(int slot, Transfer pattern, ItemStack expected) {
            World world = level.get();
            if (world == null) return false;
            var details = pattern.in(world);
            if (!accepts(details) || !enabled(slot) || !canPlace(slot, pattern.key)) return false;
            var stack = pattern.key.toStack();
            if (!PatternInventory.super.isItemValid(slot, stack)) return false;
            // A decoder may itself edit the grid. Never overwrite another insertion during validation.
            var current = PatternInventory.this.getStackInSlot(slot);
            if (expected.isEmpty() ? !current.isEmpty() : current != expected) return false;
            var entry = new Entry(pattern.key);
            entry.details = details;
            entry.world = world;
            store(slot, stack, entry);
            return true;
        }
    }
}
