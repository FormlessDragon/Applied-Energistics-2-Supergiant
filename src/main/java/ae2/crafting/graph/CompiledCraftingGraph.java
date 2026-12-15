package ae2.crafting.graph;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftingCalculation;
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
    private final AEKey[] materials;
    private final int[] order, nodeMaterials, offsets, inputMaterials, producers;
    private final long[] amounts, units;
    private final CraftingGraphEdge[] edges;
    private final int root;
    private final Reference2IntOpenHashMap<IPatternDetails> patternNodes;

    private CompiledCraftingGraph(Compiler c) {
        nodes = c.nodes;
        root = c.graph.getRootNode().getOrdinal();
        patternNodes = c.patternNodes;
        nodeMaterials = c.nodeMaterials;
        offsets = c.offsets;
        inputMaterials = c.inputMaterials;
        producers = c.producers;
        amounts = c.amounts;
        units = c.units;
        edges = c.edges;
        materials = c.materials;
        order = c.order;
    }

    /** Builds the compact arrays privately so a cancelled compilation cannot expose partial offsets. */
    static final class Compiler {
        final CraftingGraph graph;
        final Object2IntOpenHashMap<AEKey> ids = new Object2IntOpenHashMap<>();
        final ObjectArrayList<AEKey> keys = new ObjectArrayList<>();
        final Reference2IntOpenHashMap<IPatternDetails> patternNodes = new Reference2IntOpenHashMap<>();
        final CraftingGraphNode[] nodes;
        final int[] order, nodeMaterials, offsets, inputMaterials, producers;
        final long[] amounts, units;
        final CraftingGraphEdge[] edges;
        AEKey[] materials;
        int index, n, edge, key;
        CompiledCraftingGraph result;

        Compiler(CraftingGraph graph) {
            this.graph = graph;
            ids.defaultReturnValue(-1);
            patternNodes.defaultReturnValue(-1);
            int count = graph.getNodeCount(), size = graph.getEdgeCount();
            nodes = new CraftingGraphNode[count];
            order = new int[count];
            nodeMaterials = new int[count];
            offsets = new int[count + 1];
            inputMaterials = new int[size];
            producers = new int[size];
            amounts = new long[size];
            units = new long[count];
            edges = new CraftingGraphEdge[size];
        }

        boolean advance() {
            if (index < nodes.length) {
                var node = graph.getAllNodes().get(index);
                var pattern = node.getPattern();
                if (node.getKind() != CraftingGraphNode.Kind.NATIVE_PATTERN || pattern == null
                    || pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)
                    || node.getOutputs().size() != 1 || node.getOutputPerCraft() <= 0
                    || node.getOutputs().getFirst().amount() != node.getOutputPerCraft()
                    || !node.getOutputs().getFirst().what().equals(node.getWhat()) || ids.containsKey(node.getWhat()))
                    return true;
                nodes[index] = node;
                units[index] = node.getOutputPerCraft();
                order[index] = graph.getTopologicalOrder().get(index).getOrdinal();
                patternNodes.put(pattern, index);
                nodeMaterials[index] = material(ids, keys, node.getWhat());
                offsets[index + 1] = Math.addExact(offsets[index], node.getInputs().size());
                index++;
            } else if (n < nodes.length) {
                if (edge == offsets[n + 1]) n++;
                else {
                    var input = nodes[n].getInputs().get(edge - offsets[n]);
                    edges[edge] = input;
                    inputMaterials[edge] = material(ids, keys, input.inputKey());
                    producers[edge] = input.producer() == null ? -1 : input.producer().getOrdinal();
                    amounts[edge++] = input.amountPerCraft();
                }
            } else if (materials == null) materials = new AEKey[keys.size()];
            else if (key < materials.length) {
                materials[key] = keys.get(key);
                key++;
            } else {
                result = new CompiledCraftingGraph(this);
                return true;
            }
            return false;
        }
    }

    private static int material(Object2IntOpenHashMap<AEKey> ids, ObjectArrayList<AEKey> keys, AEKey key) {
        int id = ids.getInt(key);
        if (id < 0) {
            id = keys.size();
            ids.put(key, id);
            keys.add(key);
        }
        return id;
    }

    public Attempt newAttempt(CraftingCalculation calculation, CraftingSimulationState inventory) {
        return new Attempt(calculation, inventory);
    }

    /** Immutable numeric program. Replaying it never touches the graph's mutable nodes or the prior job. */
    public static final class Schedule {
        private final AEKey[] materials;
        private final int[] order, outputs, offsets, inputs;
        private final long[] amounts, planning, units;
        private final int target;

        private Schedule(CompiledCraftingGraph graph, long[] planning) {
            materials = graph.materials;
            order = graph.order;
            outputs = graph.nodeMaterials;
            offsets = graph.offsets;
            inputs = graph.inputMaterials;
            amounts = graph.amounts;
            units = graph.units;
            this.planning = planning;
            target = outputs[graph.root];
        }

        /** A fresh ledger verifies every withdrawal, production and delivery in execution order. */
        public final class Replay {
            private final long[] held = new long[materials.length];
            private final KeyCounter used;
            private int material, position = order.length, node = -1, input;

            public Replay(KeyCounter used) { this.used = used; }

            public Boolean advance(long requested) {
                if (material < materials.length) {
                    held[material] = used.get(materials[material]);
                    material++;
                } else if (node < 0) {
                    if (position == 0) return held[target] >= requested;
                    node = order[--position];
                    input = offsets[node];
                } else if (input < offsets[node + 1]) {
                    int id = inputs[input];
                    long needed = KeyAmounts.multiply(materials[id], amounts[input++], planning[node * 2 + 1]);
                    if (held[id] < needed) return false;
                    held[id] -= needed;
                } else {
                    int id = outputs[node];
                    long made = KeyAmounts.multiply(materials[id], units[node], planning[node * 2 + 1]);
                    held[id] = KeyAmounts.add(materials[id], held[id], made);
                    node = -1;
                }
                return null;
            }
        }
    }

    public final class Attempt {
        private final CraftingCalculation calculation;
        private final long[] initial = new long[materials.length];
        private final long[] planning = new long[nodes.length * 2];
        private enum Phase { READ, DEMAND, PROPAGATE, PREPARED, NODE, INPUT, OUTPUT, COMMIT, SEAL, DONE }
        private Phase phase = Phase.READ;
        private int activeNodes, material, position, edge, n;
        private final long[] stock = new long[materials.length];
        private final long[] held = new long[materials.length];
        private final long[] required = new long[materials.length];
        private CraftingSimulationState inventory;
        private CraftingGraphDisplaySnapshot.Builder snapshot;

        private Attempt(CraftingCalculation calculation, CraftingSimulationState inventory) {
            this.calculation = calculation;
            this.inventory = inventory;
            planning[root * 2] = nodes[root].getDemandAmount();
        }

        public Schedule schedule() {
            if (!completed()) throw new IllegalStateException("Uncommitted graph");
            return new Schedule(CompiledCraftingGraph.this, planning);
        }

        public boolean prepared() { return phase == Phase.PREPARED; }
        public boolean completed() { return phase == Phase.DONE; }

        public void beginApply(CraftingGraph graph, CraftingSimulationState inventory) {
            if (!prepared()) throw new IllegalStateException("Unprepared graph");
            this.inventory = inventory;
            snapshot = CraftingGraphDisplaySnapshot.builder(graph);
            inventory.prepareCraftingCapacity(activeNodes);
            phase = Phase.NODE;
        }

        public CraftingGraphDisplaySnapshot.Builder display() {
            if (!completed()) throw new IllegalStateException("Uncommitted graph");
            return snapshot;
        }

        /** A transition reads or commits one balance, evaluates one node, or follows one edge. */
        public void advance() {
            switch (phase) {
                case READ -> {
                    long amount = inventory.extract(materials[material], Long.MAX_VALUE, Actionable.SIMULATE);
                    initial[material] = stock[material] = held[material] = amount;
                    if (++material == materials.length) {
                        material = 0;
                        phase = Phase.DEMAND;
                    }
                }
                case DEMAND -> {
                    n = order[position++];
                    var node = nodes[n];
                    int id = nodeMaterials[n];
                    long demand = planning[n * 2];
                    if (n != root) {
                        long take = Math.min(stock[id], demand);
                        stock[id] -= take;
                        demand -= take;
                    }
                    long unit = node.getOutputPerCraft();
                    long minimum = calculation.minimumCrafts(node.getPattern());
                    long times = Math.max(minimum, demand == 0 ? 0 : 1 + (demand - 1) / unit);
                    planning[n * 2 + 1] = times;
                    if (times > 0) activeNodes++;
                    node.setDemandAmount(planning[n * 2]);
                    node.setProductionDemand(Math.max(demand, KeyAmounts.multiply(node.getWhat(), minimum, unit)));
                    node.setCraftTimes(times);
                    edge = offsets[n];
                    phase = Phase.PROPAGATE;
                }
                case PROPAGATE -> {
                    if (edge < offsets[n + 1]) {
                        int e = edge++;
                        int producer = producers[e];
                        var key = materials[inputMaterials[e]];
                        if (producer >= 0) planning[producer * 2] = KeyAmounts.add(key, planning[producer * 2],
                            KeyAmounts.multiply(key, amounts[e], planning[n * 2 + 1]));
                    }
                    if (edge == offsets[n + 1]) phase = position == order.length ? Phase.PREPARED : Phase.DEMAND;
                }
                case NODE -> {
                    if (position == 0) {
                        phase = Phase.COMMIT;
                        return;
                    }
                    n = order[--position];
                    snapshot.recordNode(nodes[n]);
                    if (planning[n * 2 + 1] == 0) return;
                    edge = offsets[n];
                    phase = edge == offsets[n + 1] ? Phase.OUTPUT : Phase.INPUT;
                }
                case INPUT -> {
                    int e = edge++;
                    int id = inputMaterials[e];
                    var key = materials[id];
                    long times = planning[n * 2 + 1];
                    inventory.addStackBytes(key, amounts[e], times);
                    long needed = KeyAmounts.multiply(key, amounts[e], times);
                    long taken = Math.min(held[id], needed);
                    held[id] -= taken;
                    required[id] = Math.max(required[id], initial[id] - held[id]);
                    snapshot.recordEdge(edges[e], needed, taken);
                    if (taken < needed) calculation.addMissing(key, needed - taken);
                    if (edge == offsets[n + 1]) phase = Phase.OUTPUT;
                }
                case OUTPUT -> {
                    var node = nodes[n];
                    int id = nodeMaterials[n];
                    long times = planning[n * 2 + 1];
                    long made = KeyAmounts.multiply(materials[id], node.getOutputPerCraft(), times);
                    held[id] = KeyAmounts.add(materials[id], held[id], made);
                    snapshot.recordOutput(node, node.getWhat(), made);
                    inventory.addCrafting(node.getPattern(), times);
                    inventory.addBytes(times);
                    phase = Phase.NODE;
                }
                case COMMIT -> {
                    int i = material++;
                    inventory.applyIndexedResult(materials[i], initial[i], held[i], required[i]);
                    if (material == materials.length) phase = Phase.SEAL;
                }
                case SEAL -> {
                    inventory.addStackBytes(nodes[root].getWhat(), planning[root * 2], 1);
                    snapshot.sealIndexed(planning[root * 2], planning);
                    inventory = null;
                    phase = Phase.DONE;
                }
                default -> throw new IllegalStateException(phase.name());
            }
        }

        public void propagate() throws InterruptedException {
            if (phase != Phase.READ) throw new IllegalStateException("Indexed attempt already used");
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
            if (!completed() || crafts.size() != activeNodes) return false;
            for (var iterator = Object2LongMaps.fastIterator(crafts); iterator.hasNext(); ) {
                var entry = iterator.next();
                var pattern = entry.getKey();
                int n = patternNodes.getInt(pattern);
                if (n < 0 || entry.getLongValue() <= 0 || entry.getLongValue() != planning[n * 2 + 1]) return false;
                var node = nodes[n];
                var outputs = pattern.getOutputs();
                if (outputs.size() != 1) return false;
                var output = outputs.getFirst();
                if (output.amount() != node.getOutputPerCraft() || !output.what().equals(node.getWhat())) return false;
            }
            return true;
        }
    }
}
