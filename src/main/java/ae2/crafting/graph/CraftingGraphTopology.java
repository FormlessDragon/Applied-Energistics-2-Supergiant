package ae2.crafting.graph;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;

/**
 * Cached dependency order for a crafting graph. For an acyclic graph, only the node order is retained. Strongly
 * connected components and their condensation DAG are allocated only after Kahn's algorithm detects a cycle.
 */
public final class CraftingGraphTopology {
    static CraftingGraphTopology certified(RecipeEdges edges, List<CraftingGraphNode> nodes) {
        int[] order = edges.certifiedOrder();
        return order == null ? null : new CraftingGraphTopology(nodes, List.of(), null, nodes,
            edges.offsets, order, edges.size(), edges);
    }

    private final List<CraftingGraphNode> topologicalOrder;
    private final List<Component> components;
    private final int[] componentIds;
    private final List<CraftingGraphNode> members;
    private final int[] offsets, order;
    private final int edgeCount;
    final RecipeEdges indexed;

    private CraftingGraphTopology(List<CraftingGraphNode> topologicalOrder, List<Component> components,
                                  int[] componentIds, List<CraftingGraphNode> members, int[] offsets, int[] order, int edgeCount, RecipeEdges indexed) {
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

    /** Summary bits select the smallest ready ordinal without scanning empty words or moving heap entries. */
    static final class ReadySet {
        private final long[][] levels;

        ReadySet(int capacity) {
            int depth = 1;
            for (int n = capacity; n > Long.SIZE; n = Math.ceilDiv(n, Long.SIZE)) depth++;
            levels = new long[depth][];
            for (int i = 0; i < depth; i++) {
                capacity = Math.ceilDiv(capacity, Long.SIZE);
                levels[i] = new long[Math.max(1, capacity)];
            }
        }

        boolean isEmpty() { return levels[levels.length - 1][0] == 0; }

        void add(int ordinal) {
            for (long[] level : levels) {
                int word = ordinal / Long.SIZE;
                long previous = level[word];
                level[word] = previous | (1L << ordinal);
                if (previous != 0) break;
                ordinal = word;
            }
        }

        int removeFirst() {
            int ordinal = 0;
            for (int i = levels.length - 1; i >= 0; i--)
                ordinal = ordinal * Long.SIZE + Long.numberOfTrailingZeros(levels[i][ordinal]);
            int result = ordinal;
            for (long[] level : levels) {
                int word = ordinal / Long.SIZE;
                if ((level[word] &= ~(1L << ordinal)) != 0) break;
                ordinal = word;
            }
            return result;
        }
    }

    /** An edge, a DFS event or a single queue operation advances the dependency order. */
    static final class Cursor {
        enum Phase { INDEX, ORDER, DFS, GROUP, LINK, ROOTS, EMIT }
        final List<CraftingGraphNode> nodes;
        final ObjectArrayList<CraftingGraphNode> order;
        final ReadySet queue;
        int[] ids;
        final int[] offsets, ordinals;
        final RecipeEdges indexed;
        final int[] degree;
        final ObjectArrayList<Component> components = new ObjectArrayList<>();
        Phase phase = Phase.INDEX;
        int index, edge, count, member;
        int current = -1, edgeEnd;
        Tarjan dfs;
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
            indexed = graph.recipeEdges;
            queue = new ReadySet(nodes.size());
            order = new ObjectArrayList<>(nodes.size());
            degree = new int[nodes.size()];
            offsets = indexed == null ? new int[nodes.size() + 1] : indexed.offsets;
            if (indexed != null) count = indexed.size();
            ordinals = indexed == null ? new int[nodes.size()] : indexed.takeOrderBuffer();
        }

        CraftingGraphTopology advance() {
            switch (phase) {
                case INDEX -> {
                    if (index == nodes.size()) {
                        phase = Phase.ORDER;
                        break;
                    }
                    if (indexed != null) {
                        degree[index] = indexed.degree[index];
                        if (degree[index] == 0) queue.add(index);
                        index++;
                        break;
                    }
                    var node = nodes.get(index);
                    if (edge < node.getInputs().size()) {
                        var input = node.getInputs().get(edge++);
                        input.assignOrdinal(count++);
                    } else {
                        degree[index] = node.parentCount();
                        index++;
                        offsets[index] = count;
                        if (node.parentCount() == 0) queue.add(node.getOrdinal());
                        edge = 0;
                    }
                }
                case ORDER -> {
                    if (current >= 0) {
                        int producer;
                        if (indexed != null) producer = indexed.producers[edge++];
                        else {
                            var source = nodes.get(current).getInputs().get(edge++ - offsets[current]).producer();
                            producer = source == null ? -1 : source.getOrdinal();
                        }
                        if (producer >= 0 && --degree[producer] == 0) queue.add(producer);
                        if (edge == edgeEnd) current = -1;
                    } else if (!queue.isEmpty()) {
                        current = queue.removeFirst();
                        ordinals[order.size()] = current;
                        order.add(nodes.get(current));
                        edge = offsets[current];
                        edgeEnd = offsets[current + 1];
                        if (edge == edgeEnd) current = -1;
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
                        int id = dfs.componentIds[node.getOrdinal()];
                        ids[node.getOrdinal()] = id;
                        groups.get(id).members.add(node);
                    } else {
                        // The drained Kahn queue orders components by their first member.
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
                        if (groups.get(index).incoming == 0) queue.add(groups.get(index).members.getFirst().getOrdinal());
                        index++;
                    }
                }
                case EMIT -> {
                    if (group < 0) {
                        if (queue.isEmpty()) {
                            if (components.size() != groups.size()) throw new IllegalStateException("Cyclic condensation");
                            return result();
                        }
                        group = ids[queue.removeFirst()];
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
                        if (--groups.get(to).incoming == 0) queue.add(groups.get(to).members.getFirst().getOrdinal());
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
