package ae2.crafting.graph;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntComparator;
import it.unimi.dsi.fastutil.ints.IntHeapPriorityQueue;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Cached dependency order for a crafting graph. For an acyclic graph, only the node order is retained. Strongly
 * connected components and their condensation DAG are allocated only after Kahn's algorithm detects a cycle.
 */
public final class CraftingGraphTopology {
    private static final Comparator<CraftingGraphNode> NODE_ORDER =
        Comparator.comparingInt(CraftingGraphNode::getOrdinal);

    private final List<CraftingGraphNode> topologicalOrder;
    private final List<Component> components;
    private final int[] componentIds;
    private final List<CraftingGraphNode> members;
    private final int[] offsets, order;
    private final int edgeCount;
    final Edges indexed;

    /** Packed in creation order as topology assigns edge ordinals. Only the compiler reads the sealed arrays. */
    static final class Edges {
        final CraftingGraphEdge[] edges;
        final int[] materials, producers;
        final long[] amounts;

        Edges(int size) {
            edges = new CraftingGraphEdge[size];
            materials = new int[size];
            producers = new int[size];
            amounts = new long[size];
        }

        void record(int ordinal, CraftingGraphEdge input) {
            edges[ordinal] = input;
            materials[ordinal] = input.materialId;
            producers[ordinal] = input.producer() == null ? -1 : input.producer().getOrdinal();
            amounts[ordinal] = input.amountPerCraft();
        }
    }

    private CraftingGraphTopology(List<CraftingGraphNode> topologicalOrder, List<Component> components,
                                  int[] componentIds, List<CraftingGraphNode> members, int[] offsets, int[] order, int edgeCount, Edges indexed) {
        this.indexed = indexed;
        // Both lists are built by this class and never mutated afterwards; wrap them instead of copying.
        this.topologicalOrder = Collections.unmodifiableList(topologicalOrder);
        this.components = Collections.unmodifiableList(components);
        this.componentIds = componentIds;
        this.members = members;
        this.offsets = offsets;
        this.order = order;
        this.edgeCount = edgeCount;
    }

    /** An edge, a DFS event or a single queue operation advances the dependency order. */
    static final class Cursor {
        enum Phase { INDEX, ORDER, DFS, GROUP, LINK, ROOTS, EMIT }
        final List<CraftingGraphNode> nodes;
        final ObjectArrayList<CraftingGraphNode> order;
        final PriorityQueue<CraftingGraphNode> queue = new PriorityQueue<>(NODE_ORDER);
        int[] ids;
        final int[] offsets, ordinals;
        final Edges indexed;
        final int[] degree;
        final ObjectArrayList<Component> components = new ObjectArrayList<>();
        Phase phase = Phase.INDEX;
        int index, edge, count, member;
        CraftingGraphNode current;
        Tarjan dfs;
        IntHeapPriorityQueue ready;
        int group = -1;
        final ObjectArrayList<Group> groups = new ObjectArrayList<>();

        static final class Group {
            final ObjectArrayList<CraftingGraphNode> members = new ObjectArrayList<>();
            final IntArrayList dependencies = new IntArrayList();
            final IntOpenHashSet seen = new IntOpenHashSet();
            int incoming;
            boolean cyclic;
        }

        Cursor(CraftingGraph graph) {
            nodes = graph.getAllNodes();
            indexed = graph.materials != null && graph.capturedEdges >= 0 ? new Edges(graph.capturedEdges) : null;
            order = new ObjectArrayList<>(nodes.size());
            degree = new int[nodes.size()];
            offsets = new int[nodes.size() + 1];
            ordinals = new int[nodes.size()];
        }

