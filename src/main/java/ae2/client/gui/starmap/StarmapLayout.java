package ae2.client.gui.starmap;

import ae2.api.stacks.AEKey;
import ae2.util.ListIteration;
import com.google.common.hash.Hashing;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;

final class StarmapLayout {
    private static final int GAP = 64;
    static final int SPACING = 48;
    private static final int LINK_LENGTH = 62;
    private static final int LINE_CLEARANCE = 27;
    private static final int CACHE_BUDGET = 96 * 1024;
    private static final Object2ObjectLinkedOpenHashMap<Topology, Geometry> GEOMETRIES = new Object2ObjectLinkedOpenHashMap<>();
    private static final Object2ObjectLinkedOpenHashMap<String, PackedChart> PACKINGS = new Object2ObjectLinkedOpenHashMap<>();
    private static int cachedWeight;
    private static int packedWeight;

    private final Object2ObjectOpenHashMap<StarmapChart.NodeId, StarmapChart.Node> previous = new Object2ObjectOpenHashMap<>();

    final ReferenceOpenHashSet<StarmapChart.Node> resized = new ReferenceOpenHashSet<>();
    private final Occupied occupied = new Occupied();
    StarmapGpuLayout gpu;
    private double sumX, sumY;
    private long signature;

    long signature() { return signature; }

    void remember(Collection<StarmapChart.Node> nodes) {
        previous.clear();
        occupied.cells.clear();
        resized.clear();
        sumX = sumY = 0;
        signature = 0;
        for (var node : nodes) remember(node);
        resized.clear();
    }

    private void remember(StarmapChart.Node node) {
        previous.put(node.id, node);
        occupied.add(node, resized);
        sumX += node.x;
        sumY += node.y;
        signature += positionHash(node);
    }

    private static long positionHash(StarmapChart.Node node) {
        return Hashing.murmur3_128().newHasher().putInt(node.layoutName.hashCode()).putInt(node.id.kind())
            .putLong(Math.round(node.x * 1024)).putLong(Math.round(node.y * 1024)).hash().asLong();
    }

    StarmapChart.MapPoint freePointNear(StarmapChart.MapPoint center) {
        return occupied.freePointNear(center);
    }

    boolean arrangeChanges(Collection<StarmapChart.Node> nodes, ObjectArrayList<StarmapChart.Node> added,
                           ObjectArrayList<StarmapChart.Node> removed, boolean smallSnapshot) {
        if (previous.isEmpty() || smallSnapshot || added.size() >= 256 && added.size() > 2L * previous.size()) {
            arrange(nodes);
            return true;
        }
        ListIteration.forEach(removed, node -> {
            previous.remove(node.id);
            occupied.remove(node);
            sumX -= node.x;
            sumY -= node.y;
            signature -= positionHash(node);
        });
        double cx = sumX / Math.max(1, previous.size());
        double cy = sumY / Math.max(1, previous.size());
        if (added.isEmpty()) return false;
        var pending = new ReferenceLinkedOpenHashSet<>(added);
        if (!removed.isEmpty()) {
            var replacements = replacements(removed, added);
            for (var it = pending.iterator(); it.hasNext();) {
                var node = it.next();
                var old = replacements.get(node.id);
                if (old != null) {
                    node.x = old.x;
                    node.y = old.y;
                    remember(node);
                    it.remove();
                }
            }
        }
        var frontier = new ObjectArrayFIFOQueue<StarmapChart.Node>();
        for (var it = pending.iterator(); it.hasNext();) {
            var node = it.next();
            for (var neighbor : node.adjacent.keySet()) {
                if (previous.containsKey(neighbor.id)) {
                    frontier.enqueue(node);
                    it.remove();
                    break;
                }
            }
        }
        int islands = 0;
        while (!frontier.isEmpty() || !pending.isEmpty()) {
            var node = frontier.isEmpty() ? pending.removeFirst() : frontier.dequeue();
            double x = 0, y = 0;
            int count = 0;
            for (var neighbor : node.adjacent.keySet()) {
                if (pending.remove(neighbor)) frontier.enqueue(neighbor);
                else if (previous.containsKey(neighbor.id)) {
                    x += neighbor.x;
                    y += neighbor.y;
                    count++;
                }
            }
            if (count > 0) {
                x /= count;
                y /= count;
            } else {
                double angle = islands * 2.399963229728653;
                double radius = GAP * Math.sqrt(islands++);
                x = cx + radius * Math.cos(angle);
                y = cy + radius * Math.sin(angle);
            }
            for (int step = 0; ; step++) {
                double r = step == 0 ? 0 : ((step - 1) / 16 + 1) * (double) LINK_LENGTH;
                double angle = step * (Math.PI / 8) + node.layoutName.hashCode() * .01;
                node.x = x + r * Math.cos(angle);
                node.y = y + r * Math.sin(angle);
                if (occupied.hasRoom(node.x, node.y)) break;
            }
            remember(node);
        }
        return false;
    }

