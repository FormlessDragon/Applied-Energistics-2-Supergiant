package ae2.starmap;

import ae2.api.crafting.IPatternDetails;
import ae2.api.inventories.InternalInventory;
import ae2.api.inventories.VersionedInternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IGridService;
import ae2.api.networking.IGridServiceProvider;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.starmap.StarmapEncoders;
import ae2.core.AELog;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.me.service.ActivePatternProviderDirectory;
import ae2.me.service.CraftingService;
import ae2.parts.AEBasePart;
import ae2.text.TextComponents;
import ae2.tile.crafting.TilePatternStarmapDispatcher;
import ae2.util.ListIteration;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongMaps;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.ints.IntLists;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.Reference2IntMaps;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import org.jetbrains.annotations.Nullable;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.RandomAccess;
import java.util.function.ToIntFunction;

public final class StarmapGrid implements IGridService, IGridServiceProvider {
    private final ReferenceOpenHashSet<EditListener> editListeners = new ReferenceOpenHashSet<>();
    private final IGrid grid;
    private final Reference2IntOpenHashMap<PatternContainer> attachedOwners = new Reference2IntOpenHashMap<>();
    private final ReferenceOpenHashSet<TilePatternStarmapDispatcher> devices = new ReferenceOpenHashSet<>();
    private final Reference2LongOpenHashMap<TilePatternStarmapDispatcher> reconciled = new Reference2LongOpenHashMap<>();
    private final Reference2ObjectOpenHashMap<PatternContainer, ProviderSlots> sourceInventories = new Reference2ObjectOpenHashMap<>();
    private final ObjectLinkedOpenHashSet<AEKey> pendingOutputs = new ObjectLinkedOpenHashSet<>();
    private final Object2ObjectOpenHashMap<AEKey, Reference2ObjectOpenHashMap<IPatternDetails, Entry>> outputs = new Object2ObjectOpenHashMap<>();
    private final Object2ObjectOpenHashMap<AEItemKey, ObjectArrayList<IPatternDetails>> byDefinition = new Object2ObjectOpenHashMap<>();
    private final Int2ObjectLinkedOpenHashMap<NBTTagCompound> published = new Int2ObjectLinkedOpenHashMap<>();
    private final Reference2IntOpenHashMap<NBTTagCompound> wireSizes = new Reference2IntOpenHashMap<>();
    private final Int2ObjectLinkedOpenHashMap<NBTTagCompound> pendingChanges = new Int2ObjectLinkedOpenHashMap<>();
    private final Long2ObjectLinkedOpenHashMap<ObjectArrayList<NBTTagCompound>> history =
        new Long2ObjectLinkedOpenHashMap<>();
    private final Int2LongOpenHashMap blockVersions = new Int2LongOpenHashMap();
    private long version = Long.MIN_VALUE;
    private List<NBTTagCompound> rows;
    private List<NBTTagList> pages;
    private int historyRows;
    private int[] manifest;
    private long deltaBase = Long.MIN_VALUE, publishedVersion = Long.MIN_VALUE;
    private long publishedCrafting = Long.MIN_VALUE, namesRevision;
    private Object2ObjectOpenHashMap<AEItemKey, ObjectArrayList<IPatternDetails>> previousDefinitions;
    private int nextRowId, lastPublishedRowId;
    private int omittedRows;
    private long lastWorkTick = Long.MIN_VALUE;
    private AEKey buildingOutput;
    private List<IPatternDetails> indexedPatterns;
    private int patternIndex;
    private Iterator<IPatternDetails> sequentialPatterns;
    private Reference2ObjectOpenHashMap<IPatternDetails, Entry> oldEntries, newEntries;
    private long draftCheck = Long.MIN_VALUE;
    public StarmapGrid(IGrid grid) {
        this.grid = grid;
    }

