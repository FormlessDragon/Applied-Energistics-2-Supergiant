package ae2.client.gui.starmap;

import ae2.util.ListIteration;
import com.google.common.hash.Hashing;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntMaps;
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
    static final int SPACING = 48;
    private static final int GAP = 64;
    private static final int LINK_LENGTH = 62;
    private static final int LINE_CLEARANCE = 27;
    private static final int CACHE_BUDGET = 96 * 1024;
    private static final Object2ObjectLinkedOpenHashMap<Topology, Geometry> GEOMETRIES = new Object2ObjectLinkedOpenHashMap<>();
    private static final Object2ObjectLinkedOpenHashMap<String, PackedChart> PACKINGS = new Object2ObjectLinkedOpenHashMap<>();
    private static int cachedWeight;
    private static int packedWeight;
    final ReferenceOpenHashSet<StarmapChart.Node> resized = new ReferenceOpenHashSet<>();
    private final Object2ObjectOpenHashMap<StarmapChart.NodeId, StarmapChart.Node> previous = new Object2ObjectOpenHashMap<>();
    private final Occupied occupied = new Occupied();
    private double sumX, sumY;
    private long signature;

    @SuppressWarnings("UnstableApiUsage")
    private static long positionHash(StarmapChart.Node node) {
        return Hashing.murmur3_128().newHasher().putInt(node.layoutName.hashCode()).putInt(node.id.kind())
                      .putLong(Math.round(node.x * 1024)).putLong(Math.round(node.y * 1024)).hash().asLong();
    }

    static boolean remoteLink(StarmapChart.Node a, StarmapChart.Node b, int nodes) {
        double reach = Math.max(8 * LINK_LENGTH, 2d * SPACING * Math.sqrt(nodes));
        return square(a.x - b.x) + square(a.y - b.y) > reach * reach;
    }

    private static int root(int[] parents, int i) {
        while (parents[i] != i) {
            parents[i] = parents[parents[i]];
            i = parents[i];
        }
        return i;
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

    private static Object2ObjectOpenHashMap<StarmapChart.NodeId, StarmapChart.Node> replacements(
        Collection<StarmapChart.Node> removed, ObjectArrayList<StarmapChart.Node> added) {
        var result = new Object2ObjectOpenHashMap<StarmapChart.NodeId, StarmapChart.Node>();
        var anchors = new Int2ObjectOpenHashMap<StarmapChart.Node>();
        for (var old : removed) {
            if (old.rowId != 0) anchors.put(old.rowId, old);
            if (old.layoutId != 0) anchors.put(old.layoutId, old);
        }
        Object[] additions = added.elements();
        for (int i = 0, size = added.size(); i < size; i++) {
            var node = (StarmapChart.Node) additions[i];
            if (node.layoutId == 0) continue;
            var anchor = anchors.get(node.layoutId);
            if (anchor != null) {
                result.put(node.id, anchor);
                anchors.remove(anchor.rowId);
                anchors.remove(anchor.layoutId);
            }
        }
        return result;
    }

    private static void extend(Cluster group, StarmapChart.Node[] ordered, boolean[] retained, Occupied occupied) {
        int n = group.topology.nodes;
        double[] x = new double[n], y = new double[n];
        Arrays.fill(x, Double.NaN);
        int[] queue = new int[n];
        int tail = 0;
        for (int i = 0; i < n; i++) {
            int member = group.members[i];
            if (retained[member]) {
                var node = ordered[member];
                x[i] = node.x;
                y[i] = node.y;
                queue[tail++] = i;
            }
        }
        int[][] neighbors = group.topology.neighbors();
        for (int head = 0; head < tail; head++) {
            for (int i : neighbors[queue[head]]) {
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
                queue[tail++] = i;
            }
        }
    }

    /**
     * Breadth-first placement on a continuous grid path keeps long production chains local even at low iteration budgets.
     */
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
        int nextFamily = 0;
        for (int rank = 0; rank < n; rank++) {
            if (rank == tail) {
                while (seen[nextFamily]) nextFamily++;
                seen[nextFamily] = true;
                queue[tail++] = nextFamily;
            }
            int i = queue[rank];
            placeOnCurve(i, rank, side, x, y);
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

    private static void placeOnCurve(int i, int rank, int side, double[] x, double[] y) {
        int u = 0, v = 0, index = rank;
        for (int size = 1; size < side; size *= 2) {
            int rx = (index >>> 1) & 1, ry = (index ^ rx) & 1;
            if (ry == 0) {
                if (rx == 1) {
                    u = size - 1 - u;
                    v = size - 1 - v;
                }
                int swap = u;
                u = v;
                v = swap;
            }
            u += size * rx;
            v += size * ry;
            index >>>= 2;
        }
        double jitter = rank * 2.399963229728653;
        x[i] = (u * .94 - v * .34) * LINK_LENGTH + Math.sin(jitter) * 5;
        y[i] = (u * .34 + v * .94) * LINK_LENGTH + Math.cos(jitter) * 5;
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
            if (j != i && !Double.isNaN(x[j]))
                cost += 20 * square(Math.max(0, SPACING - Math.hypot(px - x[j], py - y[j])));
        }
        for (int j : neighbors) {
            if (Double.isNaN(x[j])) continue;
            for (int other = 0; other < x.length; other++) {
                if (other != i && other != j && !Double.isNaN(x[other]))
                    cost += clearancePenalty(x[other], y[other], px, py, x[j], y[j]);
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
            @SuppressWarnings("IntegerDivisionInFloatingPointContext")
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
                        if (squared < 1e-12) {
                            dx = 1e-6;
                            dy = 0;
                            squared = 1e-12;
                        }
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

    private static void arrangeFamilies(int[][] neighbors, double[] x, double[] y) {
        var levels = new ObjectArrayList<Level>();
        int[] mass = new int[x.length];
        Arrays.fill(mass, 1);
        while (neighbors.length > 32) {
            int n = neighbors.length;
            int[] parent = new int[n];
            Arrays.fill(parent, -1);
            int groups = 0;
            for (int i = 0; i < n; i++) {
                if (parent[i] >= 0) continue;
                int partner = -1;
                for (int other : neighbors[i]) {
                    if (parent[other] < 0 && (partner < 0 || neighbors[other].length < neighbors[partner].length))
                        partner = other;
                }
                if (partner < 0) continue;
                parent[i] = parent[partner] = groups++;
            }
            int unmatched = -1;
            for (int i = 0; i < n; i++) {
                if (parent[i] >= 0) continue;
                if (unmatched < 0) unmatched = i;
                else {
                    parent[i] = parent[unmatched] = groups++;
                    unmatched = -1;
                }
            }
            if (unmatched >= 0) parent[unmatched] = groups++;
            levels.add(new Level(neighbors, mass, parent));
            var edges = new LongOpenHashSet();
            int[] degree = new int[groups], coarseMass = new int[groups];
            for (int i = 0; i < n; i++) {
                int a = parent[i];
                coarseMass[a] += mass[i];
                for (int j : neighbors[i]) {
                    int b = parent[j];
                    if (a < b && edges.add(pair(a, b))) {
                        degree[a]++;
                        degree[b]++;
                    }
                }
            }
            int[][] coarse = new int[groups][];
            for (int i = 0; i < groups; i++) coarse[i] = new int[degree[i]];
            Arrays.fill(degree, 0);
            for (long edge : edges) {
                int a = (int) (edge >>> 32), b = (int) edge;
                coarse[a][degree[a]++] = b;
                coarse[b][degree[b]++] = a;
            }
            for (var adjacent : coarse) Arrays.sort(adjacent);
            neighbors = coarse;
            mass = coarseMass;
        }
        double[] px = new double[mass.length], py = new double[mass.length];
        double scale = LINK_LENGTH * Math.sqrt((double) x.length / mass.length);
        for (int i = 0; i < px.length; i++) {
            double angle = i * 2.399963229728653 + .4 * Math.sin(HashCommon.mix(i));
            double radius = scale * Math.sqrt(i);
            px[i] = radius * Math.cos(angle);
            py[i] = radius * Math.sin(angle);
        }
        refineFamilies(neighbors, mass, px, py, 32);
        for (int level = levels.size() - 1; level >= 0; level--) {
            var fine = levels.get(level);
            double[] fx = new double[fine.mass.length], fy = new double[fine.mass.length];
            boolean[] first = new boolean[mass.length];
            for (int i = 0; i < fx.length; i++) {
                int parent = fine.parent[i];
                double angle = Integer.toUnsignedLong(HashCommon.mix(parent ^ level * 0x9e3779b9)) * (2 * Math.PI / 4294967296d);
                double radius = LINK_LENGTH * .38 * Math.sqrt(fine.mass[i]);
                double direction = first[parent] ? -1 : 1;
                first[parent] = true;
                fx[i] = px[parent] + direction * radius * Math.cos(angle);
                fy[i] = py[parent] + direction * radius * Math.sin(angle);
            }
            px = fx;
            py = fy;
            mass = fine.mass;
            refineFamilies(fine.neighbors, mass, px, py, 12);
        }
        System.arraycopy(px, 0, x, 0, x.length);
        System.arraycopy(py, 0, y, 0, y.length);
        double cell = LINK_LENGTH * 4d;
        var density = new Long2IntOpenHashMap(x.length);
        int peak = 1;
        for (int i = 0; i < x.length; i++) {
            long key = pair((int) Math.floor(x[i] / cell), (int) Math.floor(y[i] / cell));
            peak = Math.max(peak, density.addTo(key, 1) + 1);
        }
        double expansion = Math.max(1, Math.sqrt(peak / 10d));
        for (int i = 0; i < x.length; i++) {
            x[i] *= expansion;
            y[i] *= expansion;
        }
        enforceSpacing(x, y, new int[x.length]);
    }

    private static void refineFamilies(int[][] neighbors, int[] mass, double[] x, double[] y, int passes) {
        int n = x.length;
        double[] radius = new double[n], dx = new double[n], dy = new double[n];
        double cellSize = 0;
        for (int i = 0; i < n; i++) {
            radius[i] = LINK_LENGTH * .56 * Math.sqrt(mass[i]);
            cellSize = Math.max(cellSize, 2 * radius[i]);
        }
        int[] next = new int[n];
        var cells = new Long2IntOpenHashMap(n);
        cells.defaultReturnValue(-1);
        for (int pass = 0; pass < passes; pass++) {
            Arrays.fill(dx, 0);
            Arrays.fill(dy, 0);
            cells.clear();
            for (int i = 0; i < n; i++) {
                int col = (int) Math.floor(x[i] / cellSize), row = (int) Math.floor(y[i] / cellSize);
                for (int u = col - 1; u <= col + 1; u++) {
                    for (int v = row - 1; v <= row + 1; v++) {
                        for (int j = cells.get(pair(u, v)); j >= 0; j = next[j]) {
                            double vx = x[i] - x[j], vy = y[i] - y[j];
                            double distance = Math.hypot(vx, vy), reach = radius[i] + radius[j];
                            if (distance >= reach) continue;
                            if (distance < 1e-6) {
                                vx = 1e-6;
                                vy = 0;
                                distance = 1e-6;
                            }
                            double force = (reach - distance) * .48 / distance;
                            dx[i] += vx * force;
                            dy[i] += vy * force;
                            dx[j] -= vx * force;
                            dy[j] -= vy * force;
                        }
                    }
                }
                next[i] = cells.put(pair(col, row), i);
            }
            for (int i = 0; i < n; i++) {
                for (int j : neighbors[i]) {
                    if (i >= j) continue;
                    double vx = x[j] - x[i], vy = y[j] - y[i];
                    double distance = Math.hypot(vx, vy);
                    if (distance < 1e-6) continue;
                    double force = .16 * (distance - 1.3 * (radius[i] + radius[j])) / distance
                        / Math.sqrt(Math.max(neighbors[i].length, neighbors[j].length));
                    dx[i] += vx * force;
                    dy[i] += vy * force;
                    dx[j] -= vx * force;
                    dy[j] -= vy * force;
                }
            }
            for (int i = 0; i < n; i++) {
                double vx = dx[i] - x[i] * .002, vy = dy[i] - y[i] * .002;
                double limit = radius[i] * .45;
                double factor = Math.min(1, limit / Math.max(1e-6, Math.hypot(vx, vy)));
                x[i] += vx * factor;
                y[i] += vy * factor;
            }
        }
    }

    // Freeze accepted positions so resolving one collision cannot create another behind the sweep.
    private static void enforceSpacing(double[] x, double[] y, int[] next) {
        int[] heads = new int[HashCommon.arraySize(x.length, .5f)];
        int mask = heads.length - 1;
        for (int i = 0; i < x.length; i++) {
            double ox = x[i], oy = y[i];
            if (!hasRoom(x, y, ox, oy, heads, next)) {
                search:
                for (int ring = 1; ; ring++) {
                    double radius = ring * (SPACING * .25);
                    int samples = 6 * ring;
                    for (int k = 0; k < samples; k++) {
                        double angle = i * 2.399963229728653 + k * (2 * Math.PI / samples);
                        double px = ox + radius * Math.cos(angle), py = oy + radius * Math.sin(angle);
                        if (hasRoom(x, y, px, py, heads, next)) {
                            x[i] = px;
                            y[i] = py;
                            break search;
                        }
                    }
                }
            }
            int bucket = (HashCommon.mix(Occupied.cell(x[i])) + Occupied.cell(y[i])) & mask;
            next[i] = heads[bucket];
            heads[bucket] = i + 1;
        }
    }

    private static boolean hasRoom(double[] x, double[] y, double px, double py, int[] heads, int[] next) {
        int cx = Occupied.cell(px), cy = Occupied.cell(py), mask = heads.length - 1;
        // Aliased cells can share a bucket because the distance test always uses the actual coordinates.
        for (int col = cx - 1; col <= cx + 1; col++) {
            int base = HashCommon.mix(col) + cy;
            for (int row = -1; row <= 1; row++) {
                for (int j = heads[(base + row) & mask] - 1; j >= 0; j = next[j] - 1) {
                    if (square(x[j] - px) + square(y[j] - py) < square(SPACING)) return false;
                }
            }
        }
        return true;
    }

    private static void join(int[] parent, int[] sizes, int a, int b) {
        a = root(parent, a);
        b = root(parent, b);
        if (a == b) return;
        if (sizes[a] < sizes[b]) {
            int swap = a;
            a = b;
            b = swap;
        }
        parent[b] = a;
        sizes[a] += sizes[b];
    }

    static boolean compactRemoteGroups(long[] links, double[] x, double[] y) {
        if (links.length == 0) return false;
        double[] distances = new double[links.length];
        double longest = 0;
        for (int i = 0; i < links.length; i++) {
            int a = (int) (links[i] >>> 32), b = (int) links[i];
            distances[i] = Math.hypot(x[a] - x[b], y[a] - y[b]);
            longest = Math.max(longest, distances[i]);
        }
        int n = x.length;
        double normalReach = Math.max(8 * LINK_LENGTH, 2d * SPACING * Math.sqrt(n));
        if (longest <= normalReach) return false;
        Arrays.sort(distances);
        double localReach = 4d * LINK_LENGTH;
        double reach = Math.max(localReach, Math.min(2.5 * distances[distances.length / 2],
            normalReach));
        int[] parent = new int[n], sizes = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
            sizes[i] = 1;
        }
        for (long link : links) {
            int a = (int) (link >>> 32), b = (int) link;
            if (square(x[a] - x[b]) + square(y[a] - y[b]) > reach * reach) continue;
            join(parent, sizes, a, b);
        }
        var cells = new Long2IntOpenHashMap(n);
        cells.defaultReturnValue(-1);
        int[] spatialNext = new int[n];
        for (int i = 0; i < n; i++) {
            int col = (int) Math.floor(x[i] / localReach), row = (int) Math.floor(y[i] / localReach);
            for (int u = col - 1; u <= col + 1; u++)
                for (int v = row - 1; v <= row + 1; v++) {
                    for (int j = cells.get(pair(u, v)); j >= 0; j = spatialNext[j]) {
                        if (square(x[i] - x[j]) + square(y[i] - y[j]) <= localReach * localReach)
                            join(parent, sizes, i, j);
                    }
                }
            spatialNext[i] = cells.put(pair(col, row), i);
        }
        int core = root(parent, 0);
        double[] cx = new double[n], cy = new double[n], radius = new double[n];
        int[] members = new int[n], nextMember = new int[n];
        Arrays.fill(members, -1);
        for (int i = 0; i < n; i++) {
            int group = root(parent, i);
            cx[group] += x[i];
            cy[group] += y[i];
            nextMember[i] = members[group];
            members[group] = i;
            if (sizes[group] > sizes[core]) core = group;
        }
        for (int i = 0; i < n; i++)
            if (members[i] >= 0) {
                cx[i] /= sizes[i];
                cy[i] /= sizes[i];
            }
        for (int i = 0; i < n; i++) {
            int group = root(parent, i);
            radius[group] = Math.max(radius[group], Math.hypot(x[i] - cx[group], y[i] - cy[group]));
        }
        var remote = new IntArrayList();
        for (int group = 0; group < n; group++) {
            if (members[group] < 0 || group == core) continue;
            double limit = radius[core] + radius[group] + reach;
            if (Math.hypot(cx[group] - cx[core], cy[group] - cy[core]) > limit) remote.add(group);
        }
        if (remote.isEmpty()) return false;
        boolean[] moving = new boolean[n];
        for (int group : remote) moving[group] = true;
        int[] heads = new int[HashCommon.arraySize(n, .5f)], next = new int[n];
        int mask = heads.length - 1;
        for (int i = 0; i < n; i++) {
            if (moving[root(parent, i)]) continue;
            int bucket = (HashCommon.mix(Occupied.cell(x[i])) + Occupied.cell(y[i])) & mask;
            next[i] = heads[bucket];
            heads[bucket] = i + 1;
        }
        for (int group : remote) {
            double direction = Math.atan2(cy[group] - cy[core], cx[group] - cx[core]);
            double tx, ty;
            for (int step = 0; ; step++) {
                double angle = direction + (step % 32) * 2.399963229728653;
                double distance = radius[core] + radius[group] + LINK_LENGTH + ((double) step / 32) * (double) LINK_LENGTH;
                tx = cx[core] + Math.cos(angle) * distance - cx[group];
                ty = cy[core] + Math.sin(angle) * distance - cy[group];
                boolean room = true;
                for (int i = members[group]; i >= 0; i = nextMember[i]) {
                    if (!hasRoom(x, y, x[i] + tx, y[i] + ty, heads, next)) {
                        room = false;
                        break;
                    }
                }
                if (room) break;
            }
            for (int i = members[group]; i >= 0; i = nextMember[i]) {
                x[i] += tx;
                y[i] += ty;
                int bucket = (HashCommon.mix(Occupied.cell(x[i])) + Occupied.cell(y[i])) & mask;
                next[i] = heads[bucket];
                heads[bucket] = i + 1;
            }
        }
        return true;
    }

    long signature() {
        return signature;
    }

    Iterable<StarmapChart.Node> inView(double cx, double cy, double halfWidth, double halfHeight,
                                       Collection<StarmapChart.Node> all, ObjectArrayList<StarmapChart.Node> result) {
        int left = Occupied.cell(cx - halfWidth), right = Occupied.cell(cx + halfWidth);
        int top = Occupied.cell(cy - halfHeight), bottom = Occupied.cell(cy + halfHeight);
        if (((double) right - left + 1) * ((double) bottom - top + 1) >= all.size()) return all;
        result.clear();
        for (long col = left; col <= right; col++) {
            for (long row = top; row <= bottom; row++) {
                var occupants = occupied.cells.get(pair((int) col, (int) row));
                if (occupants != null) result.addAll(occupants);
            }
        }
        return result;
    }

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
            for (var it = pending.iterator(); it.hasNext(); ) {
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
        for (var it = pending.iterator(); it.hasNext(); ) {
            var node = it.next();
            for (var neighbors = Reference2IntMaps.fastIterator(node.adjacent); neighbors.hasNext(); ) {
                var neighbor = neighbors.next().getKey();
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
            for (var neighbors = Reference2IntMaps.fastIterator(node.adjacent); neighbors.hasNext(); ) {
                var neighbor = neighbors.next().getKey();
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
                double r = step == 0 ? 0 : ((double) (step - 1) / 16 + 1) * (double) LINK_LENGTH;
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
        var rank = new Reference2IntOpenHashMap<StarmapChart.Node>(ordered.length);
        for (int i = 0; i < ordered.length; i++) rank.put(ordered[i], i);

        boolean[] visited = new boolean[ordered.length];
        int[] localIndex = new int[ordered.length];
        var groups = new ObjectArrayList<Cluster>();
        for (int i = 0; i < ordered.length; i++) {
            if (visited[i]) continue;
            var members = new IntArrayList();
            members.add(i);
            visited[i] = true;
            int memberCount = 1;
            for (int cursor = 0; cursor < memberCount; cursor++) {
                var adjacent = ordered[members.getInt(cursor)].adjacent;
                for (var it = Reference2IntMaps.fastIterator(adjacent); it.hasNext(); ) {
                    var neighbor = it.next().getKey();
                    int j = rank.getInt(neighbor);
                    if (!visited[j]) {
                        members.add(j);
                        memberCount++;
                        visited[j] = true;
                    }
                }
            }
            members.sort(null);
            int[] memberIds = members.elements();
            for (int j = 0; j < memberCount; j++) localIndex[memberIds[j]] = j;
            var links = new LongArrayList();
            for (int j = 0; j < memberCount; j++) {
                var node = ordered[memberIds[j]];
                for (var it = Reference2IntMaps.fastIterator(node.adjacent); it.hasNext(); ) {
                    var neighbor = it.next().getKey();
                    int other = localIndex[rank.getInt(neighbor)];
                    // Adjacency counts repeated dependencies under a single key. Visit each pair only once.
                    if (j < other) links.add(node.usesInput(neighbor) ? pair(other, j) : pair(j, other));
                }
            }
            links.sort(null);
            var topology = new Topology(memberCount, links.toLongArray());
            groups.add(new Cluster(memberIds, topology));
        }

        groups.sort(Comparator.comparingInt((Cluster c) -> c.topology.nodes).reversed());
        long weight = 4L * ordered.length + 16;
        String key = weight <= CACHE_BUDGET && !groups.isEmpty() ? identity(ordered, groups) : null;
        PackedChart packed = null;
        if (key != null && previous.isEmpty()) {
            synchronized (PACKINGS) {
                packed = PACKINGS.getAndMoveToLast(key);
            }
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

    private Geometry geometry(Topology topology) {
        synchronized (GEOMETRIES) {
            var cached = GEOMETRIES.getAndMoveToLast(topology);
            if (cached != null) return cached;
        }
        var neighbors = topology.neighbors();
        var result = pathGeometry(topology, neighbors);
        if (result == null) result = solve(topology, neighbors);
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

    private Geometry pathGeometry(Topology topology, int[][] neighbors) {
        int n = topology.nodes;
        if (n < 4 || topology.links.length != n - 1) return null;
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

    boolean repairRemoteLinks(Collection<StarmapChart.Node> remote) {
        if (remote.isEmpty()) return false;
        var checked = new ReferenceOpenHashSet<StarmapChart.Node>();
        boolean changed = false;
        for (var seed : remote) {
            if (!checked.add(seed)) continue;
            var component = new ObjectArrayList<StarmapChart.Node>();
            component.add(seed);
            int n = 1;
            for (int cursor = 0; cursor < n; cursor++) {
                var adjacent = component.get(cursor).adjacent;
                for (var it = Reference2IntMaps.fastIterator(adjacent); it.hasNext(); ) {
                    var other = it.next().getKey();
                    if (checked.add(other)) {
                        component.add(other);
                        n++;
                    }
                }
            }
            component.sort(Comparator.comparing(node -> node.layoutName));
            Object[] members = component.elements();
            var rank = new Reference2IntOpenHashMap<StarmapChart.Node>(n);
            double[] x = new double[n], y = new double[n];
            for (int i = 0; i < n; i++) {
                var node = (StarmapChart.Node) members[i];
                rank.put(node, i);
                x[i] = node.x;
                y[i] = node.y;
            }
            var edges = new LongArrayList();
            for (int i = 0; i < n; i++) {
                var node = (StarmapChart.Node) members[i];
                for (var it = Reference2IntMaps.fastIterator(node.adjacent); it.hasNext(); ) {
                    var other = it.next().getKey();
                    int j = rank.getInt(other);
                    if (i < j) edges.add(pair(i, j));
                }
            }
            if (!compactRemoteGroups(edges.toLongArray(), x, y)) continue;
            var moving = new IntArrayList();
            for (int i = 0; i < n; i++) {
                var node = (StarmapChart.Node) members[i];
                if (node.x != x[i] || node.y != y[i]) moving.add(i);
            }
            int size = moving.size();
            int[] moves = moving.elements();
            double offsetX, offsetY;
            for (int step = 0; ; step++) {
                double distance = step == 0 ? 0 : ((double) (step - 1) / 16 + 1) * (double) LINK_LENGTH;
                double angle = step * 2.399963229728653;
                offsetX = distance * Math.cos(angle);
                offsetY = distance * Math.sin(angle);
                boolean room = true;
                for (int k = 0; k < size; k++) {
                    int i = moves[k];
                    if (!occupied.hasRoom(x[i] + offsetX, y[i] + offsetY)) {
                        room = false;
                        break;
                    }
                }
                if (room) break;
            }
            for (int k = 0; k < size; k++) {
                var node = (StarmapChart.Node) members[moves[k]];
                occupied.remove(node);
                sumX -= node.x;
                sumY -= node.y;
                signature -= positionHash(node);
            }
            for (int k = 0; k < size; k++) {
                int i = moves[k];
                var node = (StarmapChart.Node) members[i];
                node.x = x[i] + offsetX;
                node.y = y[i] + offsetY;
                remember(node);
            }
            changed = true;
        }
        return changed;
    }

    private Geometry solve(Topology topology, int[][] neighbors) {
        int n = topology.nodes;
        double[] x = new double[n], y = new double[n];
        if (n == 1) return new Geometry(topology, x, y, 0, 0);

        if (n > 96) {
            arrangeFamilies(neighbors, x, y);
        } else {
            seed(neighbors, x, y);
            int[] next = new int[n];
            var cells = new Long2IntOpenHashMap(n);
            cells.defaultReturnValue(-1);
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
            enforceSpacing(x, y, next);
        }
        compactRemoteGroups(topology.links, x, y);
        double minX = x[0], minY = y[0], maxX = minX, maxY = minY;
        for (int i = 1; i < n; i++) {
            minX = Math.min(minX, x[i]);
            maxX = Math.max(maxX, x[i]);
            minY = Math.min(minY, y[i]);
            maxY = Math.max(maxY, y[i]);
        }
        for (int i = 0; i < n; i++) {
            x[i] -= minX;
            y[i] -= minY;
        }
        return new Geometry(topology, x, y, maxX - minX, maxY - minY);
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
        public int hashCode() {
            return hash;
        }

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
            Arrays.fill(degree, 0);
            for (long link : links) {
                int a = (int) (link >> 32), b = (int) link;
                neighbors[a][degree[a]++] = b;
                neighbors[b][degree[b]++] = a;
            }
            return neighbors;
        }

        boolean checkCrossings() {
            return nodes + (long) links.length <= 192;
        }

        int weight() {
            return nodes * 2 + links.length + 8;
        }
    }

    private record Geometry(Topology topology, double[] x, double[] y, double width, double height) {
    }

    private record PackedChart(double[] x, double[] y, int weight) {
    }

    private static final class Cluster {
        private final int[] members;
        private final Topology topology;
        private Geometry geometry;

        private Cluster(int[] members, Topology topology) {
            this.members = members;
            this.topology = topology;
        }

        int columns() {
            return (int) Math.ceil(geometry.width / GAP) + 1;
        }

        void place(int column, double top, StarmapChart.Node[] nodes) {
            for (int i = 0; i < topology.nodes; i++) {
                var node = nodes[members[i]];
                node.x = column * (double) GAP + geometry.x[i];
                node.y = top + geometry.y[i];
            }
        }
    }

    private static final class Occupied {
        private final Long2ObjectOpenHashMap<ObjectArrayList<StarmapChart.Node>> cells = new Long2ObjectOpenHashMap<>();

        private static int cell(double p) {
            return (int) Math.floor(p / SPACING);
        }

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
                    for (int i = 0, size = bucket.size(); i < size; i++) {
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
            cells.computeIfAbsent(pair(cell(node.x), cell(node.y)), _ -> new ObjectArrayList<>()).add(node);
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

    private record Level(int[][] neighbors, int[] mass, int[] parent) {
    }
}