    void arrange(Collection<StarmapChart.Node> nodes) {
        var ordered = nodes.toArray(StarmapChart.Node[]::new);
        Arrays.sort(ordered, Comparator.<StarmapChart.Node, String>comparing(n -> n.layoutName)
            .thenComparingInt(n -> n.id.kind()).thenComparingInt(n -> n.id.occurrence()));
        var rank = new Reference2IntOpenHashMap<StarmapChart.Node>();
        for (int i = 0; i < ordered.length; i++) rank.put(ordered[i], i);

        boolean[] visited = new boolean[ordered.length];
        int[] localIndex = new int[ordered.length];
        var groups = new ObjectArrayList<Cluster>();
        for (int i = 0; i < ordered.length; i++) {
            if (visited[i]) continue;
            var members = new IntArrayList();
            members.add(i);
            visited[i] = true;
            for (int cursor = 0; cursor < members.size(); cursor++) {
                for (var neighbor : ordered[members.getInt(cursor)].adjacent.keySet()) {
                    int j = rank.getInt(neighbor);
                    if (!visited[j]) {
                        members.add(j);
                        visited[j] = true;
                    }
                }
            }
            members.sort(null);
            int[] memberIds = members.elements();
            for (int j = 0; j < members.size(); j++) localIndex[memberIds[j]] = j;
            var links = new LongArrayList();
            for (int j = 0; j < members.size(); j++) {
                for (var neighbor : ordered[memberIds[j]].adjacent.keySet()) {
                    int other = localIndex[rank.getInt(neighbor)];
                    if (j < other) links.add(pair(j, other));
                }
            }
            links.sort(null);
            long[] edgeIds = links.elements();
            int count = 0;
            for (int j = 0; j < links.size(); j++) {
                long link = edgeIds[j];
                if (count == 0 || edgeIds[count - 1] != link) edgeIds[count++] = link;
            }
            var topology = new Topology(members.size(), Arrays.copyOf(edgeIds, count));
            groups.add(new Cluster(memberIds, topology));
        }

        groups.sort(Comparator.comparingInt((Cluster c) -> c.topology.nodes).reversed());
        long weight = 4L * ordered.length + 16;
        String key = weight <= CACHE_BUDGET && !groups.isEmpty() ? identity(ordered, groups) : null;
        PackedChart packed = null;
        if (key != null && previous.isEmpty()) {
            synchronized (PACKINGS) { packed = PACKINGS.getAndMoveToLast(key); }
        }
        if (packed != null) {
            for (int i = 0; i < ordered.length; i++) {
                var node = ordered[i];
                node.x = packed.x[i];
                node.y = packed.y[i];
            }
            remember(ObjectArrayList.wrap(ordered));
            return;
        }

        var skyline = new Skyline();
        var occupied = new Occupied();
        boolean[] retained = restoreNodes(ordered, occupied);
        double area = 0;
        int columns = 1;
        Object[] clusters = groups.elements();
        for (int g = 0, size = groups.size(); g < size; g++) {
            var group = (Cluster) clusters[g];
            int count = 0;
            for (int i = 0; i < group.topology.nodes; i++) if (retained[group.members[i]]) count++;
            if (count > 0) {
                area += group.topology.nodes * square(LINK_LENGTH) / GAP;
                if (group.topology.nodes - count >= 256 && group.topology.nodes > 3L * count) {
                    attachLargeComponent(group, ordered, retained, occupied, count);
                } else if (count < group.topology.nodes) {
                    extend(group, ordered, retained, occupied);
                }
                for (int i = 0; i < group.topology.nodes; i++) {
                    var node = ordered[group.members[i]];
                    int left = Math.max(0, (int) Math.floor((node.x - GAP) / GAP));
                    int right = Math.max(left + 1, (int) Math.ceil((node.x + GAP) / GAP));
                    skyline.reserve(left, right, node.y + GAP);
                }
            } else {
                group.geometry = geometry(group.topology);
                area += group.columns() * (group.geometry.height + GAP);
                columns = Math.max(columns, group.columns());
            }
        }
        columns = Math.max(columns, (int) Math.ceil(Math.sqrt(area * 1.65 / GAP)));
        for (int g = 0, size = groups.size(); g < size; g++) {
            var group = (Cluster) clusters[g];
            if (group.geometry == null) continue;
            int column = skyline.findColumn(columns, group.columns());
            double top = skyline.top(column, group.columns());
            group.place(column, top, ordered);
            skyline.reserve(column, column + group.columns(), top + group.geometry.height + GAP);
        }
        remember(ObjectArrayList.wrap(ordered));
        if (key != null) {
            packed = new PackedChart(new double[ordered.length], new double[ordered.length], (int) weight);
            for (int i = 0; i < ordered.length; i++) {
                packed.x[i] = ordered[i].x;
                packed.y[i] = ordered[i].y;
            }
            synchronized (PACKINGS) {
                var lastPacking = PACKINGS.putAndMoveToLast(key, packed);
                packedWeight += packed.weight - (lastPacking == null ? 0 : lastPacking.weight);
                while (packedWeight > CACHE_BUDGET) packedWeight -= PACKINGS.removeFirst().weight;
            }
        }
    }

