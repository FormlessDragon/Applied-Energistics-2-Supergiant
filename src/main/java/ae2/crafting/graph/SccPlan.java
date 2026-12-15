package ae2.crafting.graph;

import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftingCalculation;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2LongMap;
import it.unimi.dsi.fastutil.objects.Reference2LongMaps;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;

import java.util.Collections;
import java.util.List;

/**
 * Immutable SCC planning result. A local plan is intentionally component scoped.
 */
public final class SccPlan {
    private final int componentId;
    private final boolean local;
    private final boolean ring;
    private final Reference2LongMap<CraftingGraphNode> takenByCycle;
    private final List<CraftingGraphNode> nodes;
    private final Reference2LongMap<CraftingGraphNode> craftTimes;
    private final Reference2LongMap<CraftingGraphNode> plannedOutput;
    private final Reference2ObjectMap<CraftingGraphEdge, SeedLedger> seeds;
    private final KeyCounter boundaryDemands;
    private SccPlan(int componentId, boolean local, List<CraftingGraphNode> nodes,
                    Reference2LongMap<CraftingGraphNode> craftTimes,
                    Reference2LongMap<CraftingGraphNode> plannedOutput,
                    Reference2ObjectMap<CraftingGraphEdge, SeedLedger> seeds, KeyCounter boundaryDemands) {
        this(componentId, local, false, nodes, craftTimes, plannedOutput, seeds, boundaryDemands, emptyLongMap());
    }

    private SccPlan(int componentId, boolean local, boolean ring, List<CraftingGraphNode> nodes,
                    Reference2LongMap<CraftingGraphNode> craftTimes,
                    Reference2LongMap<CraftingGraphNode> plannedOutput,
                    Reference2ObjectMap<CraftingGraphEdge, SeedLedger> seeds, KeyCounter boundaryDemands,
                    Reference2LongMap<CraftingGraphNode> takenByCycle) {
        this.componentId = componentId;
        this.local = local;
        this.ring = ring;
        this.takenByCycle = Reference2LongMaps.unmodifiable(takenByCycle);
        // The node list is always the frozen component list from the topology; wrapping avoids a redundant copy.
        this.nodes = Collections.unmodifiableList(nodes);
        this.craftTimes = Reference2LongMaps.unmodifiable(craftTimes);
        this.plannedOutput = Reference2LongMaps.unmodifiable(plannedOutput);
        this.seeds = Reference2ObjectMaps.unmodifiable(seeds);
        var boundary = KeyCounter.checked();
        boundary.addAll(boundaryDemands);
        this.boundaryDemands = boundary;
    }

    public static SccPlan nativePlan(int componentId, List<CraftingGraphNode> nodes,
                                     Reference2LongMap<CraftingGraphNode> craftTimes,
                                     Reference2LongMap<CraftingGraphNode> plannedOutput,
                                     Reference2ObjectMap<CraftingGraphEdge, SeedLedger> seeds) {
        return new SccPlan(componentId, false, nodes, craftTimes, plannedOutput, seeds, KeyCounter.checked());
    }

    /**
     * A ring planned natively, see DemandPropagation.
     *
     * @param takenByCycle of each node, how much of its output a node of the ring applied before it takes
     */
    public static SccPlan ringPlan(int componentId, List<CraftingGraphNode> nodes,
                                   Reference2LongMap<CraftingGraphNode> craftTimes,
                                   Reference2LongMap<CraftingGraphNode> plannedOutput,
                                   Reference2ObjectMap<CraftingGraphEdge, SeedLedger> seeds,
                                   Reference2LongMap<CraftingGraphNode> takenByCycle) {
        return new SccPlan(componentId, false, true, nodes, craftTimes, plannedOutput, seeds, KeyCounter.checked(),
            takenByCycle);
    }

    public static SccPlan localPlan(int componentId, List<CraftingGraphNode> nodes,
                                    KeyCounter boundaryDemands) {
        return new SccPlan(componentId, true, nodes, emptyLongMap(), emptyLongMap(),
            Reference2ObjectMaps.emptyMap(), boundaryDemands);
    }