    public static NBTTagCompound row(IPatternDetails pattern, boolean draft) {
        var row = new NBTTagCompound();
        var definition = pattern.getDefinition().toTag();
        row.setTag("definition", definition);
        row.setUniqueId("ref", StarmapWire.reference(definition));
        row.setBoolean("draft", draft);
        row.setTag("output", GenericStack.writeTag(pattern.getPrimaryOutput()));
        var inputs = new ObjectLinkedOpenHashSet<AEKey>();
        // The crafting editor shows recipe containers. Index what the grid actually consumes.
        var form = pattern instanceof AECraftingPattern ? null : StarmapEncoders.open(pattern);
        if (form != null) {
            ListIteration.forEach(form.inputs(), input -> {
                if (input != null) inputs.add(input.what());
            });
        } else {
            for (var input : pattern.getInputs()) {
                var choices = input.possibleInputs();
                if (choices.length != 0 && choices[0] != null) inputs.add(choices[0].what());
            }
        }
        var list = new NBTTagList();
        for (var key : inputs) list.appendTag(key.toTagGeneric());
        row.setTag("inputs", list);
        var searchInputs = new ObjectLinkedOpenHashSet<>(inputs);
        for (var ingredient : pattern.getInputs()) {
            for (var choice : ingredient.possibleInputs()) {
                if (choice != null) searchInputs.add(choice.what());
            }
        }
        var search = new NBTTagList();
        for (var key : searchInputs) search.appendTag(key.toTagGeneric());
        row.setTag("searchInputs", search);
        var outputs = new NBTTagList();
        ListIteration.forEach(pattern.getOutputs(), output -> {
            if (output != null) outputs.appendTag(output.what().toTagGeneric());
        });
        row.setTag("outputs", outputs);
        return row;
    }

    public static String name(PatternContainer target) {
        return sourceLabel(target).getUnformattedText();
    }

    private static ITextComponent sourceLabel(PatternContainer target) {
        var name = target.getTerminalGroup().name();
        TileEntity tile = target instanceof TileEntity te ? te :
            target instanceof AEBasePart part ? part.getTileEntity() : null;
        return tile == null ? name : name.createCopy().appendText(" [" + tile.getPos().getX() + ", "
            + tile.getPos().getY() + ", " + tile.getPos().getZ() + "]");
    }

    public static NBTTagCompound removal(int id) {
        var tag = new NBTTagCompound();
        tag.setInteger("id", id);
        return tag;
    }

    public static int countRows(List<NBTTagList> pages) {
        int count = 0;
        var iterator = pages instanceof RandomAccess ? null : pages.iterator();
        for (int i = 0, length = pages.size(); i < length; i++) {
            var page = iterator == null ? pages.get(i) : iterator.next();
            count += page.tagCount();
        }
        return count;
    }

    /**
     * Bound normal delivery per tick while keeping large individual definitions intact for packet fragmentation.
     */
    public static List<NBTTagList> batch(List<NBTTagCompound> rows) {
        return batch(rows, StarmapGrid::wireSize);
    }

    private static List<NBTTagList> batch(List<NBTTagCompound> rows, ToIntFunction<NBTTagCompound> sizeOf) {
        var pages = new ObjectArrayList<NBTTagList>();
        var page = new NBTTagList();
        int size = 0;
        var iterator = rows instanceof RandomAccess ? null : rows.iterator();
        for (int i = 0, length = rows.size(); i < length; i++) {
            var row = iterator == null ? rows.get(i) : iterator.next();
            int bytes = sizeOf.applyAsInt(row);
            if (bytes <= 0) continue;
            if (size > 0 && size + (long) bytes > 49152) {
                pages.add(page);
                page = new NBTTagList();
                size = 0;
            }
            page.appendTag(row);
            size += bytes;
        }
        if (size > 0) pages.add(page);
        return pages;
    }

    private static int wireSize(NBTTagCompound row) {
        var counter = new DataOutputStream(OutputStream.nullOutputStream());
        try {
            var summary = row;
            if (row.hasUniqueId("ref")) {
                summary = new NBTTagCompound();
                for (var key : row.getKeySet()) if (!key.equals("definition")) summary.setTag(key, row.getTag(key));
            }
            CompressedStreamTools.write(summary, counter);
            if (counter.size() > 49152 && row.hasUniqueId("ref")) {
                var singleton = new NBTTagList();
                singleton.appendTag(row);
                var page = new NBTTagCompound();
                StarmapWire.writePage(page, singleton);
                counter = new DataOutputStream(OutputStream.nullOutputStream());
                CompressedStreamTools.write(page, counter);
            }
            return counter.size() <= 8 * 1024 * 1024 - 4096 ? counter.size() : 0;
        } catch (IOException | RuntimeException e) {
            AELog.debug("Cannot serialize starmap pattern: %s", e.toString());
            return 0;
        }
    }