    private static String identity(StarmapChart.Node[] ordered, ObjectArrayList<Cluster> groups) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var node : ordered) {
                var data = node.layoutName.getBytes(StandardCharsets.UTF_8);
                addInt(digest, data.length);
                digest.update(data);
                addInt(digest, node.id.kind());
                addInt(digest, node.id.occurrence());
            }
            Object[] clusters = groups.elements();
            for (int g = 0, size = groups.size(); g < size; g++) {
                var group = (Cluster) clusters[g];
                addInt(digest, group.topology.nodes);
                for (int i = 0; i < group.topology.nodes; i++) addInt(digest, group.members[i]);
                addInt(digest, group.topology.links.length);
                for (long link : group.topology.links) {
                    addInt(digest, (int) (link >> 32));
                    addInt(digest, (int) link);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void addInt(MessageDigest digest, int value) {
        digest.update((byte) (value >>> 24));
        digest.update((byte) (value >>> 16));
        digest.update((byte) (value >>> 8));
        digest.update((byte) value);
    }

    private static long pair(int a, int b) {
        return (long) a << 32 | (b & 0xffffffffL);
    }

    private static final class Topology {
        private final int nodes;
        private final long[] links;
        private final int hash;

        private Topology(int nodes, long[] links) {
            this.nodes = nodes;
            this.links = links;
            this.hash = 31 * nodes + Arrays.hashCode(links);
        }

        @Override
        public int hashCode() { return hash; }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof Topology other && nodes == other.nodes && Arrays.equals(links, other.links);
        }

        int[][] neighbors() {
            int[] degree = new int[nodes];
            for (long link : links) {
                degree[(int) (link >> 32)]++;
                degree[(int) link]++;
            }
            int[][] neighbors = new int[nodes][];
            for (int i = 0; i < nodes; i++) neighbors[i] = new int[degree[i]];
            int[] cursor = new int[nodes];
            for (long link : links) {
                int a = (int) (link >> 32), b = (int) link;
                neighbors[a][cursor[a]++] = b;
                neighbors[b][cursor[b]++] = a;
            }
            return neighbors;
        }

        boolean checkCrossings() { return nodes + (long) links.length <= 192; }

        int weight() { return nodes * 2 + links.length + 8; }
    }

    private record Geometry(Topology topology, double[] x, double[] y, double width, double height) { }
    private record PackedChart(double[] x, double[] y, int weight) { }

    private static final class Cluster {
        private final int[] members;
        private final Topology topology;
        private Geometry geometry;

        private Cluster(int[] members, Topology topology) {
            this.members = members;
            this.topology = topology;
        }

        int columns() { return (int) Math.ceil(geometry.width / GAP) + 1; }

        void place(int column, double top, StarmapChart.Node[] nodes) {
            for (int i = 0; i < topology.nodes; i++) {
                var node = nodes[members[i]];
                node.x = column * (double) GAP + geometry.x[i];
                node.y = top + geometry.y[i];
            }
        }
    }

    private boolean[] restoreNodes(StarmapChart.Node[] nodes, Occupied occupied) {
        boolean[] retained = new boolean[nodes.length];
        if (previous.isEmpty()) return retained;
        var removed = new Object2ObjectOpenHashMap<>(previous);
        var added = new ObjectArrayList<StarmapChart.Node>();
        for (var node : nodes) {
            if (removed.remove(node.id) == null) added.add(node);
        }
        var replacements = replacements(removed.values(), added);
        for (int i = 0; i < nodes.length; i++) {
            var node = nodes[i];
            var old = previous.get(node.id);
            if (old == null) old = replacements.get(node.id);
            if (old == null) continue;
            retained[i] = true;
            node.x = old.x;
            node.y = old.y;
            occupied.add(node);
        }
        return retained;
    }

    private static Object2ObjectOpenHashMap<StarmapChart.NodeId, StarmapChart.Node> replacements(
        Collection<StarmapChart.Node> removed, ObjectArrayList<StarmapChart.Node> added) {
        var result = new Object2ObjectOpenHashMap<StarmapChart.NodeId, StarmapChart.Node>();
        var byDefinition = new Object2ObjectOpenHashMap<AEKey, ObjectArrayList<StarmapChart.Node>>();
        var anchors = new Int2ObjectOpenHashMap<StarmapChart.Node>();
        for (var old : removed) {
            if (!old.material() && !old.inactive()) anchors.put(old.layoutId == 0 ? old.rowId : old.layoutId, old);
            if (!old.material()) byDefinition.computeIfAbsent(old.definition(), ignored -> new ObjectArrayList<>()).add(old);
        }
        var used = new ReferenceOpenHashSet<StarmapChart.Node>();
        Object[] additions = added.elements();
        int size = added.size();
        for (int i = 0; i < size; i++) {
            var node = (StarmapChart.Node) additions[i];
            var anchor = node.layoutId == 0 ? null : anchors.remove(node.layoutId);
            if (anchor != null) {
                node.layoutName = anchor.layoutName;
                used.add(anchor);
                result.put(node.id, anchor);
            }
        }
        for (int i = 0; i < size; i++) {
            var node = (StarmapChart.Node) additions[i];
            if (result.containsKey(node.id)) continue;
            var candidates = node.material() ? null : byDefinition.get(node.definition());
            if (candidates == null) continue;
            while (!candidates.isEmpty() && used.contains(candidates.getLast())) candidates.removeLast();
            if (candidates.isEmpty()) continue;
            var old = candidates.remove(candidates.size() - 1);
            used.add(old);
            result.put(node.id, old);
        }
        var byItem = new Object2ObjectOpenHashMap<AEKey, StarmapChart.Node>();
        for (var old : removed) {
            if (!used.contains(old)) byItem.put(old.item(), byItem.containsKey(old.item()) ? null : old);
        }
        var counts = new Object2IntOpenHashMap<AEKey>();
        for (int i = 0; i < size; i++) {
            var node = (StarmapChart.Node) additions[i];
            if (!result.containsKey(node.id)) counts.addTo(node.item(), 1);
        }
        for (int i = 0; i < size; i++) {
            var node = (StarmapChart.Node) additions[i];
            if (!result.containsKey(node.id) && counts.getInt(node.item()) == 1 && byItem.get(node.item()) != null) {
                result.put(node.id, byItem.get(node.item()));
            }
        }
        return result;
    }

    private static final class Occupied {
        private final Long2ObjectOpenHashMap<ObjectArrayList<StarmapChart.Node>> cells = new Long2ObjectOpenHashMap<>();

        void add(StarmapChart.Node node, ReferenceOpenHashSet<StarmapChart.Node> resized) {
            // A conservative nearest-neighbour distance remains valid when a neighbour is removed.
            int reach = 3;
            node.clearance = reach * SPACING;
            int cx = cell(node.x), cy = cell(node.y);
            for (int u = cx - reach; u <= cx + reach; u++) {
                for (int v = cy - reach; v <= cy + reach; v++) {
                    var bucket = cells.get(pair(u, v));
                    if (bucket == null) continue;
                    Object[] occupants = bucket.elements();
                    for (int i = 0; i < bucket.size(); i++) {
                        var other = (StarmapChart.Node) occupants[i];
                        double distance = Math.hypot(node.x - other.x, node.y - other.y);
                        node.clearance = Math.min(node.clearance, distance);
                        if (distance < other.clearance) {
                            other.clearance = distance;
                            resized.add(other);
                        }
                    }
                }
            }
            add(node);
        }

        void add(StarmapChart.Node node) {
            cells.computeIfAbsent(pair(cell(node.x), cell(node.y)), unused -> new ObjectArrayList<>()).add(node);
        }

        void remove(StarmapChart.Node node) {
            long key = pair(cell(node.x), cell(node.y));
            var bucket = cells.get(key);
            bucket.remove(node);
            if (bucket.isEmpty()) cells.remove(key);
        }

        StarmapChart.MapPoint freePointNear(StarmapChart.MapPoint center) {
            if (hasRoom(center.x(), center.y())) return center;
            for (int ring = 1; ; ring++) {
                int samples = 8 * ring;
                for (int i = 0; i < samples; i++) {
                    double angle = 2 * Math.PI * i / samples;
                    double x = center.x() + SPACING * ring * Math.cos(angle);
                    double y = center.y() + SPACING * ring * Math.sin(angle);
                    if (hasRoom(x, y)) return new StarmapChart.MapPoint(x, y);
                }
            }
        }

        boolean hasRoom(double x, double y) {
            int cx = cell(x), cy = cell(y);
            for (int col = cx - 1; col <= cx + 1; col++) {
                for (int row = cy - 1; row <= cy + 1; row++) {
                    var bucket = cells.get(pair(col, row));
                    if (bucket == null) continue;
                    Object[] occupants = bucket.elements();
                    for (int i = 0, size = bucket.size(); i < size; i++) {
                        var node = (StarmapChart.Node) occupants[i];
                        if (square(node.x - x) + square(node.y - y) < square(SPACING)) return false;
                    }
                }
            }
            return true;
        }

        private static int cell(double p) {
            return (int) Math.floor(p / SPACING);
        }
    }

    private void attachLargeComponent(Cluster group, StarmapChart.Node[] nodes, boolean[] retained,
                                      Occupied occupied, int anchors) {
        var shape = geometry(group.topology);
        double offsetX = 0, offsetY = 0;
        for (int i = 0; i < group.topology.nodes; i++) {
            int member = group.members[i];
            if (retained[member]) {
                offsetX += nodes[member].x - shape.x[i];
                offsetY += nodes[member].y - shape.y[i];
            }
        }
        offsetX /= anchors;
        offsetY /= anchors;
        for (int i = 0; i < group.topology.nodes; i++) {
            int member = group.members[i];
            if (retained[member]) continue;
            var node = nodes[member];
            var point = occupied.freePointNear(new StarmapChart.MapPoint(shape.x[i] + offsetX, shape.y[i] + offsetY));
            node.x = point.x();
            node.y = point.y();
            occupied.add(node);
        }
    }

    private static void extend(Cluster group, StarmapChart.Node[] ordered, boolean[] retained, Occupied occupied) {
        int n = group.topology.nodes;
        double[] x = new double[n], y = new double[n];
        Arrays.fill(x, Double.NaN);
        var queue = new IntArrayList(n);
        for (int i = 0; i < n; i++) {
            int member = group.members[i];
            if (retained[member]) {
                var node = ordered[member];
                x[i] = node.x;
                y[i] = node.y;
                queue.add(i);
            }
        }
        int[][] neighbors = group.topology.neighbors();
        for (int head = 0; head < queue.size(); head++) {
            for (int i : neighbors[queue.getInt(head)]) {
                if (!Double.isNaN(x[i])) continue;
                double cx = 0, cy = 0;
                int anchors = 0;
                for (int j : neighbors[i]) {
                    if (Double.isNaN(x[j])) continue;
                    cx += x[j];
                    cy += y[j];
                    anchors++;
                }
                cx /= anchors;
                cy /= anchors;
                double best = Double.POSITIVE_INFINITY;
                var node = ordered[group.members[i]];
                for (int ring = 0; ring <= 1 || !Double.isFinite(best); ring++) {
                    double radius = ring * (double) LINK_LENGTH;
                    int samples = ring == 0 ? 1 : 16;
                    for (int k = 0; k < samples; k++) {
                        double angle = i * 2.399963229728653 + k * (2 * Math.PI / samples);
                        double px = cx + radius * Math.cos(angle), py = cy + radius * Math.sin(angle);
                        if (!occupied.hasRoom(px, py)) continue;
                        double cost = placementCost(i, px, py, x, y, neighbors[i], group.topology);
                        if (cost < best) {
                            best = cost;
                            node.x = px;
                            node.y = py;
                        }
                    }
                }
                x[i] = node.x;
                y[i] = node.y;
                occupied.add(node);
                queue.add(i);
            }
        }
    }

    private static final class Skyline {
        private double[] heights = new double[8];

        double top(int column, int span) {
            double y = 0;
            int end = Math.min(column + span, heights.length);
            for (int i = column; i < end; i++) y = Math.max(y, heights[i]);
            return y;
        }

        void reserve(int column, int end, double bottom) {
            if (end > heights.length) heights = Arrays.copyOf(heights, Math.max(end, heights.length * 2));
            for (int i = column; i < end; i++) {
                heights[i] = Math.max(heights[i], bottom);
            }
        }

        int findColumn(int total, int span) {
            int best = 0;
            double height = top(0, span);
            for (int i = 1; height > 0 && i <= total - span; i++) {
                double candidate = top(i, span);
                if (candidate < height) {
                    best = i;
                    height = candidate;
                }
            }
            return best;
        }
    }

    private Geometry geometry(Topology topology) {
        synchronized (GEOMETRIES) {
            var cached = GEOMETRIES.getAndMoveToLast(topology);
            if (cached != null) return cached;
        }
        var result = pathGeometry(topology);
        if (result == null) result = solve(topology);
        int weight = topology.weight();
        if (weight <= CACHE_BUDGET) {
            synchronized (GEOMETRIES) {
                if (GEOMETRIES.containsKey(topology)) return result;
                while (cachedWeight + weight > CACHE_BUDGET) {
                    cachedWeight -= GEOMETRIES.removeFirst().topology.weight();
                }
                GEOMETRIES.put(topology, result);
                cachedWeight += weight;
            }
        }
        return result;
    }

    private Geometry pathGeometry(Topology topology) {
        int n = topology.nodes;
        if (n < 4 || topology.links.length != n - 1) return null;
        var neighbors = topology.neighbors();
        int start = -1;
        for (int i = 0; i < n; i++) {
            if (neighbors[i].length > 2) return null;
            if (start < 0 && neighbors[i].length == 1) start = i;
        }
        if (start < 0) return null;
        var links = new long[n - 1];
        for (int i = 0; i < links.length; i++) links[i] = pair(i, i + 1);
        if (Arrays.equals(links, topology.links)) return null;
        var path = geometry(new Topology(n, links));
        var x = new double[n];
        var y = new double[n];
        int previous = -1, current = start;
        for (int i = 0; i < n; i++) {
            x[current] = path.x[i];
            y[current] = path.y[i];
            if (i + 1 < n) {
                int next = neighbors[current][0] == previous ? neighbors[current][1] : neighbors[current][0];
                previous = current;
                current = next;
            }
        }
        return new Geometry(topology, x, y, path.width, path.height);
    }

    /** Breadth-first placement on a continuous grid path keeps long production chains local even at low iteration budgets. */
    private static void seed(int[][] neighbors, double[] x, double[] y) {
        int n = neighbors.length;
        int start = 0;
        for (int i = 1; i < n; i++) {
            if (neighbors[i].length < neighbors[start].length) start = i;
        }
        int side = 1;
        while ((long) side * side < n) side *= 2;
        int[] queue = new int[n];
        boolean[] seen = new boolean[n];
        seen[start] = true;
        queue[0] = start;
        int tail = 1;
        for (int rank = 0; rank < tail; rank++) {
            int i = queue[rank];
            int u = 0, v = 0, index = rank;
            for (int size = 1; size < side; size *= 2) {
                int rx = (index >>> 1) & 1, ry = (index ^ rx) & 1;
                if (ry == 0) {
                    if (rx == 1) { u = size - 1 - u; v = size - 1 - v; }
                    int swap = u; u = v; v = swap;
                }
                u += size * rx;
                v += size * ry;
                index >>>= 2;
            }
            double jitter = rank * 2.399963229728653;
            x[i] = (u * .94 - v * .34) * LINK_LENGTH + Math.sin(jitter) * 5;
            y[i] = (u * .34 + v * .94) * LINK_LENGTH + Math.cos(jitter) * 5;
            for (int neighbor : neighbors[i]) {
                if (!seen[neighbor]) {
                    seen[neighbor] = true;
                    queue[tail++] = neighbor;
                }
            }
        }
        for (int i = 0; i < n; i++) {
            if (neighbors[i].length < 4) continue;
            double sumX = 0, sumY = 0;
            for (int neighbor : neighbors[i]) {
                sumX += x[neighbor];
                sumY += y[neighbor];
            }
            x[i] = sumX / neighbors[i].length;
            y[i] = sumY / neighbors[i].length;
        }
    }

    private static void spreadBranches(int[][] neighbors, double[] x, double[] y) {
        int n = neighbors.length;
        int[] seen = new int[n], depths = new int[n];
        // Nearby branches need more room than the two endpoints of a single recipe link.
        int[] queue = new int[Math.min(n, 32)];
        for (int pass = 0; pass < 32; pass++) {
            Arrays.fill(seen, -1);
            for (int index = 0; index < n; index++) {
                int i = pass % 2 == 0 ? index : n - index - 1;
                queue[0] = i;
                depths[i] = 0;
                seen[i] = i;
                int tail = 1;
                for (int head = 0; head < tail && tail < queue.length; head++) {
                    int parent = queue[head];
                    int depth = depths[parent] + 1;
                    if (depth > 4) break;
                    for (int j : neighbors[parent]) {
                        if (tail == queue.length) break;
                        if (seen[j] == i) continue;
                        seen[j] = i;
                        depths[j] = depth;
                        queue[tail++] = j;
                        double dx = x[j] - x[i], dy = y[j] - y[i];
                        double distance = Math.hypot(dx, dy);
                        if (distance < 1e-6) continue;
                        double target = LINK_LENGTH * (1 + .72 * (depth - 1));
                        double force = Math.clamp((distance - target) / (depth * depth), -25, 25) * .22 / distance;
                        x[i] += dx * force;
                        y[i] += dy * force;
                        x[j] -= dx * force;
                        y[j] -= dy * force;
                    }
                }
            }
        }
    }

    private static double square(double value) {
        return value * value;
    }

    private static double clearancePenalty(double px, double py, double ax, double ay, double bx, double by) {
        double dx = bx - ax, dy = by - ay;
        double lengthSq = dx * dx + dy * dy;
        double along = (px - ax) * dx + (py - ay) * dy;
        if (along <= 0 || along >= lengthSq) return 0;
        double distance = Math.abs(dx * (py - ay) - dy * (px - ax)) / Math.sqrt(lengthSq);
        return 6 * square(Math.max(0, LINE_CLEARANCE - distance));
    }

    private static double side(double ax, double ay, double bx, double by, double px, double py) {
        return (bx - ax) * (py - ay) - (by - ay) * (px - ax);
    }

    private static double placementCost(int i, double px, double py, double[] x, double[] y,
                                        int[] neighbors, Topology topology) {
        double cost = 0;
        for (int j : neighbors) {
            if (!Double.isNaN(x[j])) cost += square(Math.hypot(px - x[j], py - y[j]) - LINK_LENGTH);
        }
        if (!topology.checkCrossings()) return cost;
        for (int j = 0; j < x.length; j++) {
            if (j != i && !Double.isNaN(x[j])) cost += 20 * square(Math.max(0, SPACING - Math.hypot(px - x[j], py - y[j])));
        }
        for (int j : neighbors) {
            if (Double.isNaN(x[j])) continue;
            for (int other = 0; other < x.length; other++) {
                if (other != i && other != j && !Double.isNaN(x[other])) cost += clearancePenalty(x[other], y[other], px, py, x[j], y[j]);
            }
        }
        for (long link : topology.links) {
            int a = (int) (link >> 32), b = (int) link;
            if (a == i || b == i || Double.isNaN(x[a]) || Double.isNaN(x[b])) continue;
            cost += clearancePenalty(px, py, x[a], y[a], x[b], y[b]);
            double nodeSide = side(x[a], y[a], x[b], y[b], px, py);
            for (int j : neighbors) {
                if (j == a || j == b) continue;
                if (nodeSide * side(x[a], y[a], x[b], y[b], x[j], y[j]) < 0
                    && side(px, py, x[j], y[j], x[a], y[a]) * side(px, py, x[j], y[j], x[b], y[b]) < 0) {
                    cost += LINK_LENGTH * LINK_LENGTH;
                }
            }
        }
        return cost;
    }

    private static void untangle(Topology topology, int[][] neighbors, double[] x, double[] y) {
        int n = topology.nodes;
        // Each sweep tests O((n + m)^2) geometric pairs on the client thread.
        if (n < 3 || !topology.checkCrossings()) return;
        for (int pass = 0; pass < 9; pass++) {
            double step = (double) LINK_LENGTH / (1 << (pass / 2));
            for (int index = 0; index < n; index++) {
                int i = pass % 2 == 0 ? index : n - 1 - index;
                double ox = x[i], oy = y[i], bestX = ox, bestY = oy;
                double best = placementCost(i, ox, oy, x, y, neighbors[i], topology);
                for (int direction = 0; direction < 8; direction++) {
                    double angle = direction * Math.PI / 4;
                    double px = ox + Math.cos(angle) * step, py = oy + Math.sin(angle) * step;
                    double cost = placementCost(i, px, py, x, y, neighbors[i], topology);
                    if (cost < best) {
                        best = cost;
                        bestX = px;
                        bestY = py;
                    }
                }
                x[i] = bestX;
                y[i] = bestY;
            }
        }
    }

    private static boolean separateNodes(double[] x, double[] y, Long2IntOpenHashMap cells, int[] next) {
        boolean overlapping = false;
        cells.clear();
        for (int i = 0; i < x.length; i++) {
            int cx = (int) Math.floor(x[i] / SPACING), cy = (int) Math.floor(y[i] / SPACING);
            for (int u = cx - 1; u <= cx + 1; u++) {
                for (int v = cy - 1; v <= cy + 1; v++) {
                    for (int j = cells.get(pair(u, v)); j >= 0; j = next[j]) {
                        double dx = x[j] - x[i], dy = y[j] - y[i];
                        double squared = dx * dx + dy * dy;
                        if (squared >= SPACING * SPACING) continue;
                        if (squared < 1e-12) { dx = 1e-6; dy = 0; squared = 1e-12; }
                        overlapping |= squared < square(SPACING - .25);
                        double scale = .5 * (SPACING / Math.sqrt(squared) - 1);
                        x[j] += dx * scale;
                        y[j] += dy * scale;
                        x[i] -= dx * scale;
                        y[i] -= dy * scale;
                    }
                }
            }
            next[i] = cells.put(pair((int) Math.floor(x[i] / SPACING), (int) Math.floor(y[i] / SPACING)), i);
        }
        return overlapping;
    }

    private static void relaxLarge(Topology topology, int[][] neighbors, double[] x, double[] y) {
        int n = x.length;
        var repulsion = new StarmapRepulsion(x, y);
        double[] fx = new double[n], fy = new double[n];
        int passes = n <= 2000 ? 80 : 40;
        for (int pass = 0; pass < passes; pass++) {
            Arrays.fill(fx, 0);
            Arrays.fill(fy, 0);
            repulsion.apply(fx, fy, 240);
            for (long link : topology.links) {
                int a = (int) (link >> 32), b = (int) link;
                double dx = x[b] - x[a], dy = y[b] - y[a];
                double length = Math.max(1, Math.hypot(dx, dy));
                double pull = .65 * (1 - LINK_LENGTH / length)
                    / Math.sqrt(Math.max(neighbors[a].length, neighbors[b].length));
                fx[a] += dx * pull;
                fy[a] += dy * pull;
                fx[b] -= dx * pull;
                fy[b] -= dy * pull;
            }
            double limit = 2 + LINK_LENGTH * (1 - pass / (double) passes);
            for (int i = 0; i < n; i++) {
                double dx = fx[i] - .025 * x[i], dy = fy[i] - .025 * y[i];
                double step = Math.min(.65, limit / Math.max(1, Math.hypot(dx, dy)));
                x[i] += dx * step;
                y[i] += dy * step;
            }
        }
    }

    // Freeze accepted positions so resolving one collision cannot create another behind the sweep.
    private static void enforceSpacing(double[] x, double[] y, Long2IntOpenHashMap cells, int[] next) {
        cells.clear();
        for (int i = 0; i < x.length; i++) {
            double ox = x[i], oy = y[i];
            for (int ring = 1; !hasRoom(x, y, x[i], y[i], cells, next); ring++) {
                double radius = ring * (SPACING * .25);
                int samples = 6 * ring;
                for (int k = 0; k < samples; k++) {
                    double angle = i * 2.399963229728653 + k * (2 * Math.PI / samples);
                    x[i] = ox + radius * Math.cos(angle);
                    y[i] = oy + radius * Math.sin(angle);
                    if (hasRoom(x, y, x[i], y[i], cells, next)) break;
                }
            }
            next[i] = cells.put(pair(Occupied.cell(x[i]), Occupied.cell(y[i])), i);
        }
    }

    private static boolean hasRoom(double[] x, double[] y, double px, double py, Long2IntOpenHashMap cells, int[] next) {
        int cx = Occupied.cell(px), cy = Occupied.cell(py);
        for (int u = cx - 1; u <= cx + 1; u++) {
            for (int v = cy - 1; v <= cy + 1; v++) {
                for (int j = cells.get(pair(u, v)); j >= 0; j = next[j]) {
                    if (square(x[j] - px) + square(y[j] - py) < square(SPACING)) return false;
                }
            }
        }
        return true;
    }

    private Geometry solve(Topology topology) {
        int n = topology.nodes;
        double[] x = new double[n], y = new double[n];
        if (n == 1) return new Geometry(topology, x, y, 0, 0);
        int[][] neighbors = topology.neighbors();
        seed(neighbors, x, y);
        var cells = new Long2IntOpenHashMap(n);
        cells.defaultReturnValue(-1);
        int[] next = new int[n];
        if (n > 96) {
            if (gpu == null || n < 512 || !gpu.solve(neighbors, x, y)) relaxLarge(topology, neighbors, x, y);
        } else {
            spreadBranches(neighbors, x, y);
            for (int iteration = 0; iteration < 96; iteration++) {
                for (long link : topology.links) {
                    int a = (int) (link >> 32), b = (int) link;
                    double dx = x[b] - x[a], dy = y[b] - y[a];
                    double distance = Math.hypot(dx, dy);
                    if (distance < 1e-6) continue;
                    double move = Math.clamp((distance - LINK_LENGTH) * .26, -5, 7) / distance;
                    double share = (double) neighbors[b].length / (neighbors[a].length + neighbors[b].length);
                    x[a] += dx * move * share;
                    y[a] += dy * move * share;
                    x[b] -= dx * move * (1 - share);
                    y[b] -= dy * move * (1 - share);
                }
                separateNodes(x, y, cells, next);
            }
            untangle(topology, neighbors, x, y);
            for (int pass = 0; pass < 12; pass++) {
                if (!separateNodes(x, y, cells, next)) break;
            }
        }
        enforceSpacing(x, y, cells, next);
        double minX = x[0], minY = y[0], maxX = minX, maxY = minY;
        for (int i = 1; i < n; i++) {
            minX = Math.min(minX, x[i]); maxX = Math.max(maxX, x[i]);
            minY = Math.min(minY, y[i]); maxY = Math.max(maxY, y[i]);
        }
        for (int i = 0; i < n; i++) {
            x[i] -= minX;
            y[i] -= minY;
        }
        return new Geometry(topology, x, y, maxX - minX, maxY - minY);
    }
}