        CraftingGraphTopology advance() {
            switch (phase) {
                case INDEX -> {
                    if (index == nodes.size()) {
                        phase = Phase.ORDER;
                        break;
                    }
                    var node = nodes.get(index);
                    if (edge < node.getInputs().size()) {
                        var input = node.getInputs().get(edge++);
                        if (indexed != null) indexed.record(count, input);
                        input.assignOrdinal(count++);
                    } else {
                        degree[index] = node.getParents().size();
                        offsets[++index] = count;
                        if (node.getParents().isEmpty()) queue.add(node);
                        edge = 0;
                    }
                }
                case ORDER -> {
                    if (current != null) {
                        var producer = current.getInputs().get(edge++).producer();
                        if (producer != null && --degree[producer.getOrdinal()] == 0) queue.add(producer);
                        if (edge == current.getInputs().size()) current = null;
                    } else if (!queue.isEmpty()) {
                        current = queue.remove();
                        ordinals[order.size()] = current.getOrdinal();
                        order.add(current);
                        if (current.getInputs().isEmpty()) current = null;
                        edge = 0;
                    } else if (order.size() == nodes.size()) return result();
                    else {
                        dfs = new Tarjan(nodes.size());
                        ids = new int[nodes.size()];
                        index = edge = 0;
                        phase = Phase.DFS;
                    }
                }
                case DFS -> {
                    if (dfs.advance()) break;
                    if (index < nodes.size()) {
                        var node = nodes.get(index++);
                        if (dfs.indexes[node.getOrdinal()] == 0) dfs.push(node, null);
                    } else {
                        index = 0;
                        phase = Phase.GROUP;
                    }
                }
                case GROUP -> {
                    if (groups.size() < dfs.count) groups.add(new Group());
                    else if (index < nodes.size()) {
                        // Creation order is already ordinal order, including inside an SCC.
                        var node = nodes.get(index++);
                        groups.get(dfs.componentIds[node.getOrdinal()]).members.add(node);
                    } else {
                        ready = new IntHeapPriorityQueue((IntComparator) (a, b) -> NODE_ORDER.compare(
                            groups.get(a).members.getFirst(), groups.get(b).members.getFirst()));
                        index = 0;
                        phase = Phase.LINK;
                    }
                }
                case LINK -> {
                    if (index == nodes.size()) {
                        index = 0;
                        dfs = null;
                        phase = Phase.ROOTS;
                        break;
                    }
                    var node = nodes.get(index);
                    if (edge == node.getInputs().size()) {
                        index++;
                        edge = 0;
                        break;
                    }
                    var producer = node.getInputs().get(edge++).producer();
                    if (producer == null) break;
                    int from = dfs.componentIds[node.getOrdinal()], to = dfs.componentIds[producer.getOrdinal()];
                    var source = groups.get(from);
                    if (from == to) source.cyclic = true;
                    else if (source.seen.add(to)) {
                        source.dependencies.add(to);
                        groups.get(to).incoming++;
                    }
                }
                case ROOTS -> {
                    if (index == groups.size()) {
                        index = 0;
                        phase = Phase.EMIT;
                    } else {
                        if (groups.get(index).incoming == 0) ready.enqueue(index);
                        index++;
                    }
                }
                case EMIT -> {
                    if (group < 0) {
                        if (ready.isEmpty()) {
                            if (components.size() != groups.size()) throw new IllegalStateException("Cyclic condensation");
                            return result();
                        }
                        group = ready.dequeueInt();
                        member = edge = 0;
                    }
                    var part = groups.get(group);
                    if (member < part.members.size()) {
                        var node = part.members.get(member++);
                        ids[node.getOrdinal()] = components.size();
                        ordinals[index] = node.getOrdinal();
                        if (index < order.size()) order.set(index, node);
                        else order.add(node);
                        index++;
                    } else if (edge < part.dependencies.size()) {
                        int to = part.dependencies.getInt(edge++);
                        if (--groups.get(to).incoming == 0) ready.enqueue(to);
                    } else {
                        components.add(new Component(components.size(), part.members, part.cyclic));
                        group = -1;
                    }
                }
            }
            return null;
        }

