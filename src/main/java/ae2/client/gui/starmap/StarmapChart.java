package ae2.client.gui.starmap;

import ae2.api.client.AEKeyRendering;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AmountFormat;
import ae2.api.stacks.GenericStack;
import ae2.container.me.starmap.StarmapSessionRows;
import ae2.util.ListIteration;
import ae2.client.gui.me.search.AEKeySearch;
import com.google.common.hash.Hashing;
import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraftforge.common.util.Constants;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.RandomAccess;
import java.util.Locale;
import java.util.function.ToLongFunction;
import java.util.function.Predicate;

public final class StarmapChart {
    private static final int ROWS_PER_SLICE = 8;
    private static final int BULK_ROWS = 32;
    private static final int ASYNC_MIN_ROWS = 64;
    private static final int LIVE = 0;
    private static final int DRAFT = 1;
    private static final int MATERIAL = 2;
    static final int INACTIVE = 3;
    private static final double MIN_ZOOM = .045;
    private static final double MAX_ZOOM = 4;
    private static final long FOCUS_DURATION = 230_000_000L;

    private ReferenceLinkedOpenHashSet<Node> nodes = new ReferenceLinkedOpenHashSet<>();
    private final ReferenceLinkedOpenHashSet<Node> onScreen = new ReferenceLinkedOpenHashSet<>();
    private long edgePass;
    private final StarmapEdge clippedEdge = new StarmapEdge();
    StarmapGpuLayout gpu;
    private StarmapLayout layout = new StarmapLayout();
    private Object2ObjectOpenHashMap<AEKey, Links> links = new Object2ObjectOpenHashMap<>();
    private Reference2ObjectOpenHashMap<NBTTagCompound, Node> rowNodes = new Reference2ObjectOpenHashMap<>();
    private final Reference2ObjectOpenHashMap<NBTTagCompound, Prepared> decoded = new Reference2ObjectOpenHashMap<>();
    private List<NBTTagCompound> loading;
    private int decodeIndex;
    private Iterator<NBTTagCompound> sequentialRows;
    private int newlyDecoded;
    private int appliedRows;
    private List<NBTTagCompound> pairedRemovals;
    private List<NBTTagCompound> building;
    private CompletableFuture<StarmapChart> future;
    private static final ExecutorService LAYOUT_WORKER = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("AE2 starmap layout").factory());
    private Object2ObjectOpenHashMap<NodeId, Node> byId = new Object2ObjectOpenHashMap<>();
    private Object2ObjectOpenHashMap<NodeId, ReferenceLinkedOpenHashSet<Node>> duplicates = new Object2ObjectOpenHashMap<>();
    private final int[] counts = new int[3];
    private int width;
    private int height;
    private int filter;
    private final ObjectArrayList<Node> matches = new ObjectArrayList<>();
    private NodeId currentMatch;
    private String inputSearch = "";
    private String outputSearch = "";
    private final AEKeySearch inputMatcher = new AEKeySearch(), outputMatcher = new AEKeySearch();
    private final Predicate<AEKey> testInput = inputMatcher::matches, testOutput = outputMatcher::matches;
    private final IntLinkedOpenHashSet selection = new IntLinkedOpenHashSet();
    private final Object2BooleanOpenHashMap<AEKey> inputHits = new Object2BooleanOpenHashMap<>(), outputHits = new Object2BooleanOpenHashMap<>();
    private final ObjectLinkedOpenHashSet<AEKey> contextInputs = new ObjectLinkedOpenHashSet<>();
    private boolean deferCompact, compactNeedsRefresh;
    private boolean resultsOnly;
    private double fullPanX, fullPanY, fullZoom;
    private final ObjectArrayList<Node> compactNodes = new ObjectArrayList<>();
    private final ObjectArrayList<Edge> filteredEdges = new ObjectArrayList<>();
    private double panX;
    private double panY;
    private double zoom = 1;
    private boolean positioned;
    private boolean rowsReady;
    private long patternSignature;
    @Nullable private NBTTagCompound pendingView;
    private boolean projectionDirty = true;
    record MapPoint(double x, double y) {}
    private MapPoint workspace;
    private boolean centeringWorkspace;
    private Node focus;
    private double startX;
    private double startY;
    private double startZoom, targetZoom;
    private long focusStart;

    public record NodeId(AEKey key, int kind, int occurrence) {}
    private static final class Links {
        final ReferenceLinkedOpenHashSet<Node> producers = new ReferenceLinkedOpenHashSet<>();
        final ReferenceLinkedOpenHashSet<Node> consumers = new ReferenceLinkedOpenHashSet<>();
        final ObjectLinkedOpenHashSet<Edge> edges = new ObjectLinkedOpenHashSet<>();
        boolean summarized;
        int draftConsumers;
        String order;
        Node material;

        boolean bundled() {
            return producers.size() > 1 && consumers.size() > 1
                && (long) producers.size() * consumers.size() > 4L * (producers.size() + consumers.size());
        }
    }

    private record Edge(Node producer, Node consumer) {}
    private record Prepared(AEItemKey definition, GenericStack output, boolean draft, ObjectLinkedOpenHashSet<AEKey> inputs,
                            String ingredients, String products, ObjectLinkedOpenHashSet<AEKey> searchInputs, ObjectLinkedOpenHashSet<AEKey> searchOutputs,
                            String order, Object2ObjectOpenHashMap<AEKey, String> inputOrder) {}

    public static final class Node {
        final NodeId id;
        final Reference2IntLinkedOpenHashMap<Node> adjacent = new Reference2IntLinkedOpenHashMap<>();
        double x, y, clearance;
        private final AEKey item;
        private ObjectLinkedOpenHashSet<AEKey> inputs;
        String layoutName;
        private final long amount;
        String ingredients = "";
        String products = "";
        private ObjectLinkedOpenHashSet<AEKey> searchInputs;
        private ObjectLinkedOpenHashSet<AEKey> searchOutputs;
        private double compactX, compactY, compactClearance;
        int rowId, layoutId;
        private double screenX, screenY;
        private float radius, detail, markerScale, starRadius;
        float outerRadius;
        private long edgePass;
        private boolean visible, lit, matched;
        private long labelAmount = Long.MIN_VALUE;
        private String label = "";

        private Node(NodeId id, AEKey item, long amount) {
            this.id = id;
            this.item = item;
            this.amount = amount;

        }

        public @Nullable AEItemKey definition() {
            return material() ? null : (AEItemKey) id.key();
        }

        public AEKey item() { return item; }
        public boolean draft() { return id.kind() == DRAFT; }
        public boolean inactive() { return id.kind() == INACTIVE; }
        public boolean material() { return id.kind() == MATERIAL; }
        public boolean visible() { return visible; }
        public long amount() { return amount; }
        public double screenX() { return screenX; }
        public double screenY() { return screenY; }
    }

    public @Nullable Node find(AEItemKey definition, boolean draft) {
        int kind = draft ? DRAFT : LIVE;
        var node = byId.get(new NodeId(definition, kind, 0));
        if (node != null) return node;
        var others = duplicates.get(new NodeId(definition, kind, 0));
        return others == null ? null : others.first();
    }

    public @Nullable Node findMaterial(AEKey item) {
        return byId.get(new NodeId(item, MATERIAL, 0));
    }

    private static Prepared decode(NBTTagCompound row) {
        var definition = AEItemKey.fromTag(row.getCompoundTag("definition"));
        var output = GenericStack.readTag(row.getCompoundTag("output"));
        if (definition == null || output == null) return null;
        var inputs = readKeys(row.getTagList("inputs", Constants.NBT.TAG_COMPOUND));
        var ingredients = displayNames(inputs);
        var outputs = readKeys(row.getTagList("outputs", Constants.NBT.TAG_COMPOUND));
        if (outputs.isEmpty()) outputs.add(output.what());
        var searchable = row.getTagList("searchInputs", Constants.NBT.TAG_COMPOUND);
        var searchInputs = !row.hasKey("searchInputs") || searchable.equals(row.getTag("inputs")) ? inputs : readKeys(searchable);
        var order = new Object2ObjectOpenHashMap<AEKey, String>();
        for (var key : inputs) order.put(key, key.toTagGeneric().toString());
        return new Prepared(definition, output, row.getBoolean("draft"), inputs, ingredients, displayNames(outputs),
            searchInputs, outputs, definition.toTagGeneric().toString(), order);
    }

    private List<NBTTagCompound> preloading;
    private int preloadIndex;
    private final Reference2ObjectOpenHashMap<NBTTagCompound, Prepared> prefetched = new Reference2ObjectOpenHashMap<>();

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
            appliedRows = 0;
            pairedRemovals = null;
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
        while (decodeIndex < rows.size()) {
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
                System.arraycopy(candidate.counts, 0, counts, 0, counts.length);
                patternSignature = candidate.patternSignature;
                nodes = candidate.nodes;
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
                building = null;
                loading = null;
                return true;
            }
            building = null;
        }
        if (deadline != Long.MAX_VALUE && appliedRows == 0 && Math.max(rowNodes.size(), rows.size()) >= ASYNC_MIN_ROWS
            && needsWorker(rows, removed)) {
            var candidate = new StarmapChart();
            if (removed == null) decoded.keySet().retainAll(new ReferenceOpenHashSet<>(rows));
            ListIteration.forEach(rows, row -> candidate.decoded.put(row, decoded.get(row)));
            building = rows;
            candidate.layout.gpu = gpu;
            future = CompletableFuture.supplyAsync(() -> {
                if (!rowNodes.isEmpty()) copyTopologyTo(candidate);
                if (removed == null) candidate.updateRows(rows);
                else candidate.changeRows(removed, rows, false);
                candidate.layout.gpu = null;
                return candidate;
            }, LAYOUT_WORKER);
            return false;
        }
        if (removed == null) {
            updateRows(rows);
        } else {
            int count = Math.max(removed.size(), rows.size());
            if (deadline != Long.MAX_VALUE && count > BULK_ROWS && rows instanceof RandomAccess && removed instanceof RandomAccess) {
                if (appliedRows == 0 && !removed.isEmpty() && !rows.isEmpty()) pairedRemovals = pairRetiredRows(removed, rows);
                if (removed.isEmpty() || rows.isEmpty() || pairedRemovals != null) {
                    var old = pairedRemovals == null ? removed : pairedRemovals;
                    deferCompact = compact();
                    try {
                        do {
                            int end = Math.min(count, appliedRows + ROWS_PER_SLICE);
                            changeRows(old.isEmpty() ? old : old.subList(appliedRows, end),
                                rows.isEmpty() ? rows : rows.subList(appliedRows, end), false);
                            appliedRows = end;
                        } while (appliedRows < count && System.nanoTime() < deadline);
                    } finally {
                        deferCompact = false;
                    }
                    if (compactNeedsRefresh) applyFilter();
                    if (appliedRows < count) return false;
                    pairedRemovals = null;
                    loading = null;
                    return true;
                }
            }
            changeRows(removed, rows, false);
        }
        loading = null;
        return true;
    }

    private static @Nullable List<NBTTagCompound> pairRetiredRows(List<NBTTagCompound> removed, List<NBTTagCompound> added) {
        if (added.size() != removed.size() || !added.getFirst().getBoolean("inactive")) return null;
        var byWireId = new Int2ObjectOpenHashMap<NBTTagCompound>(removed.size());
        ListIteration.forEach(removed, row -> byWireId.put(row.getInteger("id"), row));
        var paired = new ObjectArrayList<NBTTagCompound>(added.size());
        for (int i = 0, size = added.size(); i < size; i++) {
            var row = added.get(i);
            var old = byWireId.remove(row.getInteger("id"));
            if (!row.getBoolean("inactive") || old == null || !row.getCompoundTag("definition").equals(old.getCompoundTag("definition"))) {
                return null;
            }
            paired.add(old);
        }
        return paired;
    }

    private boolean needsWorker(List<NBTTagCompound> rows, @Nullable List<NBTTagCompound> removed) {
        long threshold = Math.max(BULK_ROWS + 1, (rowNodes.size() + 3L) / 4);
        if (removed == null) return newlyDecoded + Math.abs((long) rows.size() - rowNodes.size()) >= threshold;
        long work = (long) removed.size() + rows.size();
        if (work >= threshold) return true;
        var countedGroups = work > 1 ? new ReferenceOpenHashSet<Links>() : null;
        var oldIterator = removed instanceof RandomAccess ? null : removed.iterator();
        for (int i = 0, size = removed.size(); i < size; i++) {
            var row = oldIterator == null ? removed.get(i) : oldIterator.next();
            var node = rowNodes.get(row);
            if (node != null && !node.inactive()) work += adjacentWork(node.item, node.inputs, countedGroups);
            if (work >= threshold) return true;
        }
        var newIterator = rows instanceof RandomAccess ? null : rows.iterator();
        for (int i = 0, size = rows.size(); i < size; i++) {
            var row = newIterator == null ? rows.get(i) : newIterator.next();
            var data = decoded.get(row);
            if (data != null && !row.getBoolean("inactive")) work += adjacentWork(data.output.what(), data.inputs, countedGroups);
            if (work >= threshold) return true;
        }
        return false;
    }

    private long adjacentWork(AEKey product, ObjectLinkedOpenHashSet<AEKey> inputs, @Nullable ReferenceOpenHashSet<Links> counted) {
        var output = links.get(product);
        long work = output == null ? 0 : output.summarized ? bundledWork(output, counted) : output.consumers.size();
        for (var input : inputs) {
            var group = links.get(input);
            if (group != null) work += group.summarized ? bundledWork(group, counted) : Math.max(1, group.producers.size());
        }
        return work;
    }

    private static int bundledWork(Links group, @Nullable ReferenceOpenHashSet<Links> counted) {
        return counted == null || counted.add(group) ? group.edges.size() : 0;
    }

    /** The displayed graph remains interactive while a large batch is applied to a private working copy.
     * Camera, search, hover and Minecraft rendering state belong exclusively to the display thread. */
    private void copyTopologyTo(StarmapChart copy) {
        var copies = new Reference2ObjectOpenHashMap<Node, Node>(nodes.size());
        for (var node : nodes) {
            var other = new Node(node.id, node.item, node.amount);
            other.rowId = node.rowId;
            other.layoutId = node.layoutId;
            other.inputs = node.inputs;
            other.ingredients = node.ingredients;
            other.products = node.products;
            other.searchInputs = node.searchInputs;
            other.searchOutputs = node.searchOutputs;
            other.layoutName = node.layoutName;
            other.x = node.x;
            other.y = node.y;
            copies.put(node, other);
            copy.nodes.add(other);
            copy.byId.put(other.id, other);
        }
        for (var it = Object2ObjectMaps.fastIterator(duplicates); it.hasNext();) {
            var entry = it.next();
            var copied = new ReferenceLinkedOpenHashSet<Node>();
            for (var node : entry.getValue()) copied.add(copies.get(node));
            copy.duplicates.put(entry.getKey(), copied);
        }
        for (var it = Reference2ObjectMaps.fastIterator(rowNodes); it.hasNext();) {
            var entry = it.next();
            copy.rowNodes.put(entry.getKey(), copies.get(entry.getValue()));
        }
        for (var it = Object2ObjectMaps.fastIterator(links); it.hasNext();) {
            var entry = it.next();
            var original = entry.getValue();
            var other = copy.group(entry.getKey());
            other.order = original.order;
            other.draftConsumers = original.draftConsumers;
            other.summarized = original.summarized;
            other.material = copies.get(original.material);
            for (var p : original.producers) other.producers.add(copies.get(p));
            for (var c : original.consumers) other.consumers.add(copies.get(c));
            for (var edge : original.edges) connect(other, copies.get(edge.producer), copies.get(edge.consumer));
        }
        System.arraycopy(counts, 0, copy.counts, 0, counts.length);
        copy.patternSignature = patternSignature;
        copy.layout.remember(copy.nodes);
    }

    void cancelLoading() {
        if (future != null) future.cancel(false);
        future = null;
        loading = null;
        sequentialRows = null;
        pairedRemovals = null;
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
            if (!node.inactive()) {
                var output = links.get(node.item);
                if (!output.summarized) for (var consumer : output.consumers) disconnect(output, node, consumer);
                output.producers.remove(node);
                dirty.add(node.item);
                for (var input : node.inputs) {
                    var group = links.get(input);
                    if (!group.summarized) {
                        if (group.material != null) disconnect(group, group.material, node);
                        else for (var producer : group.producers) disconnect(group, producer, node);
                    }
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
            node.rowId = row.getInteger("id");
            node.layoutId = row.getInteger("layoutId");
            node.layoutName = data.order;
            node.inputs = data.inputs;
            node.ingredients = data.ingredients;
            node.products = data.products;
            node.searchInputs = data.searchInputs;
            node.searchOutputs = data.searchOutputs;
            if (index > 0) duplicates.computeIfAbsent(new NodeId(data.definition, kind, 0), ignored -> new ReferenceLinkedOpenHashSet<>()).add(node);
            byId.put(id, node);
            rowNodes.put(row, node);
            added.add(node);
            if (node.inactive()) return;
            group(node.item).producers.add(node);
            dirty.add(node.item);
            for (var input : node.inputs) {
                var group = group(input);
                group.order = data.inputOrder.get(input);
                group.consumers.add(node);
                if (node.draft()) group.draftConsumers++;
                dirty.add(input);
            }
        });
        if (added.isEmpty() && removed.isEmpty()) return;
        var rebuilt = new ReferenceOpenHashSet<Links>();
        for (var key : dirty) {
            var group = links.get(key);
            boolean needsMaterial = group.producers.isEmpty() && !group.consumers.isEmpty();
            boolean bundled = group.bundled();
            if (group.summarized || bundled || needsMaterial != (group.material != null)) {
                for (var edge : group.edges) unlink(edge.producer, edge.consumer);
                group.edges.clear();
                if (needsMaterial && group.material == null) {
                    var id = new NodeId(key, MATERIAL, 0);
                    group.material = new Node(id, key, 0);
                    group.material.layoutName = group.order;
                    byId.put(id, group.material);
                    added.add(group.material);
                } else if (!needsMaterial && group.material != null) {
                    removed.add(group.material);
                    byId.remove(group.material.id);
                    group.material = null;
                }
                group.summarized = bundled;
                rebuildEdges(group);
                rebuilt.add(group);
            }
            if (group.producers.isEmpty() && group.consumers.isEmpty()) links.remove(key);
        }
        Object[] additions = added.elements();
        for (int i = 0, size = added.size(); i < size; i++) {
            var node = (Node) additions[i];
            if (node.material() || node.inactive()) continue;
            var output = links.get(node.item);
            if (!rebuilt.contains(output)) for (var consumer : output.consumers) connect(output, node, consumer);
            for (var input : node.inputs) {
                var group = links.get(input);
                if (rebuilt.contains(group)) continue;
                if (group.material != null) connect(group, group.material, node);
                else for (var producer : group.producers) connect(group, producer, node);
            }
        }
        Object[] removals = removed.elements();
        for (int i = 0, size = removed.size(); i < size; i++) {
            nodes.remove(removals[i]);
            onScreen.remove(removals[i]);
        }
        for (int i = 0, size = added.size(); i < size; i++) nodes.add((Node) additions[i]);
        if (focus != null) focus = byId.get(focus.id);
        boolean repacked = layout.arrangeChanges(nodes, added, removed, smallSnapshot && nodes.size() <= 32);
        for (int i = 0, size = removed.size(); i < size; i++) {
            var node = (Node) removals[i];
            count(node, -1);
            if (compact() && node.visible) compactNeedsRefresh = true;
            if (node.matched) matches.remove(node);
        }
        for (int i = 0, size = added.size(); i < size; i++) {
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
            if (group != null) updateMaterial(group);
        }
        for (int i = 0; i < removed.size(); i++) {
            var old = removed.get(i);
            if (!old.material() && !old.inactive() && selection.contains(old.rowId)) {
                var replacement = byId.get(old.id);
                if (replacement == null || replacement.rowId != old.rowId) selection.remove(old.rowId);
            }
        }
        if (deferCompact) {
            layout.resized.clear();
            return;
        }
        if (compactNeedsRefresh) applyFilter();
        validateSelection();
        projectionDirty |= repacked || !positioned;
        fitOnFirstOpen();
        if (projectionDirty || focus != null) updateProjection();
        else {
            project(added);
            project(layout.resized);
        }
        layout.resized.clear();

    }

    private Links group(AEKey key) {
        return links.computeIfAbsent(key, ignored -> new Links());
    }

    private static void rebuildEdges(Links group) {
        if (group.material != null) {
            for (var consumer : group.consumers) connect(group, group.material, consumer);
        } else if (group.summarized) {
            var producers = group.producers.toArray(Node[]::new);
            var consumers = group.consumers.toArray(Node[]::new);
            var order = Comparator.comparing((Node n) -> n.layoutName)
                .thenComparingInt(n -> n.id.kind()).thenComparingInt(n -> n.id.occurrence());
            Arrays.sort(producers, order);
            Arrays.sort(consumers, order);
            int p = 0, c = 0;
            while (true) {
                connect(group, producers[p], consumers[c]);
                if (p + 1 == producers.length && c + 1 == consumers.length) break;
                if (p + 1 < producers.length && (c + 1 == consumers.length
                    || (p + 1L) * consumers.length < (c + 1L) * producers.length)) p++;
                else c++;
            }
        } else {
            for (var producer : group.producers) for (var consumer : group.consumers) connect(group, producer, consumer);
        }
    }

    private static void connect(Links group, Node source, Node consumer) {
        if (source == consumer || !group.edges.add(new Edge(source, consumer))) return;
        source.adjacent.addTo(consumer, 1);
        consumer.adjacent.addTo(source, 1);
    }

    private static void disconnect(Links group, Node source, Node consumer) {
        if (group.edges.remove(new Edge(source, consumer))) unlink(source, consumer);
    }

    private static void unlink(Node source, Node consumer) {
        if (source.adjacent.addTo(consumer, -1) == 1) source.adjacent.removeInt(consumer);
        if (consumer.adjacent.addTo(source, -1) == 1) consumer.adjacent.removeInt(source);
    }

    private static ObjectLinkedOpenHashSet<AEKey> readKeys(NBTTagList list) {
        var result = new ObjectLinkedOpenHashSet<AEKey>();
        for (int i = 0; i < list.tagCount(); i++) {
            var key = AEKey.fromTagGeneric(list.getCompoundTagAt(i));
            if (key != null) result.add(key);
        }
        return result;
    }

    private static String displayNames(Iterable<AEKey> keys) {
        var names = new java.util.StringJoiner(", ");
        for (var key : keys) names.add(key.getDisplayName().getUnformattedText());
        return names.toString();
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
        for (var n : nodes) {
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

    public int filter() { return filter; }
    public int count(int view) { return counts[Math.clamp(view, 0, 2)]; }

    public void setSearch(String inputs, String outputs) {
        String in = inputs.trim().toLowerCase(Locale.ROOT), out = outputs.trim().toLowerCase(Locale.ROOT);
        if (inputSearch.equals(in) && outputSearch.equals(out)) return;
        boolean wasCompact = compact();
        if (!in.equals(inputSearch)) inputHits.clear();
        if (!out.equals(outputSearch)) outputHits.clear();
        inputMatcher.setSearchString(in);
        outputMatcher.setSearchString(out);
        inputSearch = in;
        outputSearch = out;
        switchCamera(wasCompact);
        if (focus != null && focus.id.equals(currentMatch)) focus = null;
        currentMatch = null;
        applyFilter();
        projectionDirty = true;
        stepMatch(1);
    }

    private void applyFilter() {
        for (var node : nodes) updateVisibility(node);
        for (var group : links.values()) updateMaterial(group);
        if (focus != null && !focus.visible) focus = null;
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
        node.matched = (!inputSearch.isEmpty() || !outputSearch.isEmpty()) && node.visible && !node.material() && !node.inactive()
            && (inputSearch.isEmpty() || anyMatch(testInput, inputHits, node.searchInputs))
            && (outputSearch.isEmpty() || anyMatch(testOutput, outputHits, node.searchOutputs));
        if (node.matched) matches.add(node);
    }

    private void updateMatches() {
        matches.clear();
        for (var node : nodes) match(node);
        compactNeedsRefresh = false;
        contextInputs.clear();
        if (compact()) compactMatches();
        else { compactNodes.clear(); filteredEdges.clear(); }
        validateSelection();
    }

    private static boolean anyMatch(Predicate<AEKey> test, Object2BooleanOpenHashMap<AEKey> hits, Iterable<AEKey> keys) {
        for (var key : keys) if (hits.computeIfAbsent(key, test)) return true;
        return false;
    }

    boolean resultsOnly() { return resultsOnly; }
    boolean searching() { return !inputSearch.isEmpty() || !outputSearch.isEmpty(); }
    private boolean compact() { return resultsOnly && searching(); }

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
        var visible = new ReferenceLinkedOpenHashSet<Node>(matches);
        filteredEdges.clear();
        var groups = new Object2ObjectOpenHashMap<AEKey, ObjectArrayList<Node>>();
        for (var result : matches) {
            for (var key : result.inputs) {
                if (inputSearch.isEmpty() || inputHits.computeIfAbsent(key, testInput)) {
                    groups.computeIfAbsent(key, ignored -> new ObjectArrayList<>()).add(result);
                }
            }
        }
        for (var it = Object2ObjectMaps.fastIterator(groups); it.hasNext();) {
            var entry = it.next();
            if (!inputSearch.isEmpty()) contextInputs.add(entry.getKey());
            var group = links.get(entry.getKey());
            var sources = new ObjectArrayList<Node>();
            if (!inputSearch.isEmpty() && group.material != null && group.material.visible) sources.add(group.material);
            for (var producer : group.producers) {
                if (producer.visible && (!inputSearch.isEmpty() || producer.matched)) sources.add(producer);
            }
            visible.addAll(sources);
            if (sources.isEmpty()) continue;
            var consumers = entry.getValue();
            if ((long) sources.size() * consumers.size() > 4L * (sources.size() + consumers.size())) {
                // Retain a connection for each visible endpoint of a shared ingredient.
                int n = Math.max(sources.size(), consumers.size());
                for (int i = 0; i < n; i++) {
                    filteredEdges.add(new Edge(sources.get((int) ((long) i * sources.size() / n)),
                        consumers.get((int) ((long) i * consumers.size() / n))));
                }
            } else {
                for (var source : sources) for (var consumer : consumers) {
                    if (source != consumer) filteredEdges.add(new Edge(source, consumer));
                }
            }
        }
        compactNodes.clear();
        compactNodes.addAll(visible);
        for (var node : nodes) node.visible = visible.contains(node);
        projectionDirty = true;
        if (visible.size() <= 64) {
            var copies = new Reference2ObjectOpenHashMap<Node, Node>();
            for (var node : visible) {
                var copy = new Node(node.id, node.item, node.amount);
                copy.layoutName = node.layoutName;
                copies.put(node, copy);
            }
            for (var edge : filteredEdges) {
                var a = copies.get(edge.producer);
                var b = copies.get(edge.consumer);
                if (a != b) { a.adjacent.addTo(b, 1); b.adjacent.addTo(a, 1); }
            }
            new StarmapLayout().arrange(copies.values());
            for (var it = Reference2ObjectMaps.fastIterator(copies); it.hasNext();) {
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
        int columns = Math.max(1, (int) Math.ceil(Math.sqrt(ordered.size() * 1.4)));
        for (int i = 0; i < ordered.size(); i += columns) {
            var row = ordered.subList(i, Math.min(i + columns, ordered.size()));
            row.sort(Comparator.comparingDouble(n -> n.x));
            for (int j = 0; j < row.size(); j++) {
                row.get(j).compactClearance = 67;
                row.get(j).compactX = (j - (row.size() - 1) * .5 + ((i / columns) % 2) * .35) * 67;
                row.get(j).compactY = (i / columns - ((ordered.size() - 1) / columns) * .5) * 68;
            }
        }
        projectionDirty = true;
    }

    private IntLinkedOpenHashSet activeRows() {
        var ids = new IntLinkedOpenHashSet();
        for (var n : nodes) if (!n.material() && !n.inactive()) ids.add(n.rowId);
        return ids;
    }

    void toggleSelected(Node n) {
        if (n.visible && !n.material() && !n.inactive() && !selection.add(n.rowId)) selection.remove(n.rowId);
    }

    void selectVisible() {
        if (searching()) {
            selection.clear();
            for (var match : matches) selection.add(match.rowId);
            return;
        }
        for (var n : nodes) if (n.visible && !n.material() && !n.inactive()) selection.add(n.rowId);
    }

    void clearSelection() { selection.clear(); }
    int selectionSize() { return selection.size(); }
    int[] selectedIds() { return selection.toIntArray(); }

    private void validateSelection() {
        if (focus != null && !focus.visible) focus = null;
        var current = byId.get(currentMatch);
        if (current == null || !current.matched) currentMatch = null;
    }

    boolean hasMatches() {
        return !matches.isEmpty();
    }

    int matchCount() { return matches.size(); }
    Node matchAt(int index) { return matches.get(index); }
    int currentMatchIndex() { return matches.indexOf(byId.get(currentMatch)); }
    boolean isCurrentMatch(Node node) { return node.id.equals(currentMatch); }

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
        currentMatch = node.id;
        center(node);
        targetZoom = startZoom;
        return node;
    }

    public NBTTagCompound saveView() {
        if (pendingView != null) return pendingView.copy();
        var view = new NBTTagCompound();
        view.setInteger("filter", filter);
        view.setLong("graph", patternSignature);
        view.setLong("layout", layout.signature());
        view.setInteger("patterns", rowNodes.size());
        if (positioned) {
            double z = compact() ? fullZoom : zoom;
            double toSavedScale = markerScale(z) / chartScale(z);
            view.setDouble("x", (compact() ? fullPanX : panX) * toSavedScale);
            view.setDouble("y", (compact() ? fullPanY : panY) * toSavedScale);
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

    private static double chartScale(double zoom) {
        return zoom <= 1 ? Math.pow(zoom, .66) : 1 + .70 * Math.log(zoom);
    }

    // Existing camera saves express pan in units of the item scale.
    private static double markerScale(double zoom) {
        return zoom <= 1 ? chartScale(zoom) : 1 + .60 * Math.log(zoom);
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

    private double requestedZoom = Double.NaN;
    private double zoomAnchorX, zoomAnchorY;
    private long zoomFrame;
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

    void clearWorkspace() {
        workspace = null;
        centeringWorkspace = false;
    }

    public void center(@Nullable Node node) {
        if (node == null || !node.visible || !byId.containsKey(node.id)) return;
        focus = byId.get(node.id);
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
        if (focus != null || centeringWorkspace) {
            double t = Math.clamp((System.nanoTime() - focusStart) / (double) FOCUS_DURATION, 0, 1);
            double f = 1 - Math.pow(1 - t, 3);
            double stride = chartScale(targetZoom);
            double x = centeringWorkspace ? workspace.x() : compact() ? focus.compactX : focus.x;
            double y = centeringWorkspace ? workspace.y() : compact() ? focus.compactY : focus.y;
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
        project(displayedNodes());
    }

    private Iterable<Node> displayedNodes() { return compact() ? compactNodes : nodes; }

    private void project(Iterable<Node> changed) {
        double stride = chartScale(zoom);
        double itemScale = markerScale(zoom);
        // The minimum radial derivative of lens(r) * r is .82 - .47 / 8 at r = sqrt(3) lens radii.
        for (var n : changed) {
            double x = (compact() ? n.compactX : n.x) * stride + panX, y = (compact() ? n.compactY : n.y) * stride + panY;
            double k = lens(Math.hypot(x, y));
            n.screenX = width / 2d + x * k;
            n.screenY = height / 2d + y * k;
            double spacing = compact() ? n.compactClearance : n.clearance;
            double naturalScale = itemScale * (.62 + .38 * k);
            float outerRadius = (float) Math.min(.37 * spacing * stride, Math.max(22, 17 * naturalScale + 11));
            n.outerRadius = outerRadius;
            n.starRadius = Math.min(10, outerRadius * .87f);
            n.markerScale = (float) Math.min(outerRadius * .88 / 17, naturalScale);
            n.detail = (float) Math.clamp((zoom * k - .50) / .43, 0, 1);
            n.radius = n.detail == 0 ? n.starRadius : n.detail == 1 ? 17 * n.markerScale
                : Math.max(n.starRadius, 17 * n.markerScale);
            if (intersectsViewport((float) n.screenX, (float) n.screenY, outerRadius)) onScreen.add(n);
            else onScreen.remove(n);
        }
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
        return best;
    }

    public void draw(double mouseX, double mouseY, @Nullable Node selected, ToLongFunction<AEKey> stock) {
        updateProjection();
        StarmapSprites.background(width, height);
        var active = closest(mouseX, mouseY);
        if (active == null && selected != null) active = byId.get(selected.id);
        for (var n : onScreen) n.lit = n.matched;
        if (active != null && active.visible) {
            active.lit = true;
            if (compact()) {
                for (var edge : filteredEdges) {
                    if (edge.producer == active) edge.consumer.lit = true;
                    if (edge.consumer == active) edge.producer.lit = true;
                }
            } else if (!active.inactive()) for (var consumer : links.get(active.item).consumers) consumer.lit = true;
            if (!compact() && !active.inactive() && active.inputs != null) {
                for (var key : active.inputs) {
                    var group = links.get(key);
                    if (group.material != null) group.material.lit = true;
                    else for (var producer : group.producers) producer.lit = true;
                }
            }
        }
        var highlighted = active;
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

    static boolean intersectsViewport(float left, float top, float right, float bottom, int width, int height) {
        return right > 0 && left < width && bottom > 0 && top < height;
    }

    private void drawEdges(@Nullable Node active) {
        boolean dense = (compact() ? compactNodes.size() : nodes.size()) > 96;
        if (compact()) {
            for (var edge : filteredEdges) {
                if (edge.producer != active && edge.consumer != active) drawEdge(edge.producer, edge.consumer, false, dense);
            }
            if (active != null) for (var edge : filteredEdges) {
                if (edge.producer == active || edge.consumer == active) drawEdge(edge.producer, edge.consumer, true, dense);
            }
            return;
        }
        long pass = ++edgePass;
        for (var node : onScreen) {
            if (!node.visible || node == active) continue;
            node.edgePass = pass;
            for (var neighbor : node.adjacent.keySet()) {
                if (neighbor != active && neighbor.edgePass != pass) drawEdge(node, neighbor, false, dense);
            }
        }
        if (active == null || active.inactive() || !active.visible) return;
        for (var consumer : links.get(active.item).consumers) drawEdge(active, consumer, true, dense);
        if (active.inputs != null) for (var key : active.inputs) {
            var group = links.get(key);
            if (group.material != null) drawEdge(group.material, active, true, dense);
            else for (var producer : group.producers) drawEdge(producer, active, true, dense);
        }
    }

    private void drawEdge(Node a, Node b, boolean highlighted, boolean dense) {
        if (!a.visible || !b.visible) return;
        float opacity = 1;
        if (dense && !highlighted) {
            double dx = compact() ? a.compactX - b.compactX : a.x - b.x;
            double dy = compact() ? a.compactY - b.compactY : a.y - b.y;
            // Common ingredients span many recipe families. Keep long links available on focus.
            double reach = 480 / (1 + .035 * Math.min(32, Math.max(a.adjacent.size(), b.adjacent.size())));
            opacity = (float) Math.clamp((1 - (dx * dx + dy * dy) / (reach * reach)) * .78, 0, .72);
            if (opacity < .015f) return;
        }
        if (highlighted && dense) {
            int degree = Math.max(a.adjacent.size(), b.adjacent.size());
            opacity = (float) Math.sqrt(12d / Math.max(12, degree));
            opacity = Math.max(.4f, opacity);
        }
        if (searching() && !compact() && !highlighted) opacity *= .35f;
        if (clippedEdge.clip(a.screenX, a.screenY, b.screenX, b.screenY, a.radius, b.radius, width, height)) {
            StarmapSprites.edge(clippedEdge, a.draft() || b.draft(), highlighted, opacity);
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
        for (var n : onScreen) {
            if (!n.visible) continue;
            float x = (float) n.screenX, y = (float) n.screenY;
            if (!n.material() && !n.inactive() && selection.contains(n.rowId) && intersectsViewport(x, y, n.radius + 9)) {
                StarmapSprites.node(x, y, 2 * n.outerRadius, MATERIAL, .95f, true);
            }
            float searchDiameter = 2 * n.outerRadius;
            if (n.matched && intersectsViewport(x, y, n.outerRadius)) {
                StarmapSprites.searchMatch(x, y, searchDiameter, isCurrentMatch(n));
            }
            float opacity = searching() && !compact() && !n.lit ? .4f : 1;
            if (n.detail < 1 && intersectsViewport(x, y, n.starRadius)) StarmapSprites.star(x, y, 2 * n.starRadius, n.id.kind, (1 - n.detail) * opacity, n.lit);
            if (n.detail <= 0 || !intersectsViewport(x, y, 17 * n.markerScale)) continue;
            StarmapSprites.node(x, y, 34 * n.markerScale, n.id.kind, n.detail * opacity, n.lit);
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
        long amount = n.material() ? stock.applyAsLong(n.item) : n.amount;
        if (n.labelAmount != amount) {
            n.label = "×" + n.item.formatAmount(amount, AmountFormat.SLOT);
            n.labelAmount = amount;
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
}