    /** Seed ownership follows component order. Each step indexes one node or inspects one edge. */
    public static final class LocalSeeds {
        private final List<CraftingGraphNode> nodes;
        private final KeyCounter demands;
        private final CraftingCalculation.CalculationDelta delta;
        private final ReferenceOpenHashSet<CraftingGraphNode> members = new ReferenceOpenHashSet<>();
        private final Reference2ObjectLinkedOpenHashMap<CraftingGraphEdge, SeedLedger> seeds =
            new Reference2ObjectLinkedOpenHashMap<>();
        private final ObjectOpenHashSet<AEKey> assigned = new ObjectOpenHashSet<>();
        private int indexed, node, input;

        public LocalSeeds(List<CraftingGraphNode> nodes, KeyCounter demands, CraftingCalculation.CalculationDelta delta) {
            this.nodes = nodes;
            this.demands = demands;
            this.delta = delta;
        }

        public SccPlan advance(int componentId) {
            if (indexed < nodes.size()) {
                members.add(nodes.get(indexed++));
                return null;
            }
            if (node == nodes.size())
                return new SccPlan(componentId, true, nodes, emptyLongMap(), emptyLongMap(), seeds, demands);
            var inputs = nodes.get(node).getInputs();
            if (input == inputs.size()) {
                node++;
                input = 0;
                return null;
            }
            var edge = inputs.get(input++);
            if (!members.contains(edge.producer())) return null;
            var key = edge.inputKey();
            if (!assigned.add(key)) return null;
            long missing = delta.recursiveMissingSeeds().get(key);
            long reserve = delta.recursiveReserveCandidates().get(key);
            boolean supplied = delta.realRecursiveSeeds().contains(key);
            if (missing <= 0 && reserve <= 0 && !supplied) return null;
            long allocated = supplied ? edge.amountPerCraft() : 0;
            var seed = new SeedLedger(KeyAmounts.add(key, allocated, missing), allocated, missing, reserve);
            seeds.put(edge, seed);
            restore(edge, seed);
            return null;
        }
    }

    private static Reference2LongMap<CraftingGraphNode> emptyLongMap() {
        var result = new Reference2LongOpenHashMap<CraftingGraphNode>();
        result.defaultReturnValue(0);
        return Reference2LongMaps.unmodifiable(result);
    }

    public int componentId() {
        return componentId;
    }

    public boolean local() {
        return local;
    }

    public boolean ring() {
        return ring;
    }

    /**
     * For a ring, how much of the node's output is taken back by the ring before it leaves the craft.
     */
    public long takenByCycle(CraftingGraphNode node) {
        return takenByCycle.getLong(node);
    }

    public List<CraftingGraphNode> nodes() {
        return nodes;
    }

    public long craftTimes(CraftingGraphNode node) {
        return craftTimes.getLong(node);
    }

    public long plannedOutput(CraftingGraphNode node) {
        return plannedOutput.getLong(node);
    }

    public KeyCounter boundaryDemands() {
        var copy = KeyCounter.checked();
        copy.addAll(boundaryDemands);
        return copy;
    }

    public void restorePlanning() {
        for (var it = Reference2ObjectMaps.fastIterator(seeds); it.hasNext(); ) {
            var entry = it.next();
            restore(entry.getKey(), entry.getValue());
        }
    }

    private static void restore(CraftingGraphEdge edge, SeedLedger seed) {
        edge.markCycleCut(seed.required());
        edge.recordSeedResult(seed.allocated(), seed.missing());
        edge.setReserveDemand(seed.reserve());
    }

    public record SeedLedger(long required, long allocated, long missing, long reserve) {
        public SeedLedger {
            if (required < 0 || allocated < 0 || missing < 0 || reserve < 0) {
                throw new IllegalArgumentException("SCC seed ledger values must be non-negative");
            }
        }
    }
}