        private CraftingGraphTopology result() {
            return new CraftingGraphTopology(order, components, ids, nodes, offsets, ordinals, count, indexed);
        }
    }

    /**
     * Returns parent-before-dependency order. Nodes in a recursive component are adjacent, in stable component-local
     * order. Callers that execute producers first can traverse this list in reverse.
     */
    public List<CraftingGraphNode> getTopologicalOrder() {
        return topologicalOrder;
    }

    /**
     * Returns whether Tarjan decomposition was necessary.
     */
    public boolean isCondensed() {
        return !components.isEmpty();
    }

    /**
     * Returns the condensation DAG in parent-before-dependency order. This is empty on the pure-DAG fast path.
     */
    public List<Component> getComponents() {
        return components;
    }

    /**
     * Returns the component id, or {@code -1} when this is the pure-DAG fast path or the node is not in this graph.
     */
    public int getComponentId(CraftingGraphNode node) {
        if (componentIds == null) return -1;
        int id = node.getOrdinal();
        return id >= 0 && id < componentIds.length && members.get(id) == node ? componentIds[id] : -1;
    }

    public boolean isCyclic(CraftingGraphNode node) {
        int componentId = getComponentId(node);
        return componentId >= 0 && components.get(componentId).cyclic();
    }

    // Only the compiler consumes these sealed arrays.
    int[] offsets() { return offsets; }
    int[] ordinals() { return order; }

    int edgeCount() {
        return edgeCount;
    }

    public record Component(int id, List<CraftingGraphNode> nodes, boolean cyclic) {
        public Component {
            // Node lists are built by Tarjan and never mutated afterwards; wrap instead of copying.
            nodes = Collections.unmodifiableList(nodes);
        }
    }

    private static final class Tarjan {
        private final int[] indexes, lowLinks, componentIds;
        private final boolean[] onStack;
        private final ArrayDeque<CraftingGraphNode> stack = new ArrayDeque<>();
        private int count;
        private CraftingGraphNode closing;
        private final ArrayDeque<Frame> depthFirstSearch = new ArrayDeque<>();
        private int nextIndex;

        private Tarjan(int size) {
            indexes = new int[size];
            lowLinks = new int[size];
            componentIds = new int[size];
            onStack = new boolean[size];
        }

        boolean advance() {
            if (closing != null) {
                var member = stack.pop();
                onStack[member.getOrdinal()] = false;
                componentIds[member.getOrdinal()] = count;
                if (member == closing) {
                    closing = null;
                    count++;
                }
                return true;
            }
            if (depthFirstSearch.isEmpty()) return false;
            var frame = depthFirstSearch.peek();
            int id = frame.node.getOrdinal();
            if (frame.nextEdge < frame.node.getInputs().size()) {
                var producer = frame.node.getInputs().get(frame.nextEdge++).producer();
                if (producer != null) {
                    int child = producer.getOrdinal();
                    if (indexes[child] == 0) push(producer, frame.node);
                    else if (onStack[child]) lowLinks[id] = Math.min(lowLinks[id], indexes[child]);
                }
            } else {
                depthFirstSearch.pop();
                if (frame.parent != null) {
                    int parent = frame.parent.getOrdinal();
                    lowLinks[parent] = Math.min(lowLinks[parent], lowLinks[id]);
                }
                if (lowLinks[id] == indexes[id]) closing = frame.node;
            }
            return true;
        }

        private void push(CraftingGraphNode node, CraftingGraphNode parent) {
            int id = node.getOrdinal();
            indexes[id] = lowLinks[id] = ++nextIndex;
            onStack[id] = true;
            stack.push(node);
            depthFirstSearch.push(new Frame(node, parent));
        }

        private static final class Frame {
            private final CraftingGraphNode node;
            private final CraftingGraphNode parent;
            private int nextEdge;

            private Frame(CraftingGraphNode node, CraftingGraphNode parent) {
                this.node = node;
                this.parent = parent;
            }
        }
    }
}