    public int[] manifest() {
        if (manifest == null) {
            manifest = new int[blockVersions.size() * 3];
            int i = 0;
            for (var it = Int2LongMaps.fastIterator(blockVersions); it.hasNext(); ) {
                var entry = it.next();
                long version = entry.getLongValue();
                manifest[i++] = entry.getIntKey();
                manifest[i++] = (int) (version >>> 32);
                manifest[i++] = (int) version;
            }
        }
        return manifest;
    }

    public int[] changedBlocks(int[] client) {
        var blocks = new IntOpenHashSet(blockVersions.keySet());
        for (int i = 0; i + 2 < client.length; i += 3) {
            int block = client[i];
            if (block < 0 || block > (Integer.MAX_VALUE >>> 7)) continue;
            long version = ((long) client[i + 1] << 32) | Integer.toUnsignedLong(client[i + 2]);
            if (blockVersions.containsKey(block) && blockVersions.get(block) == version) blocks.remove(block);
            else blocks.add(block);
        }
        return blocks.toIntArray();
    }

    public void collectBlocks(int[] blocks, List<NBTTagCompound> result) {
        for (int block : blocks) {
            for (int slot = 0; slot < 128; slot++) {
                var row = published.get((block << 7) | slot);
                if (row != null) result.add(row);
            }
        }
    }

    public void addEditListener(EditListener listener) {
        editListeners.add(listener);
    }

    public void removeEditListener(EditListener listener) {
        editListeners.remove(listener);
    }

    public void patternEdited(@Nullable TilePatternStarmapDispatcher draftOwner, AEItemKey from, AEItemKey to) {
        if (!from.equals(to)) {
            for (var listener : editListeners) listener.patternEdited(draftOwner, from, to);
        }
    }

    @Override
    public void addNode(IGridNode node, @Nullable NBTTagCompound data) {
        if (node.getOwner() instanceof PatternContainer target) attachedOwners.addTo(target, 1);
        if (node.getOwner() instanceof TilePatternStarmapDispatcher tile) devices.add(tile);
    }

    @Override
    public void removeNode(IGridNode node) {
        if (node.getOwner() instanceof PatternContainer target && attachedOwners.addTo(target, -1) <= 1) {
            attachedOwners.removeInt(target);
            sourceInventories.remove(target);
        }
        if (node.getOwner() instanceof TilePatternStarmapDispatcher tile) {
            devices.remove(tile);
            reconciled.removeLong(tile);
        }
    }

    @Override
    public void onServerEndTick() {
        if (devices.isEmpty()) return;
        boolean prepared = false;
        for (var tile : devices) {
            if (tile.getMainNode().isActive()) {
                if (!prepared) {
                    prepare(tile.getWorld().getTotalWorldTime());
                    prepared = true;
                }
                reconcileDevice(tile);
            }
        }
    }

    public void reconcileDevice(TilePatternStarmapDispatcher tile) {
        if (tile.drafts().isEmpty()) return;
        long current = grid.getCraftingService().getCraftablesVersion();
        if (current != draftCheck) {
            reconciled.clear();
            draftCheck = current;
        }
        if (reconciled.getOrDefault(tile, -1L) != tile.draftVersion()) {
            tile.reconcile(grid);
            reconciled.put(tile, tile.draftVersion());
        }
    }

    private void collectChanges() {
        var service = grid.getCraftingService();
        long current = service.getCraftablesVersion();
        if (version == current) return;
        var changes = service instanceof CraftingService crafting ? crafting.takeStarmapChanges() : null;
        if (changes == null || version == Long.MIN_VALUE) {
            pendingOutputs.addAll(outputs.keySet());
            if (buildingOutput != null) pendingOutputs.add(buildingOutput);
            pendingOutputs.addAll(service.getCraftables(_ -> true));
        } else {
            pendingOutputs.addAll(changes);
        }
        version = current;
    }

