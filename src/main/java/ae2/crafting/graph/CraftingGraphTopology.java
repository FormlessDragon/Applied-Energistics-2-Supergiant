package ae2.crafting.graph;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntComparator;
import it.unimi.dsi.fastutil.ints.IntHeapPriorityQueue;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;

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
    private final Reference2IntMap<CraftingGraphNode> componentIds;
    private final int edgeCount;

    private CraftingGraphTopology(List<CraftingGraphNode> topologicalOrder, List<Component> components,
                                  Reference2IntMap<CraftingGraphNode> componentIds, int edgeCount) {
        // Both lists are built by this class and never mutated afterwards; wrap them instead of copying.
        this.topologicalOrder = Collections.unmodifiableList(topologicalOrder);
        this.components = Collections.unmodifiableList(components);
        this.componentIds = componentIds;
        this.edgeCount = edgeCount;
    }

    /** An edge, a DFS event or a single queue operation advances the dependency order. */
    static final class Cursor {
        enum Phase { INDEX, ORDER, DFS, GROUP, LINK, ROOTS, EMIT }
        final List<CraftingGraphNode> nodes;
        final ObjectArrayList<CraftingGraphNode> order;
        final PriorityQueue<CraftingGraphNode> queue = new PriorityQueue<>(NODE_ORDER);
        final Reference2IntOpenHashMap<CraftingGraphNode> ids = new Reference2IntOpenHashMap<>();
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
            order = new ObjectArrayList<>(nodes.size());
            degree = new int[nodes.size()];
            ids.defaultReturnValue(-1);
        }

        CraftingGraphTopology advance() {
            switch (phase) {
                case INDEX -> {
                    if (index == nodes.size()) {
                        phase = Phase.ORDER;
                        break;
                    }
                    var node = nodes.get(index);
                    if (edge < node.getInputs().size()) node.getInputs().get(edge++).assignOrdinal(count++);
                    else {
                        degree[index++] = node.getParents().size();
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
                        order.add(current);
                        if (current.getInputs().isEmpty()) current = null;
                        edge = 0;
                    } else if (order.size() == nodes.size()) return result();
                    else {
                        dfs = new Tarjan();
                        index = edge = 0;
                        phase = Phase.DFS;
                    }
                }
                case DFS -> {
                    if (dfs.advance()) break;
                    if (index < nodes.size()) {
                        var node = nodes.get(index++);
                        if (dfs.visited.add(node)) dfs.push(node, null);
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
                        groups.get(dfs.componentIds.getInt(node)).members.add(node);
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
                    int from = dfs.componentIds.getInt(node), to = dfs.componentIds.getInt(producer);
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
                        ids.put(node, components.size());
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
            return new CraftingGraphTopology(order, components, ids, count);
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
        return componentIds.getInt(node);
    }

    public boolean isCyclic(CraftingGraphNode node) {
        int componentId = getComponentId(node);
        return componentId >= 0 && components.get(componentId).cyclic();
    }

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
        private final Reference2IntMap<CraftingGraphNode> indexes = new Reference2IntOpenHashMap<>();
        private final Reference2IntMap<CraftingGraphNode> lowLinks = new Reference2IntOpenHashMap<>();
        private final Reference2IntMap<CraftingGraphNode> componentIds = new Reference2IntOpenHashMap<>();
        private final ReferenceOpenHashSet<CraftingGraphNode> onStack = new ReferenceOpenHashSet<>();
        private final ReferenceOpenHashSet<CraftingGraphNode> visited = new ReferenceOpenHashSet<>();
        private final ArrayDeque<CraftingGraphNode> stack = new ArrayDeque<>();
        private int count;
        private CraftingGraphNode closing;
        private final ArrayDeque<Frame> depthFirstSearch = new ArrayDeque<>();
        private int nextIndex;

        private Tarjan() {
            indexes.defaultReturnValue(-1);
            lowLinks.defaultReturnValue(-1);
            componentIds.defaultReturnValue(-1);
        }

        boolean advance() {
            if (closing != null) {
                var member = stack.pop();
                onStack.remove(member);
                componentIds.put(member, count);
                if (member == closing) {
                    closing = null;
                    count++;
                }
                return true;
            }
            if (depthFirstSearch.isEmpty()) return false;
            var frame = depthFirstSearch.peek();
            if (frame.nextEdge < frame.node.getInputs().size()) {
                var producer = frame.node.getInputs().get(frame.nextEdge++).producer();
                if (producer != null) {
                    if (visited.add(producer)) push(producer, frame.node);
                    else if (onStack.contains(producer))
                        lowLinks.put(frame.node, Math.min(lowLinks.getInt(frame.node), indexes.getInt(producer)));
                }
            } else {
                depthFirstSearch.pop();
                if (frame.parent != null)
                    lowLinks.put(frame.parent, Math.min(lowLinks.getInt(frame.parent), lowLinks.getInt(frame.node)));
                if (lowLinks.getInt(frame.node) == indexes.getInt(frame.node)) closing = frame.node;
            }
            return true;
        }

        private void push(CraftingGraphNode node, CraftingGraphNode parent) {
            int index = nextIndex++;
            indexes.put(node, index);
            lowLinks.put(node, index);
            onStack.add(node);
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
