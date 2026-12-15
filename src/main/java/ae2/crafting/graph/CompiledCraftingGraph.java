package ae2.crafting.graph;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.api.stacks.GenericStack;
import ae2.crafting.CraftingCalculation;
import ae2.crafting.planning.RecipeDefinitions;
import ae2.crafting.planning.FrozenPatternCounts;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.helpers.patternprovider.PseudoPatternDetails;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;

/**
 * Structural program for exact, single-output DAGs. Each attempt owns all mutable numeric storage.
 */
public final class CompiledCraftingGraph {
    private final CraftingGraphNode[] nodes;
    private final RecipeDefinitions definitions;
    private final AEKey[] materials;
    private final int materialCount;
    private final boolean direct;
    private final int[] order, offsets, inputMaterials, producers;
    private final long[] amounts;
    private final int root;
    private final Reference2IntOpenHashMap<IPatternDetails> patternNodes;

    private CompiledCraftingGraph(Compiler c) {
        nodes = c.nodes;
        root = c.graph.getRootNode().getOrdinal();
        patternNodes = c.patternNodes;
        offsets = c.offsets;
        inputMaterials = c.inputMaterials;
        producers = c.producers;
        definitions = c.graph.definitions;
        materialCount = definitions == null ? c.materials.length : definitions.size();
        direct = inputMaterials == null;
        amounts = c.amounts;
        materials = c.materials;
        order = c.order;
    }

    /** Builds the compact arrays privately so a cancelled compilation cannot expose partial offsets. */
    static final class Compiler {
        final CraftingGraph graph;
        final Object2IntOpenHashMap<AEKey> ids;
        final ObjectArrayList<AEKey> leaves;
        final Reference2IntOpenHashMap<IPatternDetails> patternNodes;
        final CraftingGraphNode[] nodes;
        final int[] order, offsets, inputMaterials, producers;
        final long[] amounts;
        AEKey[] materials;
        int index, n, edge, key;
        CompiledCraftingGraph result;

        Compiler(CraftingGraph graph) {
            this.graph = graph;
            int count = graph.getNodeCount(), size = graph.getEdgeCount();
            if (graph.definitions == null) {
                ids = new Object2IntOpenHashMap<>();
                ids.defaultReturnValue(-1);
                leaves = new ObjectArrayList<>();
            } else {
                ids = null;
                leaves = null;
            }
            patternNodes = new Reference2IntOpenHashMap<>(count);
            patternNodes.defaultReturnValue(-1);
            nodes = new CraftingGraphNode[count];
            var topology = graph.getTopology();
            order = topology.ordinals();
            offsets = topology.offsets();
            var packed = topology.indexed;
            if (packed == null) {
                inputMaterials = new int[size];
                producers = new int[size];
                amounts = new long[size];
            } else {
                n = count;
                inputMaterials = packed.materials;
                producers = packed.producers;
                amounts = packed.amounts;
            }
        }