    /**
     * All menus on this grid share the same encoding budget each server tick.
     */
    public boolean prepare(long tick) {
        collectChanges();
        if (lastWorkTick != tick && (buildingOutput != null || !pendingOutputs.isEmpty())) {
            lastWorkTick = tick;
            advance(System.nanoTime() + 4_000_000L);
        }
        if (buildingOutput != null || !pendingOutputs.isEmpty()) return false;
        publishChanges();
        return true;
    }

    public long revision() {
        return publishedVersion;
    }

    public long namesRevision() {
        return namesRevision;
    }

    public void providerRenamed(ICraftingProvider provider) {
        ListIteration.forEach(provider.getAvailablePatterns(), pattern -> pendingOutputs.add(pattern.getPrimaryOutput().what()));
        namesRevision++;
    }

    private void publishChanges() {
        if (publishedCrafting == version && pendingChanges.isEmpty()) return;
        deltaBase = publishedVersion;
        publishedVersion++;
        publishedCrafting = version;
        lastPublishedRowId = nextRowId;
        var changes = new ObjectArrayList<>(pendingChanges.values());
        var removedBlocks = new IntOpenHashSet();
        Object[] rows = changes.elements();
        int changeCount = changes.size();
        for (int i = 0; i < changeCount; i++) {
            var row = (NBTTagCompound) rows[i];
            int block = row.getInteger("id") >>> 7;
            blockVersions.put(block, publishedVersion);
            if (!row.hasKey("definition")) removedBlocks.add(block);
        }
        for (int block : removedBlocks) {
            int slot = 0;
            while (slot < 128 && !published.containsKey((block << 7) | slot)) slot++;
            if (slot == 128) blockVersions.remove(block);
        }
        manifest = null;
        history.put(deltaBase, changes);
        historyRows += changeCount;
        while (history.size() > 1 && (history.size() > 32 || historyRows > 8192)) {
            historyRows -= history.removeFirst().size();
        }
        pendingChanges.clear();
    }

    public @Nullable List<NBTTagCompound> changesSince(long baseline) {
        if (baseline == publishedVersion) return ObjectLists.emptyList();
        if (!history.containsKey(baseline)) return null;
        if (baseline == deltaBase) return history.get(baseline);
        var changed = new Int2ObjectLinkedOpenHashMap<NBTTagCompound>();
        for (long revision = baseline; revision != publishedVersion; revision++) {
            var delta = history.get(revision);
            Object[] rows = delta.elements();
            for (int i = 0, size = delta.size(); i < size; i++) {
                var row = (NBTTagCompound) rows[i];
                changed.put(row.getInteger("id"), row);
            }
        }
        return new ObjectArrayList<>(changed.values());
    }

    private void advance(long deadline) {
        var names = new Reference2ObjectOpenHashMap<PatternContainer, String>();
        while (buildingOutput != null || !pendingOutputs.isEmpty()) {
            if (buildingOutput == null) {
                buildingOutput = pendingOutputs.removeFirst();
                var patterns = grid.getCraftingService().getCraftingFor(buildingOutput);
                if (patterns instanceof List<IPatternDetails> list && list instanceof RandomAccess) {
                    indexedPatterns = list;
                    patternIndex = 0;
                } else {
                    sequentialPatterns = patterns.iterator();
                }
                oldEntries = outputs.remove(buildingOutput);
                newEntries = new Reference2ObjectOpenHashMap<>();
                previousDefinitions = null;
            }
            if (indexedPatterns != null ? patternIndex < indexedPatterns.size() : sequentialPatterns.hasNext()) {
                var pattern = indexedPatterns != null ? indexedPatterns.get(patternIndex++) : sequentialPatterns.next();
                var existing = oldEntries == null ? null : oldEntries.remove(pattern);
                if (existing != null && existing.id != 0) {
                    var row = published.get(existing.id);
                    var providers = providerNames(pattern, names);
                    if (!providers.equals(row.getTagList("providers", 8))) {
                        var updated = row.copy();
                        updated.setTag("providers", providers);
                        publish(existing.id, updated);
                    }
                }
                newEntries.put(pattern, existing != null ? existing : add(pattern, names));
            } else {
                if (oldEntries != null) {
                    for (var it = Reference2ObjectMaps.fastIterator(oldEntries); it.hasNext(); ) {
                        var entry = it.next();
                        remove(entry.getKey(), entry.getValue());
                    }
                }
                if (!newEntries.isEmpty()) outputs.put(buildingOutput, newEntries);
                indexedPatterns = null;
                sequentialPatterns = null;
                buildingOutput = null;
                oldEntries = null;
                newEntries = null;
                previousDefinitions = null;
            }
            if (System.nanoTime() >= deadline) return;
        }
    }

