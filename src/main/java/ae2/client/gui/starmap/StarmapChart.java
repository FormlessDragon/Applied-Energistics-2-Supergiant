package ae2.client.gui.starmap;

import ae2.api.client.AEKeyRendering;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AmountFormat;
import ae2.api.stacks.GenericStack;
import ae2.client.gui.me.search.AEKeySearch;
import ae2.container.me.starmap.StarmapSessionRows;
import ae2.starmap.StarmapWire;
import ae2.util.CollectionLoops;
import ae2.util.ListIteration;
import com.google.common.hash.Hashing;
import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextFormatting;
import net.minecraftforge.common.util.Constants;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.RandomAccess;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

public final class StarmapChart {
    static final int INACTIVE = 3;
    private static final int BULK_ROWS = 32;
    private static final int ASYNC_MIN_ROWS = 64;
    private static final int LIVE = 0;
    private static final int DRAFT = 1;
    private static final int MATERIAL = 2;
    private static final int PRODUCT = 4;
    private static final double MIN_ZOOM = .045;
    private static final double MAX_ZOOM = 6;
    private static final long FOCUS_DURATION = 230_000_000L;
    private static final ExecutorService LAYOUT_WORKER = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("AE2 starmap layout").factory());
    private final ReferenceLinkedOpenHashSet<Node> onScreen = new ReferenceLinkedOpenHashSet<>();
    private final ObjectArrayList<Node> viewportNodes = new ObjectArrayList<>();
    private final StarmapEdge clippedEdge = new StarmapEdge();
    private final Reference2ObjectOpenHashMap<NBTTagCompound, Prepared> decoded = new Reference2ObjectOpenHashMap<>();
    private final int[] counts = new int[3];
    private final ObjectArrayList<Node> matches = new ObjectArrayList<>();
    private final AEKeySearch inputMatcher = new AEKeySearch(), outputMatcher = new AEKeySearch();
    private final Predicate<AEKey> testInput = inputMatcher::matches, testOutput = outputMatcher::matches;
    private final IntLinkedOpenHashSet selection = new IntLinkedOpenHashSet();
    private final Object2BooleanOpenHashMap<AEKey> inputHits = new Object2BooleanOpenHashMap<>(), outputHits = new Object2BooleanOpenHashMap<>();
    private final ObjectLinkedOpenHashSet<AEKey> contextInputs = new ObjectLinkedOpenHashSet<>();
    private final ObjectArrayList<Node> compactNodes = new ObjectArrayList<>();
    private final ObjectArrayList<Edge> filteredEdges = new ObjectArrayList<>();
    private final Object2ObjectOpenHashMap<AEItemKey, UUID> knownReferences = new Object2ObjectOpenHashMap<>();
    private final Reference2ObjectOpenHashMap<NBTTagCompound, Prepared> prefetched = new Reference2ObjectOpenHashMap<>();
    private ReferenceLinkedOpenHashSet<Node> nodes = new ReferenceLinkedOpenHashSet<>();
    private ReferenceLinkedOpenHashSet<Node> symbols = new ReferenceLinkedOpenHashSet<>();
    private long edgePass, projectionVersion;
    private StarmapLayout layout = new StarmapLayout();
    private Object2ObjectOpenHashMap<AEKey, Links> links = new Object2ObjectOpenHashMap<>();
    private Reference2ObjectOpenHashMap<NBTTagCompound, Node> rowNodes = new Reference2ObjectOpenHashMap<>();
    private List<NBTTagCompound> loading;
    private int decodeIndex;
    private Iterator<NBTTagCompound> sequentialRows;
    private int newlyDecoded;
    private List<NBTTagCompound> building;
    private CompletableFuture<StarmapChart> future;
    private Object2ObjectOpenHashMap<NodeId, Node> byId = new Object2ObjectOpenHashMap<>();
    private Object2ObjectOpenHashMap<NodeId, ReferenceLinkedOpenHashSet<Node>> duplicates = new Object2ObjectOpenHashMap<>();
    private int width;
    private int height;
    private int filter;
    private NodeId currentMatch;
    private String inputSearch = "";
    private String outputSearch = "";
    private String providerSearch = "";
    private boolean compactNeedsRefresh;
    private boolean resultsOnly;
    private double fullPanX, fullPanY, fullZoom;
    private double panX;
    private double panY;
    private double zoom = 1;
    private boolean positioned;
    private boolean rowsReady;
    private boolean searchReady = true;
    private long patternSignature;
    @Nullable
    private NBTTagCompound pendingView;
    private boolean projectionDirty = true;
    private MapPoint workspace;
    private boolean centeringWorkspace;
    private Node focus;
    private double startX;
    private double startY;
    private double startZoom, targetZoom;
    private long focusStart;
    private RowDecoder rowDecoder;
    private List<NBTTagCompound> preloading;
    private int preloadIndex;
    private double requestedZoom = Double.NaN;
    private double zoomAnchorX, zoomAnchorY;
    private long zoomFrame;

    private static void dependency(Node source, Node row, int delta) {
        var target = row.group.symbol;
        if (source == target) return;
        var inputs = row.draft() ? row.group.draftInputs : row.group.liveInputs;
        if (inputs.addTo(source, delta) + delta == 0) inputs.removeInt(source);
        if (source.adjacent.addTo(target, delta) + delta == 0) source.adjacent.removeInt(target);
        if (target.adjacent.addTo(source, delta) + delta == 0) target.adjacent.removeInt(source);
    }

    private static String displayNames(Iterable<AEKey> keys) {
        var names = new StringJoiner(", ");
        for (var key : keys) names.add(key.getDisplayName().getUnformattedText());
        return names.toString();
    }

    private static boolean anyMatch(Predicate<AEKey> test, Object2BooleanOpenHashMap<AEKey> hits, Iterable<AEKey> keys) {
        for (var key : keys) if (hits.computeIfAbsent(key, test)) return true;
        return false;
    }

    private static double chartScale(double zoom) {
        return zoom <= 1 ? Math.pow(zoom, .66) : 1 + .70 * Math.log(zoom);
    }

    // Existing camera saves express pan in units of the item scale.
    private static double markerScale(double zoom) {
        return zoom <= 1 ? chartScale(zoom) : 1 + .60 * Math.log(zoom);
    }

    static boolean intersectsViewport(float left, float top, float right, float bottom, int width, int height) {
        return right > 0 && left < width && bottom > 0 && top < height;
    }

    static float ambientOpacity(double distanceSquared, double reach) {
        return (float) (.30 + .42 / (1 + distanceSquared / (reach * reach)));
    }

    void deferSearch() {
        searchReady = false;
    }

    boolean searchReady() {
        return searchReady;
    }

    int acceptSearch(List<NBTTagCompound> updates, int offset, long deadline) {
        while (offset < updates.size() && System.nanoTime() < deadline) {
            var row = updates.get(offset++);
            var node = rowNodes.get(row);
            if (node == null) continue;
            var data = decode(row);
            if (data == null) continue;
            decoded.put(row, data);
            node.searchInputs = data.searchInputs;
            node.searchOutputs = data.searchOutputs;
            node.providers = data.providers;
        }
        if (offset == updates.size()) rowDecoder = null;
        return offset;
    }

    void finishSearch() {
        if (searchReady) return;
        boolean wasCompact = compact();
        searchReady = true;
        switchCamera(wasCompact);
        applyFilter();
        projectionDirty = true;
        stepMatch(1);
    }

    Node current(Node node) {
        return byId.get(node.id);
    }

    void bind(UUID ref, AEItemKey definition) {
        knownReferences.put(definition, ref);
        for (int kind = LIVE; kind <= DRAFT; kind++) {
            var id = new NodeId(ref, kind, 0);
            var first = byId.get(id);
            if (first != null) first.fullDefinition = definition;
            var others = duplicates.get(id);
            if (others != null) for (var other : others) other.fullDefinition = definition;
        }
    }

    public @Nullable Node find(AEItemKey definition, boolean draft) {
        if (definition == null) return null;
        var node = findDefinition(definition, draft);
        if (node != null) return node;
        var ref = knownReferences.computeIfAbsent(definition, (AEItemKey key) -> StarmapWire.reference(key.toTag()));
        node = findDefinition(ref, draft);
        if (node != null) node.fullDefinition = definition;
        return node;
    }

    private @Nullable Node findDefinition(Object definition, boolean draft) {
        int kind = draft ? DRAFT : LIVE;
        var node = byId.get(new NodeId(definition, kind, 0));
        if (node != null) return node;
        var others = duplicates.get(new NodeId(definition, kind, 0));
        return others == null ? null : others.first();
    }

    public @Nullable Node findMaterial(AEKey item) {
        return byId.get(new NodeId(item, MATERIAL, 0));
    }

    private Prepared decode(NBTTagCompound row) {
        if (rowDecoder == null) rowDecoder = new RowDecoder();
        return rowDecoder.decode(row);
    }

    void preload(List<NBTTagCompound> incoming, long deadline) {
        if (preloading != incoming) {
            preloading = incoming;
            preloadIndex = 0;
            prefetched.clear();
        }
        while (preloadIndex < incoming.size() && System.nanoTime() < deadline) {
            var row = incoming.get(preloadIndex++);
            if (row.hasKey("definition")) prefetched.put(row, decode(row));
        }
    }

    private Prepared takePrepared(NBTTagCompound row) {
        var ready = prefetched.remove(row);
        return ready == null ? decode(row) : ready;
    }

    private void finishPreload() {
        preloading = null;
        prefetched.clear();
    }

    boolean loadRows(List<NBTTagCompound> rows, long deadline) {
        return finishLoad(load(rows, null, deadline));
    }

    boolean applyChange(StarmapSessionRows.Change change, long deadline) {
        return finishLoad(load(change.added(), change.removed(), deadline));
    }

    private boolean finishLoad(boolean complete) {
        if (complete) {
            rowDecoder = null;
            rowsReady = true;
            if (pendingView != null) {
                var view = pendingView;
                pendingView = null;
                restoreView(view);
            }
        }
        return complete;
    }

    private boolean load(List<NBTTagCompound> rows, @Nullable List<NBTTagCompound> removed, long deadline) {
        if (loading != rows) {
            loading = rows;
            decodeIndex = 0;
            sequentialRows = rows instanceof RandomAccess ? null : rows.iterator();
            newlyDecoded = 0;
            if (removed != null && !removed.isEmpty()) {
                var retiring = new Reference2ObjectOpenHashMap<NBTTagCompound, Prepared>();
                ListIteration.forEach(removed, old -> retiring.put(old.getCompoundTag("definition"), decoded.remove(old)));
                ListIteration.forEach(rows, row -> {
                    if (!row.getBoolean("inactive")) return;
                    var cached = retiring.get(row.getCompoundTag("definition"));
                    if (cached != null) decoded.put(row, cached);
                });
            }
        }
        int rowCount = rows.size();
        while (decodeIndex < rowCount) {
            var row = sequentialRows == null ? rows.get(decodeIndex) : sequentialRows.next();
            decodeIndex++;
            if (!decoded.containsKey(row)) {
                decoded.put(row, takePrepared(row));
                newlyDecoded++;
            }
            if (System.nanoTime() >= deadline) return false;
        }
        sequentialRows = null;
        if (preloading != null && prefetched.isEmpty()) finishPreload();
        if (future != null) {
            if (!future.isDone()) return false;
            var candidate = future.join();
            future = null;
            if (building == rows) {
                installTopology(candidate);
                building = null;
                loading = null;
                return true;
            }
            building = null;
        }
        if (System.nanoTime() >= deadline) return false;
        // A callback that mutated an item key may have broken equality with its group's canonical key.
        // Check before copying or unlinking anything, while the original wire rows are still available.
        if (removed == null ? CollectionLoops.anyMatch(rowNodes.values(), this::brokenLinks)
            : CollectionLoops.anyMatch(removed, row -> brokenLinks(rowNodes.get(row)))) {
            rebuildTopology(rows, removed);
            loading = null;
            return true;
        }
        if (deadline != Long.MAX_VALUE && Math.max(rowNodes.size(), rows.size()) >= ASYNC_MIN_ROWS
            && needsWorker(rows, removed)) {
            var candidate = new StarmapChart();
            if (removed == null) decoded.keySet().retainAll(new ReferenceOpenHashSet<>(rows));
            ListIteration.forEach(rows, row -> candidate.decoded.put(row, decoded.get(row)));
            building = rows;
            future = CompletableFuture.supplyAsync(() -> {
                if (!rowNodes.isEmpty()) copyTopologyTo(candidate);
                if (removed == null) candidate.updateRows(rows);
                else candidate.changeRows(removed, rows, false);
                return candidate;
            }, LAYOUT_WORKER);
            return false;
        }
        if (removed == null) {
            updateRows(rows);
        } else {
            changeRows(removed, rows, false);
        }
        loading = null;
        return true;
    }

    private boolean brokenLinks(@Nullable Node node) {
        if (node == null) return false;
        if (links.get(node.item) != node.group || !node.group.rows.contains(node)) return true;
        if (node.inactive()) return false;
        if (!node.group.producers.contains(node)) return true;
        for (var input : node.inputs) {
            var group = links.get(input);
            if (group == null || !group.consumers.contains(node)) return true;
        }
        return false;
    }

    private void rebuildTopology(List<NBTTagCompound> rows, @Nullable List<NBTTagCompound> removed) {
        var snapshot = rows;
        if (removed != null) {
            var oldRows = new Reference2ObjectOpenHashMap<Node, NBTTagCompound>(rowNodes.size());
            var retiring = new ReferenceOpenHashSet<>(removed);
            for (var it = Reference2ObjectMaps.fastIterator(rowNodes); it.hasNext(); ) {
                var entry = it.next();
                if (!retiring.contains(entry.getKey())) oldRows.put(entry.getValue(), entry.getKey());
            }
            // Recreate duplicate definitions in display order, independent of the row map's hash order.
            snapshot = new ObjectArrayList<>(oldRows.size() + rows.size());
            for (var node : nodes) {
                var row = oldRows.get(node);
                if (row != null) snapshot.add(row);
            }
            snapshot.addAll(rows);
        }
        var candidate = new StarmapChart();
        candidate.setRows(snapshot);
        for (var it = Object2ObjectMaps.fastIterator(knownReferences); it.hasNext(); ) {
            var entry = it.next();
            candidate.bind(entry.getValue(), entry.getKey());
        }
        finishPreload();
        decoded.clear();
        decoded.putAll(candidate.decoded);
        inputHits.clear();
        outputHits.clear();
        installTopology(candidate);
    }

    private void installTopology(StarmapChart candidate) {
        System.arraycopy(candidate.counts, 0, counts, 0, counts.length);
        patternSignature = candidate.patternSignature;
        nodes = candidate.nodes;
        symbols = candidate.symbols;
        byId = candidate.byId;
        duplicates = candidate.duplicates;
        rowNodes = candidate.rowNodes;
        links = candidate.links;
        layout = candidate.layout;
        if (focus != null) focus = byId.get(focus.id);
        if (!selection.isEmpty()) selection.retainAll(candidate.activeRows());
        applyFilter();
        projectionDirty = true;
        fitOnFirstOpen();
        updateProjection();
    }

    private boolean needsWorker(List<NBTTagCompound> rows, @Nullable List<NBTTagCompound> removed) {
        long threshold = Math.clamp((rowNodes.size() + 3L) / 4, BULK_ROWS + 1, 512);
        int rowCount = rows.size();
        if (removed == null) return newlyDecoded + Math.abs((long) rowCount - rowNodes.size()) >= threshold;
        int removedCount = removed.size();
        long work = (long) removedCount + rowCount;
        if (work >= threshold) return true;
        var oldIterator = removed instanceof RandomAccess ? null : removed.iterator();
        for (int i = 0; i < removedCount && work < threshold; i++) {
            var node = rowNodes.get(oldIterator == null ? removed.get(i) : oldIterator.next());
            if (node != null && !node.inactive()) work += node.inputs.size();
        }
        var it = rows instanceof RandomAccess ? null : rows.iterator();
        for (int i = 0; i < rowCount && work < threshold; i++) {
            var data = decoded.get(it == null ? rows.get(i) : it.next());
            if (data == null) continue;
            work += data.inputs.size();
            if (work >= threshold) return true;
            var output = links.get(data.output.what());
            Node anchor = output == null ? null : output.symbol;
            for (var key : data.inputs) {
                var input = links.get(key);
                if (input == null) continue;
                if (anchor != null && StarmapLayout.remoteLink(anchor, input.symbol, symbols.size())) return true;
                if (anchor == null) anchor = input.symbol;
            }
        }
        return work >= threshold;
    }

    /**
     * The displayed graph remains interactive while a large batch is applied to a private working copy.
     * Camera, search, hover and Minecraft rendering state belong exclusively to the display thread.
     */
    private void copyTopologyTo(StarmapChart copy) {
        var copies = new Reference2ObjectOpenHashMap<Node, Node>(nodes.size());
        for (var node : nodes) {
            var other = new Node(node.id, node.item, node.amount);
            other.fullDefinition = node.fullDefinition;
            other.rowId = node.rowId;
            other.layoutId = node.layoutId;
            other.group = copy.group(node.item);
            other.group.rows.add(other);
            other.inputs = node.inputs;
            other.providers = node.providers;
            other.searchInputs = node.searchInputs;
            other.searchOutputs = node.searchOutputs;
            other.layoutName = node.layoutName;
            copies.put(node, other);
            copy.nodes.add(other);
            copy.byId.put(other.id, other);
        }
        for (var it = Object2ObjectMaps.fastIterator(duplicates); it.hasNext(); ) {
            var entry = it.next();
            var copied = new ReferenceLinkedOpenHashSet<Node>();
            for (var node : entry.getValue()) copied.add(copies.get(node));
            copy.duplicates.put(entry.getKey(), copied);
        }
        for (var it = Reference2ObjectMaps.fastIterator(rowNodes); it.hasNext(); ) {
            var entry = it.next();
            copy.rowNodes.put(entry.getKey(), copies.get(entry.getValue()));
        }
        for (var it = Object2ObjectMaps.fastIterator(links); it.hasNext(); ) {
            var entry = it.next();
            var original = entry.getValue();
            var other = copy.group(entry.getKey());
            other.symbol.x = original.symbol.x;
            other.symbol.y = original.symbol.y;
            other.symbol.rowId = original.symbol.rowId;
            other.symbol.layoutId = original.symbol.layoutId;
            copy.symbols.add(other.symbol);
            other.draftConsumers = original.draftConsumers;
            other.material = copies.get(original.material);
            for (var p : original.producers) other.producers.add(copies.get(p));
            for (var c : original.consumers) other.consumers.add(copies.get(c));
            for (var c : other.consumers) dependency(other.symbol, c, 1);
        }
        System.arraycopy(counts, 0, copy.counts, 0, counts.length);
        copy.patternSignature = patternSignature;
        copy.layout.remember(copy.symbols);
    }

    void cancelLoading() {
        finishPreload();
        rowDecoder = null;
        if (future != null) future.cancel(false);
        future = null;
        loading = null;
        sequentialRows = null;
        building = null;
    }

    public void setRows(List<NBTTagCompound> rows) {
        loadRows(rows, Long.MAX_VALUE);
    }

    private void updateRows(List<NBTTagCompound> rows) {
        var retained = new ReferenceOpenHashSet<>(rows);
        var removedRows = new ObjectArrayList<NBTTagCompound>();
        for (var old : rowNodes.keySet()) if (!retained.contains(old)) removedRows.add(old);
        decoded.keySet().retainAll(retained);
        changeRows(removedRows, rows, rows.size() <= 16);
    }

    private void changeRows(List<NBTTagCompound> removedRows, List<NBTTagCompound> addedRows, boolean smallSnapshot) {
        var dirty = new ObjectLinkedOpenHashSet<AEKey>();
        var removed = new ObjectArrayList<Node>();
        var added = new ObjectArrayList<Node>();
        ListIteration.forEach(removedRows, row -> {
            var node = rowNodes.remove(row);
            if (node == null) return;
            node.group.rows.remove(node);
            if (node.group.preferred == node) node.group.preferred = null;
            dirty.add(node.group.symbol.item);
            if (!node.inactive()) {
                node.group.producers.remove(node);
                for (var input : node.inputs) {
                    var group = links.get(input);
                    dependency(group.symbol, node, -1);
                    group.consumers.remove(node);
                    if (node.draft()) group.draftConsumers--;
                    dirty.add(input);
                }
            }
            if (node.id.occurrence > 0) {
                var first = new NodeId(node.id.key, node.id.kind, 0);
                var others = duplicates.get(first);
                others.remove(node);
                if (others.isEmpty()) duplicates.remove(first);
            }
            removed.add(node);
            byId.remove(node.id);
        });
        ListIteration.forEach(addedRows, row -> {
            if (rowNodes.containsKey(row)) return;
            var data = decoded.get(row);
            if (data == null) return;
            int kind = row.getBoolean("inactive") ? INACTIVE : data.draft ? DRAFT : LIVE;
            int index = 0;
            var id = new NodeId(data.definition, kind, index);
            while (byId.containsKey(id)) id = new NodeId(data.definition, kind, ++index);
            var node = new Node(id, data.output.what(), data.output.amount());
            node.providers = data.providers;
            node.rowId = row.getInteger("id");
            node.layoutId = row.getInteger("layoutId");
            node.layoutName = data.order.toString();
            node.inputs = data.inputs;
            node.searchInputs = data.searchInputs;
            node.searchOutputs = data.searchOutputs;
            if (index > 0)
                duplicates.computeIfAbsent(new NodeId(data.definition, kind, 0), ignored -> new ReferenceLinkedOpenHashSet<>()).add(node);
            byId.put(id, node);
            rowNodes.put(row, node);
            added.add(node);
            node.group = group(node.item);
            node.group.rows.add(node);
            dirty.add(node.item);
            if (node.inactive()) return;
            node.group.producers.add(node);
            for (var input : node.inputs) {
                var group = group(input);
                dependency(group.symbol, node, 1);
                group.consumers.add(node);
                if (node.draft()) group.draftConsumers++;
                dirty.add(input);
            }
        });
        if (added.isEmpty() && removed.isEmpty()) return;
        var newSymbols = new ObjectArrayList<Node>();
        var oldSymbols = new ObjectArrayList<Node>();
        for (var key : dirty) {
            var group = links.get(key);
            boolean needsMaterial = group.producers.isEmpty() && !group.consumers.isEmpty();
            if (needsMaterial && group.material == null) {
                var material = new Node(new NodeId(key, MATERIAL, 0), key, 0);
                material.group = group;
                material.layoutName = group.symbol.layoutName;
                group.rows.add(material);
                group.material = material;
                byId.put(material.id, material);
                added.add(material);
            } else if (!needsMaterial && group.material != null) {
                removed.add(group.material);
                group.rows.remove(group.material);
                byId.remove(group.material.id);
                group.material = null;
            }
            if (!group.producers.isEmpty()) {
                var anchor = group.producers.first();
                group.symbol.rowId = anchor.rowId;
                group.symbol.layoutId = anchor.layoutId;
            }
            if (group.rows.isEmpty()) {
                links.remove(key);
                if (symbols.remove(group.symbol)) oldSymbols.add(group.symbol);
                onScreen.remove(group.symbol);
            } else if (symbols.add(group.symbol)) {
                newSymbols.add(group.symbol);
            }
        }
        Object[] additions = added.elements();
        Object[] removals = removed.elements();
        int removedCount = removed.size();
        int addedCount = added.size();
        boolean matchesRemoved = false;
        for (int i = 0; i < removedCount; i++) {
            var node = (Node) removals[i];
            nodes.remove(node);
            matchesRemoved |= node.matched;
        }
        // Compact once against the retained nodes instead of shifting the result list for every deleted row.
        if (matchesRemoved) {
            Object[] results = matches.elements();
            int kept = 0;
            for (int i = 0, size = matches.size(); i < size; i++) {
                if (nodes.contains(results[i])) results[kept++] = results[i];
            }
            matches.size(kept);
        }
        for (int i = 0; i < addedCount; i++) nodes.add((Node) additions[i]);
        if (focus != null) focus = byId.get(focus.id);
        boolean repacked = (!newSymbols.isEmpty() || !oldSymbols.isEmpty())
            && layout.arrangeChanges(symbols, newSymbols, oldSymbols, smallSnapshot && symbols.size() <= 32);
        var remote = new ReferenceLinkedOpenHashSet<Node>();
        ListIteration.forEach(addedRows, row -> {
            var node = rowNodes.get(row);
            if (node == null || node.inactive()) return;
            for (var key : node.inputs) {
                var source = links.get(key);
                if (source != null && StarmapLayout.remoteLink(node.group.symbol, source.symbol, symbols.size())) {
                    remote.add(node.group.symbol);
                    break;
                }
            }
        });
        repacked |= layout.repairRemoteLinks(remote);
        for (int i = 0; i < removedCount; i++) {
            var node = (Node) removals[i];
            count(node, -1);
            if (compact() && node.visible) compactNeedsRefresh = true;
        }
        for (int i = 0; i < addedCount; i++) {
            var node = (Node) additions[i];
            count(node, 1);
            updateVisibility(node);
            match(node);
            if (compact()) {
                compactNeedsRefresh |= node.matched || !node.inactive() && contextInputs.contains(node.item);
                node.visible = false;
            }
        }
        if (!compact()) for (var key : dirty) {
            var group = links.get(key);
            if (group != null) {
                updateMaterial(group);
                group.refresh();
            }
        }
        for (int i = 0; i < removedCount; i++) {
            var old = (Node) removals[i];
            if (!old.material() && !old.inactive() && selection.contains(old.rowId)) {
                var replacement = byId.get(old.id);
                if (replacement == null || replacement.rowId != old.rowId) selection.remove(old.rowId);
            }
        }
        if (compactNeedsRefresh) applyFilter();
        else validateSelection();
        projectionDirty |= repacked || !positioned;
        fitOnFirstOpen();
        if (projectionDirty || focus != null) updateProjection();
        else {
            project(newSymbols);
            project(layout.resized);
        }
        layout.resized.clear();

    }

    private Links group(AEKey key) {
        return links.computeIfAbsent(key, Links::new);
    }

    public void setViewport(int width, int height) {
        if (this.width == width && this.height == height) return;
        this.width = width;
        this.height = height;
        projectionDirty = true;
        fitOnFirstOpen();
        updateProjection();
    }

    private void fitOnFirstOpen() {
        if (positioned || width <= 0 || height <= 0 || nodes.isEmpty()) return;
        double minX = Double.POSITIVE_INFINITY, maxX = Double.NEGATIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
        for (var n : symbols) {
            if (!n.visible) continue;
            minX = Math.min(minX, n.x);
            minY = Math.min(minY, n.y);
            maxX = Math.max(maxX, n.x);
            maxY = Math.max(maxY, n.y);
        }
        if (!Double.isFinite(minX)) return;
        double stride = Math.min(1, Math.min((width - 180) / (maxX - minX + 140),
            (height - 208) / (maxY - minY + 116)));
        zoom = Math.clamp(Math.pow(Math.max(.001, stride), 1 / .66), MIN_ZOOM, MAX_ZOOM);
        panX = -(minX + maxX) / 2 * chartScale(zoom);
        panY = -(minY + maxY) / 2 * chartScale(zoom);
        positioned = true;
    }

    public void setFilter(int value) {
        int next = Math.clamp(value, 0, 2);
        if (next == filter) return;
        filter = next;
        applyFilter();
    }

    public int filter() {
        return filter;
    }

    public int count(int view) {
        return counts[Math.clamp(view, 0, 2)];
    }

    public void setSearch(String inputs, String outputs) {
        setSearch(inputs, outputs, "");
    }

    public void setSearch(String inputs, String outputs, String providers) {
        String in = inputs.trim().toLowerCase(Locale.ROOT), out = outputs.trim().toLowerCase(Locale.ROOT);
        String provider = providers.trim().toLowerCase(Locale.ROOT);
        if (inputSearch.equals(in) && outputSearch.equals(out) && providerSearch.equals(provider)) return;
        boolean wasCompact = compact();
        if (!in.equals(inputSearch)) inputHits.clear();
        if (!out.equals(outputSearch)) outputHits.clear();
        inputMatcher.setSearchString(in);
        outputMatcher.setSearchString(out);
        inputSearch = in;
        outputSearch = out;
        providerSearch = provider;
        switchCamera(wasCompact);
        if (focus != null && focus.id.equals(currentMatch)) focus = null;
        currentMatch = null;
        applyFilter();
        projectionDirty = true;
        stepMatch(1);
    }

    private void applyFilter() {
        for (var node : nodes) updateVisibility(node);
        for (var it = Object2ObjectMaps.fastIterator(links); it.hasNext(); ) updateMaterial(it.next().getValue());
        updateMatches();
    }

    private void count(Node node, int delta) {
        if (!node.material()) {
            long hash = Hashing.murmur3_128().hashUnencodedChars(node.layoutName + "#" + node.id.kind()).asLong();
            patternSignature += delta * hash;
        }
        if (!node.material() && !node.inactive()) {
            counts[0] += delta;
            counts[node.draft() ? 1 : 2] += delta;
        }
    }

    private void updateVisibility(Node node) {
        node.visible = !node.material() && (filter == 0 || !node.inactive() && filter == (node.draft() ? 1 : 2));
    }

    private void updateMaterial(Links group) {
        if (group.material == null) return;
        group.material.visible = filter == 0 || (filter == 1 ? group.draftConsumers > 0 : group.consumers.size() > group.draftConsumers);
    }

    private void match(Node node) {
        node.matched = searchReady && searching() && node.visible && !node.material() && !node.inactive()
            && (providerSearch.isEmpty() || matchesProvider(node))
            && (inputSearch.isEmpty() || anyMatch(testInput, inputHits, node.searchInputs))
            && (outputSearch.isEmpty() || anyMatch(testOutput, outputHits, node.searchOutputs));
        if (node.matched) matches.add(node);
    }

    private boolean matchesProvider(Node node) {
        Object[] names = node.providers.elements();
        for (int i = 0, size = node.providers.size(); i < size; i++) {
            if (((String) names[i]).contains(providerSearch)) return true;
        }
        return false;
    }

    private void updateMatches() {
        matches.clear();
        for (var node : nodes) match(node);
        compactNeedsRefresh = false;
        contextInputs.clear();
        if (compact()) compactMatches();
        else {
            compactNodes.clear();
            filteredEdges.clear();
            for (var symbol : symbols) symbol.group.refresh();
        }
        validateSelection();
    }

    boolean resultsOnly() {
        return resultsOnly;
    }

    boolean searching() {
        return !inputSearch.isEmpty() || !outputSearch.isEmpty() || !providerSearch.isEmpty();
    }

    private boolean compact() {
        return searchReady && resultsOnly && searching();
    }

    void toggleSearchMode() {
        boolean wasCompact = compact();
        resultsOnly = !resultsOnly;
        switchCamera(wasCompact);
        applyFilter();
        projectionDirty = true;
        if (hasMatches()) jumpToMatch(Math.max(0, currentMatchIndex()));
    }

    private void switchCamera(boolean wasCompact) {
        if (wasCompact == compact()) return;
        focus = null;
        requestedZoom = Double.NaN;
        if (wasCompact) {
            panX = fullPanX;
            panY = fullPanY;
            zoom = fullZoom;
        } else {
            fullPanX = panX;
            fullPanY = panY;
            fullZoom = zoom;
        }
        projectionDirty = true;
    }

    private void compactMatches() {
        var rows = new ReferenceOpenHashSet<>(matches);
        var visible = new ReferenceLinkedOpenHashSet<Node>();
        var edges = new ObjectLinkedOpenHashSet<Edge>();
        Object[] results = matches.elements();
        for (int i = 0, size = matches.size(); i < size; i++) {
            var result = (Node) results[i];
            var target = result.group.symbol;
            visible.add(target);
            for (var key : result.inputs) {
                var source = links.get(key);
                if (!inputSearch.isEmpty()) {
                    if (!inputHits.computeIfAbsent(key, testInput)) continue;
                    if (contextInputs.add(key)) {
                        if (source.material != null && source.material.visible) rows.add(source.material);
                        for (var producer : source.producers) if (producer.visible) rows.add(producer);
                    }
                }
                if (source.symbol != target) edges.add(new Edge(source.symbol, target));
            }
        }
        for (var node : nodes) node.visible = rows.contains(node);
        for (var symbol : symbols) {
            symbol.group.refresh();
            if (symbol.visible) visible.add(symbol);
        }
        filteredEdges.clear();
        for (var edge : edges) if (edge.producer.visible) filteredEdges.add(edge);
        compactNodes.clear();
        compactNodes.addAll(visible);
        projectionDirty = true;
        if (visible.size() <= 64) {
            var copies = new Reference2ObjectOpenHashMap<Node, Node>();
            for (var node : visible) {
                var copy = new Node(node.id, node.item, node.amount);
                copy.layoutName = node.layoutName;
                copies.put(node, copy);
            }
            Object[] edgeData = filteredEdges.elements();
            for (int i = 0, size = filteredEdges.size(); i < size; i++) {
                var edge = (Edge) edgeData[i];
                var a = copies.get(edge.producer);
                var b = copies.get(edge.consumer);
                if (a != b) {
                    a.adjacent.addTo(b, 1);
                    b.adjacent.addTo(a, 1);
                }
            }
            new StarmapLayout().arrange(copies.values());
            for (var it = Reference2ObjectMaps.fastIterator(copies); it.hasNext(); ) {
                var entry = it.next();
                entry.getKey().compactX = entry.getValue().x;
                entry.getKey().compactY = entry.getValue().y;
                entry.getKey().compactClearance = entry.getValue().clearance;
            }
            return;
        }
        // Bound the cost of broad queries while preserving the relative order of nearby nodes.
        var ordered = new ObjectArrayList<>(visible);
        ordered.sort(Comparator.comparingDouble((Node n) -> n.y).thenComparingDouble(n -> n.x));
        int count = ordered.size();
        int columns = (int) Math.ceil(Math.sqrt(count * 1.4));
        Object[] orderedNodes = ordered.elements();
        var byX = Comparator.comparingDouble((Object n) -> ((Node) n).x);
        for (int i = 0; i < count; i += columns) {
            int end = Math.min(i + columns, count);
            Arrays.sort(orderedNodes, i, end, byX);
            int row = i / columns;
            double y = (row - ((double) (count - 1) / columns) * .5) * 68;
            for (int j = i; j < end; j++) {
                var node = (Node) orderedNodes[j];
                node.compactClearance = 67;
                node.compactX = (j - i - (end - i - 1) * .5 + (row % 2) * .35) * 67;
                node.compactY = y;
            }
        }
    }

    private IntLinkedOpenHashSet activeRows() {
        var ids = new IntLinkedOpenHashSet();
        for (var n : nodes) if (!n.material() && !n.inactive()) ids.add(n.rowId);
        return ids;
    }

    void toggleSelected(Node n) {
        boolean deselect = true;
        for (var row : n.group.rows) {
            if (row.visible && !row.inactive() && !row.material() && !selection.contains(row.rowId)) {
                deselect = false;
                break;
            }
        }
        for (var row : n.group.rows) {
            if (!row.visible || row.inactive() || row.material()) continue;
            if (deselect) selection.remove(row.rowId);
            else selection.add(row.rowId);
        }
    }

    private boolean hasSelection(Links group) {
        if (!selection.isEmpty()) for (var row : group.rows)
            if (row.visible && !row.material() && !row.inactive() && selection.contains(row.rowId)) return true;
        return false;
    }

    void prefer(Node row) {
        row.group.preferred = row;
        if (row.visible) row.group.face = row;
    }

    void selectVisible() {
        if (searching()) {
            selection.clear();
            Object[] results = matches.elements();
            for (int i = 0, size = matches.size(); i < size; i++) selection.add(((Node) results[i]).rowId);
            return;
        }
        for (var n : nodes) if (n.visible && !n.material() && !n.inactive()) selection.add(n.rowId);
    }

    void resetInteraction() {
        focus = null;
        requestedZoom = Double.NaN;
        clearWorkspace();
        clearSelection();
        setSearch("", "", "");
        resultsOnly = false;
        pendingView = null;
    }

    void clearSelection() {
        selection.clear();
    }

    int selectionSize() {
        return selection.size();
    }

    int[] selectedIds() {
        return selection.toIntArray();
    }

    boolean selectionMatches(int[] ids) {
        if (selection.size() != ids.length) return false;
        for (int id : ids) if (!selection.contains(id)) return false;
        return true;
    }

    int selectedPatternCount() {
        var definitions = new ObjectOpenHashSet<NodeId>();
        for (var node : nodes) {
            if (node.material() || node.inactive() || !selection.contains(node.rowId)) continue;
            definitions.add(node.id.occurrence == 0 ? node.id : new NodeId(node.id.key, node.id.kind, 0));
        }
        return definitions.size();
    }

    private void validateSelection() {
        if (focus != null && !focus.visible) focus = null;
        var current = byId.get(currentMatch);
        if (current == null || !current.matched) currentMatch = null;
    }

    boolean hasMatches() {
        return !matches.isEmpty();
    }

    int matchCount() {
        return matches.size();
    }

    Node matchAt(int index) {
        return matches.get(index);
    }

    int currentMatchIndex() {
        return currentMatch == null ? -1 : matches.indexOf(byId.get(currentMatch));
    }

    boolean isCurrentMatch(Node node) {
        return node.id.equals(currentMatch);
    }

    @Nullable Node stepMatch(int direction) {
        if (matches.isEmpty()) return null;
        int index = currentMatchIndex();
        if (index < 0) index = direction > 0 ? 0 : matches.size() - 1;
        else index = Math.floorMod(index + direction, matches.size());
        return jumpToMatch(index);
    }

    @Nullable Node jumpToMatch(int index) {
        if (index < 0 || index >= matches.size()) return null;
        var node = matches.get(index);
        prefer(node);
        currentMatch = node.id;
        center(node);
        targetZoom = startZoom;
        return node;
    }

    public NBTTagCompound saveView() {
        return saveView(false);
    }

    NBTTagCompound currentView() {
        return saveView(true);
    }

    private NBTTagCompound saveView(boolean currentCamera) {
        if (pendingView != null) return pendingView.copy();
        var view = new NBTTagCompound();
        view.setInteger("filter", filter);
        view.setLong("graph", patternSignature);
        view.setLong("layout", layout.signature());
        view.setInteger("patterns", rowNodes.size());
        if (positioned) {
            boolean fullCamera = compact() && !currentCamera;
            double z = fullCamera ? fullZoom : zoom;
            double toSavedScale = markerScale(z) / chartScale(z);
            view.setDouble("x", (fullCamera ? fullPanX : panX) * toSavedScale);
            view.setDouble("y", (fullCamera ? fullPanY : panY) * toSavedScale);
            view.setDouble("z", z);
        }
        return view;
    }

    public void restoreView(NBTTagCompound view) {
        setFilter(view.getInteger("filter"));
        if (!rowsReady) {
            pendingView = view.copy();
            return;
        }
        if (!view.hasKey("graph") || view.getLong("graph") != patternSignature
            || !view.hasKey("layout") || view.getLong("layout") != layout.signature()
            || view.getInteger("patterns") != rowNodes.size()) {
            focus = null;
            centeringWorkspace = false;
            requestedZoom = Double.NaN;
            positioned = false;
            fitOnFirstOpen();
            projectionDirty = true;
            updateProjection();
            return;
        }
        if (!view.hasKey("z")) return;
        double z = view.getDouble("z"), x = view.getDouble("x"), y = view.getDouble("y");
        if (!Double.isFinite(z) || !Double.isFinite(x) || !Double.isFinite(y) || z <= 0) return;
        positioned = true;
        focus = null;
        centeringWorkspace = false;
        zoom = Math.clamp(z, MIN_ZOOM, MAX_ZOOM);
        double fromSavedScale = chartScale(zoom) / markerScale(zoom);
        panX = x * fromSavedScale;
        panY = y * fromSavedScale;
        projectionDirty = true;
        updateProjection();
    }

    private double lens(double radius) {
        double r = radius / Math.max(1, Math.min(width * .42, height * .52));
        return .82 + .47 / (1 + r * r);
    }

    private double inverseLens(double x, double y) {
        double distance = Math.hypot(x, y);
        if (distance == 0) return 1 / 1.29;
        double lo = 0, hi = distance / .82;
        for (int i = 0; i < 28; i++) {
            double mid = (lo + hi) / 2;
            if (mid * lens(mid) < distance) lo = mid;
            else hi = mid;
        }
        return (lo + hi) / (2 * distance);
    }

    public void queueZoom(double x, double y, int delta) {
        if (delta == 0) return;
        long now = System.nanoTime();
        animateZoom(now);
        if (Double.isNaN(requestedZoom)) requestedZoom = zoom;
        // Cleanroom can deliver a single detent as 1, while LWJGL 2 typically delivers 120.
        double steps = Integer.signum(delta) * Math.max(1, Math.abs(delta) / 120d);
        requestedZoom = Math.clamp(requestedZoom * Math.pow(1.20, steps), MIN_ZOOM, MAX_ZOOM);
        zoomAnchorX = x;
        zoomAnchorY = y;
        zoomFrame = now;
    }

    void animateZoom(long now) {
        if (Double.isNaN(requestedZoom)) return;
        double t = 1 - Math.exp(-(now - zoomFrame) / 65_000_000d);
        zoomFrame = now;
        double next = zoom + (requestedZoom - zoom) * t;
        if (Math.abs(next - requestedZoom) < .0001) {
            next = requestedZoom;
            requestedZoom = Double.NaN;
        }
        applyZoom(zoomAnchorX, zoomAnchorY, next);
    }

    private void applyZoom(double x, double y, double next) {
        focus = null;
        centeringWorkspace = false;
        double relativeX = x - width / 2d, relativeY = y - height / 2d;
        double k = inverseLens(relativeX, relativeY), ratio = chartScale(next) / chartScale(zoom);
        panX = relativeX * k + (panX - relativeX * k) * ratio;
        panY = relativeY * k + (panY - relativeY * k) * ratio;
        zoom = next;
        projectionDirty = true;
        updateProjection();
    }

    public void zoom(double x, double y, int wheelDelta) {
        if (wheelDelta == 0) return;
        applyZoom(x, y, Math.clamp(zoom * (wheelDelta > 0 ? 1.20 : 1 / 1.20), MIN_ZOOM, MAX_ZOOM));
    }

    public void pan(double fromX, double fromY, double toX, double toY) {
        focus = null;
        centeringWorkspace = false;
        fromX -= width / 2d;
        fromY -= height / 2d;
        toX -= width / 2d;
        toY -= height / 2d;
        double a = inverseLens(fromX, fromY), b = inverseLens(toX, toY);
        panX += toX * b - fromX * a;
        panY += toY * b - fromY * a;
        projectionDirty = true;
        updateProjection();
    }

    MapPoint pointAt(double x, double y) {
        updateProjection();
        double dx = x - width / 2d, dy = y - height / 2d;
        double inverse = inverseLens(dx, dy), scale = chartScale(zoom);
        return new MapPoint((dx * inverse - panX) / scale, (dy * inverse - panY) / scale);
    }

    MapPoint importPoint() {
        return layout.freePointNear(pointAt(width / 2d, height / 2d));
    }

    void openWorkspace(MapPoint point) {
        workspace = point;
        focus = null;
        centeringWorkspace = true;
        positioned = true;
        startFocus();
    }

    @Nullable MapPoint workspacePoint() {
        return workspace;
    }

    void clearWorkspace() {
        workspace = null;
        centeringWorkspace = false;
    }

    public void center(@Nullable Node node) {
        if (node == null || !node.visible) return;
        var current = byId.get(node.id);
        if (current == null) return;
        focus = current;
        centeringWorkspace = false;
        startFocus();
    }

    private void startFocus() {
        requestedZoom = Double.NaN;
        startX = panX;
        startY = panY;
        startZoom = zoom;
        targetZoom = Math.max(.97, zoom);
        focusStart = System.nanoTime();
    }

    private void updateProjection() {
        if (width <= 0 || height <= 0) return;
        if (focus != null || centeringWorkspace) {
            double t = Math.clamp((System.nanoTime() - focusStart) / (double) FOCUS_DURATION, 0, 1);
            double f = 1 - Math.pow(1 - t, 3);
            double stride = chartScale(targetZoom);
            double x = centeringWorkspace ? workspace.x() : compact() ? focus.group.symbol.compactX : focus.group.symbol.x;
            double y = centeringWorkspace ? workspace.y() : compact() ? focus.group.symbol.compactY : focus.group.symbol.y;
            panX = startX + (-x * stride - startX) * f;
            panY = startY + (-y * stride - startY) * f;
            zoom = startZoom + (targetZoom - startZoom) * f;
            if (t == 1) {
                focus = null;
                centeringWorkspace = false;
            }
            projectionDirty = true;
        }
        if (!projectionDirty) return;
        projectionDirty = false;
        onScreen.clear();
        projectionVersion++;
        double scale = chartScale(zoom);
        double margin = 32 + 22 * markerScale(zoom);
        var candidates = compact() ? compactNodes : layout.inView(-panX / scale, -panY / scale,
            (width * .5 + margin) / (.82 * scale), (height * .5 + margin) / (.82 * scale), symbols, viewportNodes);
        project(candidates);
    }

    private void project(Iterable<Node> changed) {
        double stride = chartScale(zoom);
        double itemScale = markerScale(zoom);
        // The minimum radial derivative of lens(r) * r is .82 - .47 / 8 at r = sqrt(3) lens radii.
        for (var n : changed) {
            projectNode(n, stride, itemScale);
            if (intersectsViewport((float) n.screenX, (float) n.screenY, n.outerRadius)) onScreen.add(n);
            else onScreen.remove(n);
        }
    }

    private void projectNode(Node n, double stride, double itemScale) {
        n.projectionVersion = projectionVersion;
        double x = (compact() ? n.compactX : n.x) * stride + panX, y = (compact() ? n.compactY : n.y) * stride + panY;
        double k = lens(Math.hypot(x, y));
        n.screenX = width / 2d + x * k;
        n.screenY = height / 2d + y * k;
        double spacing = compact() ? n.compactClearance : n.clearance;
        double naturalScale = itemScale * (.62 + .38 * k);
        // Zooming out can lower the spacing cap below 22; Math.clamp rejects those bounds.
        //noinspection MathClampMigration
        float outerRadius = (float) Math.min(.37 * spacing * stride, Math.max(22, 17 * naturalScale + 11));
        n.outerRadius = outerRadius;
        n.starRadius = Math.min(10, outerRadius * .87f);
        n.markerScale = (float) Math.min(outerRadius * .88 / 17, naturalScale);
        n.detail = (float) Math.clamp((zoom * k - .50) / .43, 0, 1);
        n.radius = n.detail == 0 ? n.starRadius : n.detail == 1 ? 17 * n.markerScale
            : Math.max(n.starRadius, 17 * n.markerScale);
    }

    public @Nullable Node hit(double x, double y) {
        updateProjection();
        return closest(x, y);
    }

    private @Nullable Node closest(double x, double y) {
        if (x < 0 || y < 0 || x >= width || y >= height) return null;
        Node best = null;
        double nearest = Double.POSITIVE_INFINITY;
        for (var n : onScreen) {
            if (!n.visible) continue;
            double dx = n.screenX - x, dy = n.screenY - y, distance = dx * dx + dy * dy;
            double radius = n.radius + 3;
            if (distance < nearest && distance <= radius * radius) {
                nearest = distance;
                best = n;
            }
        }
        return best == null ? null : best.group.face;
    }

    public void draw(double mouseX, double mouseY, @Nullable Node selected, ToLongFunction<AEKey> stock) {
        updateProjection();
        StarmapSprites.background(width, height);
        var active = closest(mouseX, mouseY);
        if (active == null && selected != null) active = byId.get(selected.id);
        if (active != null) active = active.group.symbol;
        for (var n : onScreen) n.lit = n.matched;
        var highlighted = active != null && active.visible ? active : null;
        if (highlighted != null) highlighted.lit = true;
        StarmapSprites.drawEdges(() -> drawEdges(highlighted));
        StarmapSprites.drawMarkers(this::drawMarkers);
        var mc = Minecraft.getMinecraft();
        for (var n : onScreen) {
            if (n.visible && n.detail > 0) drawItem(mc, n, stock);
        }
        GlStateManager.color(1, 1, 1, 1);
    }

    private boolean intersectsViewport(float x, float y, float halfSize) {
        return intersectsViewport(x - halfSize, y - halfSize, x + halfSize, y + halfSize, width, height);
    }

    private void drawEdges(@Nullable Node active) {
        boolean dense = (compact() ? compactNodes.size() : symbols.size()) > 96;
        if (compact()) {
            Object[] edges = filteredEdges.elements();
            int size = filteredEdges.size();
            for (int i = 0; i < size; i++) {
                var edge = (Edge) edges[i];
                if (edge.producer != active && edge.consumer != active
                    && (onScreen.contains(edge.producer) || onScreen.contains(edge.consumer)))
                    drawEdge(edge.producer, edge.consumer, false, dense);
            }
            if (active == null) return;
            boolean activeInView = onScreen.contains(active);
            for (int i = 0; i < size; i++) {
                var edge = (Edge) edges[i];
                if (edge.producer != active && edge.consumer != active) continue;
                var other = edge.producer == active ? edge.consumer : edge.producer;
                other.lit = true;
                if (activeInView || onScreen.contains(other)) drawEdge(edge.producer, edge.consumer, true, dense);
            }
            return;
        }
        long pass = ++edgePass;
        for (var node : onScreen) {
            if (!node.visible || node == active) continue;
            node.edgePass = pass;
            for (var it = Reference2IntMaps.fastIterator(node.adjacent); it.hasNext(); ) {
                var neighbor = it.next().getKey();
                if (neighbor.visible && neighbor != active && neighbor.edgePass != pass && edgeVisible(node, neighbor))
                    drawEdge(node, neighbor, false, dense);
            }
        }
        if (active == null) return;
        boolean activeInView = onScreen.contains(active);
        for (var it = Reference2IntMaps.fastIterator(active.adjacent); it.hasNext(); ) {
            var neighbor = it.next().getKey();
            if (!neighbor.visible || !edgeVisible(active, neighbor)) continue;
            neighbor.lit = true;
            if (activeInView || neighbor.edgePass == pass) drawEdge(active, neighbor, true, dense);
        }
    }

    private boolean edgeVisible(Node a, Node b) {
        return filter == 0 || (filter == 1 ? a.group.draftInputs.containsKey(b) || b.group.draftInputs.containsKey(a)
            : a.group.liveInputs.containsKey(b) || b.group.liveInputs.containsKey(a));
    }

    private void drawEdge(Node a, Node b, boolean highlighted, boolean dense) {
        float opacity = 1;
        if (dense && !highlighted) {
            double dx = compact() ? a.compactX - b.compactX : a.x - b.x;
            double dy = compact() ? a.compactY - b.compactY : a.y - b.y;
            double reach = 480 / (1 + .035 * Math.min(32, Math.max(a.adjacent.size(), b.adjacent.size())));
            opacity = ambientOpacity(dx * dx + dy * dy, reach);
        }
        if (highlighted && dense) {
            int degree = Math.max(a.adjacent.size(), b.adjacent.size());
            opacity = (float) Math.sqrt(12d / Math.max(12, degree));
            opacity = Math.max(.4f, opacity);
        }
        if (searching() && !compact() && !highlighted) opacity = Math.max(.28f, opacity * .55f);
        if (a.projectionVersion != projectionVersion) projectNode(a, chartScale(zoom), markerScale(zoom));
        if (b.projectionVersion != projectionVersion) projectNode(b, chartScale(zoom), markerScale(zoom));
        if (clippedEdge.clip(a.screenX, a.screenY, b.screenX, b.screenY, a.radius, b.radius, width, height)) {
            StarmapSprites.edge(clippedEdge, a.group.face.draft() || b.group.face.draft(), highlighted, opacity);
        }
    }

    private void drawMarkers() {
        if (workspace != null) {
            double scale = chartScale(zoom);
            double dx = workspace.x() * scale + panX, dy = workspace.y() * scale + panY;
            double k = lens(Math.hypot(dx, dy));
            float x = (float) (width / 2d + dx * k), y = (float) (height / 2d + dy * k);
            float radius = (float) (17 * markerScale(zoom) * (.62 + .38 * k));
            if (intersectsViewport(x, y, radius)) {
                for (var n : onScreen) {
                    if (!n.visible) continue;
                    double dxToNode = x - n.screenX, dyToNode = y - n.screenY;
                    if (Math.abs(dxToNode) < radius + n.outerRadius && Math.abs(dyToNode) < radius + n.outerRadius) {
                        radius = (float) Math.min(radius, Math.hypot(dxToNode, dyToNode) - n.outerRadius);
                    }
                }
                StarmapSprites.node(x, y, 2 * radius, DRAFT, 1, true);
            }
        }
        var match = byId.get(currentMatch);
        for (var n : onScreen) {
            if (!n.visible) continue;
            float x = (float) n.screenX, y = (float) n.screenY;
            if (hasSelection(n.group) && intersectsViewport(x, y, n.radius + 9)) {
                StarmapSprites.node(x, y, 2 * n.outerRadius, MATERIAL, .95f, true);
            }
            float searchDiameter = 2 * n.outerRadius;
            if (n.matched && intersectsViewport(x, y, n.outerRadius)) {
                StarmapSprites.searchMatch(x, y, searchDiameter, match != null && n.group == match.group);
            }
            float opacity = searching() && !compact() && !n.lit ? .4f : 1;
            if (n.detail < 1 && intersectsViewport(x, y, n.starRadius))
                StarmapSprites.star(x, y, 2 * n.starRadius, n.group.face.id.kind, (1 - n.detail) * opacity, n.lit);
            if (n.group.choices.size() > 1) {
                StarmapSprites.node(x, y, 2 * n.outerRadius, n.group.face.id.kind, opacity, true);
            }
            if (n.detail <= 0 || !intersectsViewport(x, y, 17 * n.markerScale)) continue;
            StarmapSprites.node(x, y, 34 * n.markerScale, n.group.face.id.kind, n.detail * opacity, n.lit);
        }
    }

    private void drawItem(Minecraft mc, Node n, ToLongFunction<AEKey> stock) {
        float x = (float) n.screenX, y = (float) n.screenY;
        float itemScale = 1.25f * n.markerScale * n.detail;
        if (intersectsViewport(x, y, 8 * itemScale)) {
            GlStateManager.pushMatrix();
            GlStateManager.translate(x, y, -200);
            GlStateManager.scale(itemScale, itemScale, 1);
            AEKeyRendering.drawInGui(mc, -8, -8, n.item);
            GlStateManager.popMatrix();
        }

        float labelOpacity = searching() && !compact() && !n.lit ? .4f : 1;
        int alpha = (int) (n.detail * labelOpacity * 255);
        if (alpha < 4) return;
        float textScale = Math.min(1.6f, n.markerScale);
        float right = x + .68f * n.outerRadius, top = y + .18f * n.outerRadius;
        if (right + textScale <= 0 || top >= height || top + (mc.fontRenderer.FONT_HEIGHT + 1) * textScale <= 0) return;
        long amount = n.group.face.material() ? stock.applyAsLong(n.item) : n.group.face.amount;
        if (n.labelAmount != amount) {
            n.label = "×" + n.item.formatAmount(amount, AmountFormat.SLOT);
            n.labelAmount = amount;
        }
        if (n.group.variants != null) {
            String variants = n.group.variants;
            float size = Math.min(textScale, .85f * n.outerRadius / mc.fontRenderer.getStringWidth(variants));
            GlStateManager.pushMatrix();
            GlStateManager.translate(x - .65f * n.outerRadius, y - .65f * n.outerRadius, 0);
            GlStateManager.scale(size, size, 1);
            mc.fontRenderer.drawString(variants, 0, 0, alpha << 24 | 0xaff1ff, true);
            GlStateManager.popMatrix();
        }
        int labelWidth = mc.fontRenderer.getStringWidth(n.label);
        textScale = Math.min(textScale, Math.min(1.36f * n.outerRadius / (labelWidth + 1),
            .53f * n.outerRadius / (mc.fontRenderer.FONT_HEIGHT + 1)));
        if (right - labelWidth * textScale >= width) return;
        GlStateManager.pushMatrix();
        GlStateManager.translate(right, top, 0);
        GlStateManager.scale(textScale, textScale, 1);
        mc.fontRenderer.drawString(n.label, -labelWidth, 0, alpha << 24 | 0xffffff, true);
        GlStateManager.popMatrix();
    }

    record MapPoint(double x, double y) {
    }

    public record NodeId(Object key, int kind, int occurrence) {
    }

    private static final class Links {
        final ReferenceLinkedOpenHashSet<Node> producers = new ReferenceLinkedOpenHashSet<>();
        final ReferenceLinkedOpenHashSet<Node> consumers = new ReferenceLinkedOpenHashSet<>();
        final Node symbol;
        final ReferenceLinkedOpenHashSet<Node> rows = new ReferenceLinkedOpenHashSet<>();
        final Object2IntOpenHashMap<NodeId> choiceNumbers = new Object2IntOpenHashMap<>();
        final ObjectArrayList<Node> choices = new ObjectArrayList<>();
        final Reference2IntLinkedOpenHashMap<Node> liveInputs = new Reference2IntLinkedOpenHashMap<>();
        final Reference2IntLinkedOpenHashMap<Node> draftInputs = new Reference2IntLinkedOpenHashMap<>();
        int draftConsumers;
        String variants;
        Node material, face, preferred;

        Links(AEKey item) {
            symbol = new Node(new NodeId(item, PRODUCT, 0), item, 0);
            symbol.group = this;
            symbol.layoutName = item.toTagGeneric().toString();
        }

        void refresh() {
            choices.clear();
            choiceNumbers.clear();
            face = null;
            symbol.matched = false;
            for (var row : rows) {
                if (!row.visible) continue;
                if (!row.material() && !row.inactive()) {
                    var key = row.id.occurrence == 0 ? row.id : new NodeId(row.id.key, row.id.kind, 0);
                    int number = choiceNumbers.putIfAbsent(key, choices.size() + 1);
                    row.choiceIndex = number == 0 ? choices.size() : number - 1;
                    if (number == 0) choices.add(row);
                }
                if (face == null || priority(row) > priority(face)) face = row;
                symbol.matched |= row.matched;
            }
            symbol.visible = face != null;
            variants = choices.size() > 1 ? "+" + (choices.size() - 1) : null;
        }

        private int priority(Node row) {
            if (row.inactive()) return 0;
            if (row.material()) return 1;
            return 2 + (row.draft() ? 0 : 1) + (row.matched ? 2 : 0) + (row == preferred ? 4 : 0);
        }
    }

    private record Edge(Node producer, Node consumer) {
    }

    private record Prepared(Object definition, GenericStack output, boolean draft,
                            ObjectLinkedOpenHashSet<AEKey> inputs,
                            ObjectLinkedOpenHashSet<AEKey> searchInputs, ObjectLinkedOpenHashSet<AEKey> searchOutputs,
                            ObjectArrayList<String> providers, NBTTagCompound order) {
    }

    public static final class Node {
        final NodeId id;
        final Reference2IntLinkedOpenHashMap<Node> adjacent;
        private final AEKey item;
        private final long amount;
        double x, y, clearance;
        String layoutName;
        int rowId, layoutId;
        float outerRadius;
        private Links group;
        private AEItemKey fullDefinition;
        private ObjectLinkedOpenHashSet<AEKey> inputs;
        private String ingredients;
        private String products;
        private ObjectArrayList<String> providers;
        private ObjectLinkedOpenHashSet<AEKey> searchInputs;
        private ObjectLinkedOpenHashSet<AEKey> searchOutputs;
        private double compactX, compactY, compactClearance;
        private double screenX, screenY;
        private float radius, detail, markerScale, starRadius;
        private int choiceIndex;
        private long edgePass, projectionVersion;
        private boolean visible, lit, matched;
        private long labelAmount = Long.MIN_VALUE;
        private String label = "";

        private Node(NodeId id, AEKey item, long amount) {
            this.id = id;
            this.item = item;
            this.amount = amount;
            this.adjacent = id.kind == PRODUCT ? new Reference2IntLinkedOpenHashMap<>() : null;
        }

        boolean usesInput(Node source) {
            return group != null && (group.liveInputs.containsKey(source) || group.draftInputs.containsKey(source));
        }

        String ingredients() {
            if (ingredients == null) ingredients = displayNames(inputs);
            return ingredients;
        }

        String products() {
            if (products == null) products = displayNames(searchOutputs);
            return products;
        }

        public @Nullable AEItemKey definition() {
            return material() || id.kind == PRODUCT ? null : id.key() instanceof AEItemKey itemKey ? itemKey : fullDefinition;
        }

        public AEKey item() {
            return item;
        }

        public boolean draft() {
            return id.kind() == DRAFT;
        }

        public boolean inactive() {
            return id.kind() == INACTIVE;
        }

        public boolean material() {
            return id.kind() == MATERIAL;
        }

        public boolean visible() {
            return visible;
        }

        Node geometry() {
            return group.symbol;
        }

        int variantCount() {
            return group.choices.size();
        }

        boolean canSwitchVariant() {
            return visible && !inactive() && !material() && variantCount() > 1;
        }

        int variantIndex() {
            return choiceIndex;
        }

        Node variantAt(int index) {
            return group.choices.get(index);
        }

        public long amount() {
            return amount;
        }

        public double screenX() {
            return group.symbol.screenX;
        }

        public double screenY() {
            return group.symbol.screenY;
        }
    }

    static String localizeProvider(String value) {
        if (value.isEmpty()) return "";
        // Older snapshots contain plain provider names.
        if (value.startsWith("{") || value.startsWith("\"") || value.startsWith("[")) {
            try {
                var component = ITextComponent.Serializer.jsonToComponent(value);
                if (component != null) return component.getFormattedText();
            } catch (RuntimeException ignored) {
                // A literal name can also start with a bracket.
            }
        }
        return value;
    }

    private static final class RowDecoder {
        private final Object2ObjectOpenHashMap<NBTTagCompound, AEKey> ingredientKeys = new Object2ObjectOpenHashMap<>();
        private final Object2ObjectOpenHashMap<NBTTagCompound, GenericStack> primaryOutputs = new Object2ObjectOpenHashMap<>();
        private final Object2ObjectOpenHashMap<NBTTagList, ObjectLinkedOpenHashSet<AEKey>> keyLists = new Object2ObjectOpenHashMap<>();
        private final Object2ObjectOpenHashMap<NBTTagList, ObjectArrayList<String>> providerNames = new Object2ObjectOpenHashMap<>();
        private final Object2ObjectOpenHashMap<String, String> localizedNames = new Object2ObjectOpenHashMap<>();

        private Prepared decode(NBTTagCompound row) {
            var order = row.getCompoundTag("definition");
            Object definition = order.hasUniqueId("ref") ? order.getUniqueId("ref") : AEItemKey.fromTag(order);
            var output = primaryOutputs.computeIfAbsent(row.getCompoundTag("output"), GenericStack::readTag);
            if (definition == null || output == null) return null;
            var inputTag = row.getTagList("inputs", Constants.NBT.TAG_COMPOUND);
            var inputs = keyLists.computeIfAbsent(inputTag, this::readKeys);
            var outputs = keyLists.computeIfAbsent(row.getTagList("outputs", Constants.NBT.TAG_COMPOUND), this::readKeys);
            if (outputs.isEmpty()) outputs = ObjectLinkedOpenHashSet.of(output.what());
            var searchable = row.getTagList("searchInputs", Constants.NBT.TAG_COMPOUND);
            var searchInputs = !row.hasKey("searchInputs") || searchable.equals(inputTag) ? inputs
                : keyLists.computeIfAbsent(searchable, this::readKeys);
            return new Prepared(definition, output, row.getBoolean("draft"), inputs,
                searchInputs, outputs, providerNames.computeIfAbsent(row.getTagList("providers", Constants.NBT.TAG_STRING), this::readProviderNames),
                order);
        }

        private ObjectArrayList<String> readProviderNames(NBTTagList names) {
            var result = new ObjectArrayList<String>(names.tagCount());
            for (int i = 0; i < names.tagCount(); i++) {
                result.add(localizedNames.computeIfAbsent(names.getStringTagAt(i), (String name) ->
                    TextFormatting.getTextWithoutFormattingCodes(localizeProvider(name)).toLowerCase(Locale.ROOT)));
            }
            return result;
        }

        private ObjectLinkedOpenHashSet<AEKey> readKeys(NBTTagList list) {
            var result = new ObjectLinkedOpenHashSet<AEKey>();
            for (int i = 0; i < list.tagCount(); i++) {
                var key = ingredientKeys.computeIfAbsent(list.getCompoundTagAt(i), AEKey::fromTagGeneric);
                if (key != null) result.add(key);
            }
            return result;
        }
    }
}