        boolean advance() {
            if (index < nodes.length) {
                var node = graph.getAllNodes().get(index);
                var pattern = node.getPattern();
                if (node.getKind() != CraftingGraphNode.Kind.NATIVE_PATTERN || pattern == null
                    || pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)
                    || !node.hasExactOutput() || node.getOutputPerCraft() <= 0
                    || graph.definitions == null && graph.getNodeFor(node.getWhat()) != node)
                    return true;
                if (graph.definitions != null && node.materialId < 0) return true;
                nodes[index] = node;
                patternNodes.put(pattern, index);
                index++;
            } else if (n < nodes.length) {
                if (edge == offsets[n + 1]) n++;
                else {
                    var input = nodes[n].getInputs().get(edge - offsets[n]);
                    amounts[edge] = input.amountPerCraft();
                    var producer = input.producer();
                    producers[edge] = producer == null ? -1 : producer.getOrdinal();
                    if (producer != null && producer.getWhat().equals(input.inputKey())) {
                        inputMaterials[edge] = producers[edge];
                    } else {
                        var known = graph.getNodeFor(input.inputKey());
                        if (known != null) inputMaterials[edge] = known.getOrdinal();
                        else {
                            int next = nodes.length + leaves.size();
                            int id = ids.putIfAbsent(input.inputKey(), next);
                            if (id < 0) leaves.add(input.inputKey());
                            inputMaterials[edge] = id < 0 ? next : id;
                        }
                    }
                    edge++;
                    if (edge == offsets[n + 1]) n++;
                }
            } else if (ids != null && materials == null) materials = new AEKey[nodes.length + leaves.size()];
            else if (ids != null && key < materials.length) {
                materials[key] = key < nodes.length ? nodes[key].getWhat() : leaves.get(key - nodes.length);
                key++;
            } else {
                result = new CompiledCraftingGraph(this);
                return true;
            }
            return false;
        }
    }

    private AEKey material(int id) {
        return definitions == null ? materials[id] : definitions.key(id);
    }

    /** Coalesced slots use the edge's material because their ordinals differ from the declaration. */
    private int inputId(int edge) {
        if (direct) return definitions.edgeMaterial(edge);
        return inputMaterials[edge];
    }

    private long outputAmount(int n) {
        return definitions == null ? nodes[n].getOutputPerCraft() : definitions.outputAmount(outputId(n));
    }

    public Attempt newAttempt(CraftingCalculation calculation, CraftingSimulationState inventory, long demand) {
        return new Attempt(calculation, inventory, demand);
    }

    /** Materialize quantities from immutable compiled edges without reading a reused node's counters. */
    public KeyCounter inputs(IPatternDetails pattern, long times) {
        int n = patternNodes.getInt(pattern);
        var result = new KeyCounter();
        for (int edge = offsets[n]; edge < offsets[n + 1]; edge++) {
            var key = material(inputId(edge));
            result.add(key, KeyAmounts.multiply(key, amounts[edge], times));
        }
        return result;
    }

    private int outputId(int ordinal) {
        int id = nodes[ordinal].materialId;
        return id < 0 ? ordinal : id;
    }

    public GenericStack output(IPatternDetails pattern) {
        int n = patternNodes.getInt(pattern);
        return new GenericStack(material(outputId(n)), outputAmount(n));
    }

    public final class Attempt {
        private final CraftingCalculation calculation;
        private final long[] initial = new long[materialCount];
        private final long[] planning = new long[nodes.length * 2];
        private enum Phase { DEMAND, PROPAGATE, PREPARED, NODE, INPUT, OUTPUT, COMMIT, SEAL, DONE }
        private Phase phase = Phase.DEMAND;
        private int activeNodes, material, position, edge, n;
        private final int[] changed = new int[materialCount];
        private final boolean[] loaded = new boolean[materialCount];
        private int changes;
        private final long[] held = new long[materialCount];
        private final long[] required = new long[materialCount];
        private CraftingSimulationState inventory;
        private FrozenPatternCounts.Builder counts;
        private int[] bound;
        private int boundSize;
        private CraftingGraphDisplaySnapshot.Builder snapshot;

        private Attempt(CraftingCalculation calculation, CraftingSimulationState inventory, long demand) {
            this.calculation = calculation;
            this.inventory = inventory;
            planning[root * 2] = demand;
        }


        public boolean prepared() { return phase == Phase.PREPARED; }
        public boolean completed() { return phase == Phase.DONE; }

        public void beginApply(CraftingGraph graph, CraftingSimulationState inventory) {
            if (!prepared()) throw new IllegalStateException("Unprepared graph");
            this.inventory = inventory;
            snapshot = CraftingGraphDisplaySnapshot.builder(graph);
            inventory.prepareCraftingCapacity(activeNodes);
            if (inventory.getCrafts().isEmpty()) {
                counts = new FrozenPatternCounts.Builder(activeNodes);
                bound = new int[definitions != null && definitions.immutable() ? 0 : activeNodes];
            }
            phase = Phase.NODE;
        }

        public CraftingGraphDisplaySnapshot.Builder display() {
            if (!completed()) throw new IllegalStateException("Uncommitted graph");
            return snapshot;
        }

        private void load(int id) {
            if (loaded[id]) return;
            loaded[id] = true;
            initial[id] = held[id] = inventory.indexedBalance(material(id));
            if (calculation.workerTrace() != null) calculation.workerTrace().read++;
        }

        /** A transition reads or commits one balance, evaluates one node, or follows one edge. */
        public void advance() {
            var trace = calculation.workerTrace();
            switch (phase) {
                case DEMAND -> {
                    if (trace != null) trace.demand++;
                    n = order[position++];
                    var node = nodes[n];
                    int id = outputId(n);
                    long demand = planning[n * 2];
                    long unit = outputAmount(n);
                    long minimum = calculation.minimumCrafts(node.getPattern());
                    if (demand > 0 || minimum > 0) load(id);
                    if (n != root) demand -= Math.min(initial[id], demand);
                    long times = Math.max(minimum, demand == 0 ? 0 : 1 + (demand - 1) / unit);
                    planning[n * 2 + 1] = times;
                    if (times > 0) activeNodes++;
                    // One producer per key; its accumulated demand includes every consumer in the DAG.
                    if (times == 0 && demand != planning[n * 2]) changed[changes++] = id;
                    edge = offsets[n];
                    phase = Phase.PROPAGATE;
                }
                case PROPAGATE -> {
                    if (trace != null) trace.propagate++;
                    if (edge < offsets[n + 1]) {
                        int e = edge++;
                        int producer = producers[e];
                        var key = material(inputId(e));
                        if (producer >= 0) planning[producer * 2] = KeyAmounts.add(key, planning[producer * 2],
                            KeyAmounts.multiply(key, amounts[e], planning[n * 2 + 1]));
                    }
                    if (edge == offsets[n + 1]) phase = position == order.length ? Phase.PREPARED : Phase.DEMAND;
                }
                case NODE -> {
                    if (trace != null) trace.node++;
                    if (position == 0) {
                        if (trace != null) calculation.workerPhase(ae2.crafting.planning.WorkerTrace.Phase.BALANCES);
                        phase = changes == 0 ? Phase.SEAL : Phase.COMMIT;
                        return;
                    }
                    n = order[--position];
                    snapshot.recordNode(nodes[n]);
                    if (planning[n * 2 + 1] == 0) return;
                    edge = offsets[n];
                    phase = edge == offsets[n + 1] ? Phase.OUTPUT : Phase.INPUT;
                }
                case INPUT -> {
                    if (trace != null) trace.input++;
                    int e = edge++;
                    int id = inputId(e);
                    var key = material(id);
                    long times = planning[n * 2 + 1];
                    inventory.addStackBytes(key, amounts[e], times);
                    long needed = KeyAmounts.multiply(key, amounts[e], times);
                    if (!loaded[id]) {
                        load(id);
                        if (initial[id] > 0) changed[changes++] = id;
                    }
                    long taken = Math.min(held[id], needed);
                    held[id] -= taken;
                    required[id] = Math.max(required[id], initial[id] - held[id]);
                    snapshot.recordIndexedEdge(e, producers[e], key, needed, taken);
                    if (taken < needed) calculation.addMissing(key, needed - taken);
                    if (edge == offsets[n + 1]) phase = Phase.OUTPUT;
                }
                case OUTPUT -> {
                    if (trace != null) trace.output++;
                    var node = nodes[n];
                    int id = outputId(n);
                    long times = planning[n * 2 + 1];
                    long made = KeyAmounts.multiply(material(id), outputAmount(n), times);
                    if (n == root || made != planning[n * 2]) changed[changes++] = id;
                    held[id] = KeyAmounts.add(material(id), held[id], made);
                    snapshot.recordOutput(node, node.getWhat(), made);
                    var pattern = node.getPattern();
                    inventory.addCrafting(pattern, node.getWhat(), times);
                    // The VM visits each producer exactly once. Reject equal-pattern collisions before sealing.
                    if (counts != null) {
                        if (patternNodes.getInt(pattern) != n || bound.length != 0 && !matchesOutput(n)) {
                            counts = null;
                        } else {
                            counts.put(pattern, times);
                            if (bound.length != 0) bound[boundSize++] = n;
                        }
                    }
                    inventory.addBytes(times);
                    phase = Phase.NODE;
                }
                case COMMIT -> {
                    if (trace != null) trace.commitBalances++;
                    int i = changed[material++];
                    inventory.applyIndexedResult(material(i), initial[i], held[i], required[i]);
                    if (material == changes) phase = Phase.SEAL;
                }
                case SEAL -> {
                    if (trace != null) trace.seal++;
                    inventory.addStackBytes(nodes[root].getWhat(), planning[root * 2], 1);
                    snapshot.sealIndexed(planning[root * 2], planning);
                    inventory = null;
                    phase = Phase.DONE;
                }
                default -> throw new IllegalStateException(phase.name());
            }
        }

        /** Transfer the VM-owned ledger only for a complete, one-to-one execution. */
        public BoundExecution takeExecution() {
            if (!completed()) throw new IllegalStateException("Uncommitted graph");
            if (counts == null || counts.size() != activeNodes) return null;
            var result = new BoundExecution(counts.freeze(), new OutputCheck(bound));
            counts = null;
            return result;
        }

        public void propagate() throws InterruptedException {
            if (position != 0 || phase != Phase.DEMAND) throw new IllegalStateException("Indexed attempt already used");
            while (!prepared()) {
                calculation.handlePausing();
                advance();
            }
        }

        public CraftingGraphDisplaySnapshot.Builder apply(CraftingGraph graph, CraftingSimulationState inventory)
                throws InterruptedException {
            beginApply(graph, inventory);
            while (!completed()) {
                calculation.handlePausing();
                advance();
            }
            return display();
        }

        /**
         * Each distinct output's product was checked during apply. Reuse that fact only for these exact counts and outputs.
         */
        public boolean verifiesOutputAmounts(Object2LongMap<IPatternDetails> crafts) {
            var cursor = new CountCursor(crafts);
            while (!cursor.advance()) { }
            return cursor.valid();
        }

        /** Bind node ordinals in the same order as the verified counts. */
        public final class CountCursor {
            private final java.util.Iterator<Object2LongMap.Entry<IPatternDetails>> iterator;
            private final int[] ordinals;
            private int position;
            private boolean failed;

            public CountCursor(Object2LongMap<IPatternDetails> crafts) {
                iterator = Object2LongMaps.fastIterator(crafts);
                ordinals = new int[activeNodes];
                failed = !completed() || crafts.size() != activeNodes;
            }

            public boolean advance() {
                if (failed || !iterator.hasNext()) return true;
                if (calculation.workerTrace() != null) calculation.workerTrace().countChecks++;
                var entry = iterator.next();
                int n = patternNodes.getInt(entry.getKey());
                if (n < 0 || entry.getLongValue() <= 0 || entry.getLongValue() != planning[n * 2 + 1]
                    || !matchesOutput(n)) {
                    failed = true;
                    return true;
                }
                ordinals[position] = n;
                return ++position == activeNodes;
            }

            public boolean valid() { return !failed && position == activeNodes; }

            public OutputCheck binding() {
                return valid() ? new OutputCheck(ordinals) : null;
            }
        }
    }

    public record BoundExecution(Object2LongMap<IPatternDetails> counts, OutputCheck proof) {}

    private boolean matchesOutput(int n) {
        var outputs = nodes[n].getPattern().getOutputs();
        if (outputs.size() != 1) return false;
        var output = outputs.getFirst();
        return output.amount() == outputAmount(n) && output.what().equals(material(outputId(n)));
    }

    public final class OutputCheck {
        private final int[] ordinals;

        private OutputCheck(int[] ordinals) { this.ordinals = ordinals; }

        public CompiledCraftingGraph program() { return CompiledCraftingGraph.this; }

        /** Each consumer independently rechecks mutable external recipe outputs. */
        public final class Cursor {
            private int position;

            public Boolean advance() {
                if (position == ordinals.length || definitions != null && definitions.immutable()) return true;
                if (!matchesOutput(ordinals[position++])) return false;
                return position == ordinals.length ? Boolean.TRUE : null;
            }
        }
    }
}