    private NBTTagList providerNames(IPatternDetails pattern, Reference2ObjectOpenHashMap<PatternContainer, String> labels) {
        var names = new ObjectLinkedOpenHashSet<String>();
        if (grid.getCraftingService() instanceof CraftingService crafting) {
            for (var it = Reference2IntMaps.fastIterator(crafting.getSourceCounts(pattern)); it.hasNext(); ) {
                var source = it.next().getKey();
                if (source instanceof PatternContainer target && target.getGrid() == grid) {
                    names.add(labels.computeIfAbsent(target, (PatternContainer provider) ->
                        TextComponents.componentKey(provider.getTerminalGroup().name())));
                } else names.add(TextComponents.componentKey(new TextComponentString(source.getClass().getSimpleName())));
            }
        }
        var list = new NBTTagList();
        for (var name : names) list.appendTag(new NBTTagString(name));
        return list;
    }

    private void publish(int id, NBTTagCompound row) {
        wireSizes.removeInt(published.put(id, row));
        wireSizes.put(row, wireSize(row));
        pendingChanges.put(id, row);
        rows = null;
        pages = null;
    }

    private Entry add(IPatternDetails pattern, Reference2ObjectOpenHashMap<PatternContainer, String> names) {
        AEItemKey definition = null;
        int id = 0;
        try {
            definition = pattern.getDefinition();
            var data = row(pattern, false);
            data.setTag("providers", providerNames(pattern, names));
            var previous = reuse(pattern, definition, data);
            if (previous != null) return previous;
            int number = Math.incrementExact(nextRowId);
            data.setInteger("id", number);
            int bytes = wireSize(data);
            if (bytes > 0) {
                wireSizes.put(data, bytes);
                nextRowId = number;
                id = number;
                published.put(id, data);
                pendingChanges.put(id, data);
                rows = null;
                pages = null;
            }
        } catch (RuntimeException e) {
            AELog.warn(e, "Unable to read starmap pattern from %s", pattern.getClass().getName());
        }
        if (id == 0) omittedRows++;
        if (definition != null)
            byDefinition.computeIfAbsent(definition, ignored -> new ObjectArrayList<>()).add(pattern);
        return new Entry(definition, id);
    }

    private @Nullable Entry reuse(IPatternDetails pattern, AEItemKey definition, NBTTagCompound data) {
        if (oldEntries == null || oldEntries.isEmpty()) return null;
        if (previousDefinitions == null) {
            previousDefinitions = new Object2ObjectOpenHashMap<>();
            for (var it = Reference2ObjectMaps.fastIterator(oldEntries); it.hasNext(); ) {
                var entry = it.next();
                previousDefinitions.computeIfAbsent(entry.getValue().definition, ignored -> new ObjectArrayList<>())
                                   .add(entry.getKey());
            }
        }
        var candidates = previousDefinitions.get(definition);
        if (candidates == null) return null;
        Object[] elements = candidates.elements();
        for (int i = candidates.size() - 1; i >= 0; i--) {
            var old = (IPatternDetails) elements[i];
            var entry = oldEntries.get(old);
            if (entry == null || entry.id == 0) continue;
            data.setInteger("id", entry.id);
            if (!data.equals(published.get(entry.id))) continue;
            oldEntries.remove(old);
            candidates.remove(i);
            var copies = byDefinition.get(definition);
            Object[] stored = copies.elements();
            for (int j = 0, size = copies.size(); j < size; j++) {
                if (stored[j] == old) {
                    copies.set(j, pattern);
                    break;
                }
            }
            return entry;
        }
        return null;
    }

    private void remove(IPatternDetails pattern, Entry entry) {
        if (entry.id == 0) omittedRows--;
        else {
            wireSizes.removeInt(published.remove(entry.id));
            if (entry.id <= lastPublishedRowId) pendingChanges.put(entry.id, removal(entry.id));
            else pendingChanges.remove(entry.id);
            rows = null;
            pages = null;
        }
        if (entry.definition != null) {
            var copies = byDefinition.get(entry.definition);
            copies.removeIf(other -> other == pattern);
            if (copies.isEmpty()) byDefinition.remove(entry.definition);
        }
    }

    public List<NBTTagCompound> rows() {
        collectChanges();
        advance(Long.MAX_VALUE);
        publishChanges();
        if (rows == null) rows = ObjectLists.unmodifiable(new ObjectArrayList<>(published.values()));
        return rows;
    }

    public List<NBTTagList> pages() {
        var current = rows();
        if (pages == null) pages = batch(current, wireSizes::getInt);
        return pages;
    }

    /** Search-only packets project the same rows. Only drafts are private to the dispatcher. */
    public List<NBTTagList> searchPages(Collection<NBTTagCompound> drafts) {
        var shared = pages();
        if (drafts.isEmpty()) return shared;
        var combined = new ObjectArrayList<>(shared);
        combined.addAll(batch(new ObjectArrayList<>(drafts)));
        return combined;
    }

    public int omittedRows() {
        return omittedRows;
    }

    public @Nullable IPatternDetails find(AEItemKey key) {
        collectChanges();
        if (buildingOutput != null || !pendingOutputs.isEmpty()) {
            if (grid.getCraftingService() instanceof CraftingService crafting)
                return crafting.findPatternDefinition(key);
            advance(Long.MAX_VALUE);
        }
        var copies = byDefinition.get(key);
        return copies == null ? null : copies.getFirst();
    }

    public List<Source> sources(AEItemKey key) {
        return sourceSnapshot(key).sources();
    }

    public SourceSnapshot sourceSnapshot(AEItemKey key) {
        return sourceSnapshot(key, null);
    }

    /** Capture all selected definitions before the first write. Never share this index between actions. */
    public final class SourceBatch {
        private final Reference2ObjectOpenHashMap<PatternContainer, ProviderSlots> providers = new Reference2ObjectOpenHashMap<>();

        private SourceBatch() {
        }

        public List<Source> sources(AEItemKey key) {
            return sourceSnapshot(key, this).sources();
        }

        private Copies matchingSlots(PatternContainer target, AEItemKey key) {
            var slots = providers.get(target);
            if (slots == null) {
                var inventory = target.getTerminalPatternInventory();
                slots = indexSlots(target, inventory, inventory.size());
                providers.put(target, slots);
            }
            return slots.definitions().getOrDefault(key, Copies.EMPTY);
        }
    }

    public SourceBatch beginSourceBatch() {
        return new SourceBatch();
    }

    private SourceSnapshot sourceSnapshot(AEItemKey key, @Nullable SourceBatch batch) {
        var result = new ObjectArrayList<Source>();
        var counts = collectSources(key, result, batch);
        result.sort(Comparator.comparing(Source::name));
        return new SourceSnapshot(result, counts);
    }

    public SourceCounts sourceCounts(AEItemKey key) {
        return collectSources(key, null, null);
    }

    private SourceCounts collectSources(AEItemKey key, @Nullable ObjectArrayList<Source> result,
                                        @Nullable SourceBatch batch) {
        var pattern = find(key);
        if (pattern == null) return new SourceCounts(0, 0);
        var counts = ((CraftingService) grid.getCraftingService()).getSourceCounts(pattern);
        int writable = 0, readOnly = 0;
        for (var it = Reference2IntMaps.fastIterator(counts); it.hasNext(); ) {
            var entry = it.next();
            if (entry.getKey() instanceof PatternContainer target && target.getGrid() == grid) {
                var copies = batch == null ? matchingSlots(target, key, result != null) : batch.matchingSlots(target, key);
                int count = copies.count() == 0 ? entry.getIntValue() : copies.count();
                if (result != null) {
                    var label = sourceLabel(target);
                    result.add(new Source(label.getUnformattedText(), target, copies.slots(), count, label));
                }
                if (copies.count() > 0 && !target.isReadOnly()) writable += count;
                else readOnly += count;
            } else {
                if (result != null) result.add(new Source(entry.getKey().getClass().getSimpleName(), null,
                    IntLists.EMPTY_LIST, entry.getIntValue()));
                readOnly += entry.getIntValue();
            }
        }
        return new SourceCounts(writable, readOnly);
    }

    private Copies matchingSlots(PatternContainer target, AEItemKey key, boolean collectSlots) {
        var inventory = target.getTerminalPatternInventory();
        int size = inventory.size();
        if (inventory instanceof VersionedInternalInventory && attachedOwners.containsKey(target)) {
            return indexSlots(target, inventory, size).definitions().getOrDefault(key, Copies.EMPTY);
        }
        IntList slots = collectSlots ? new IntArrayList() : IntLists.EMPTY_LIST;
        int count = 0;
        for (int i = 0; i < size; i++) {
            var stack = inventory.getStackInSlot(i);
            if (key.matches(stack)) {
                if (collectSlots) slots.add(i);
                count = Math.addExact(count, stack.getCount());
            }
        }
        return new Copies(slots, count);
    }

    private ProviderSlots indexSlots(PatternContainer target, InternalInventory inventory, int size) {
        boolean reusable = inventory instanceof VersionedInternalInventory && attachedOwners.containsKey(target);
        long revision = reusable ? ((VersionedInternalInventory) inventory).getContentsVersion() : 0;
        if (reusable) {
            var cache = sourceInventories.get(target);
            if (cache != null && cache.inventory() == inventory && cache.revision() == revision && cache.size() == size) {
                return cache;
            }
        }
        var definitions = new Object2ObjectOpenHashMap<AEItemKey, Copies>();
        for (int i = 0; i < size; i++) {
            var stack = inventory.getStackInSlot(i);
            if (stack.isEmpty()) continue;
            var item = AEItemKey.of(stack);
            var existing = definitions.get(item);
            IntList slots = existing == null ? new IntArrayList() : existing.slots();
            slots.add(i);
            definitions.put(item, new Copies(slots, Math.addExact(existing == null ? 0 : existing.count(), stack.getCount())));
        }
        var indexed = new ProviderSlots(inventory, size, revision, definitions);
        if (reusable) sourceInventories.put(target, indexed);
        return indexed;
    }

    public List<PatternContainer> targets() {
        return grid.getService(ActivePatternProviderDirectory.class).getActiveProviders();
    }

    public interface EditListener {
        void patternEdited(@Nullable TilePatternStarmapDispatcher draftOwner, AEItemKey from, AEItemKey to);
    }

    private record Entry(AEItemKey definition, int id) {
    }

    private record Copies(IntList slots, int count) {
        private static final Copies EMPTY = new Copies(IntLists.EMPTY_LIST, 0);
    }

    private record ProviderSlots(InternalInventory inventory, int size, long revision,
                                 Object2ObjectOpenHashMap<AEItemKey, Copies> definitions) {
    }

    public record SourceSnapshot(List<Source> sources, SourceCounts counts) {
    }

    public record SourceCounts(int writable, int readOnly) {
    }

    public record Source(String name, @Nullable PatternContainer target, IntList slots, int count, ITextComponent displayName) {
        public Source(String name, @Nullable PatternContainer target, IntList slots, int count) {
            this(name, target, slots, count, new TextComponentString(name));
        }

        public Source {
            slots = IntLists.unmodifiable(slots);
        }

        public boolean writable() {
            return target != null && !target.isReadOnly() && !slots.isEmpty();
        }

    }
}
