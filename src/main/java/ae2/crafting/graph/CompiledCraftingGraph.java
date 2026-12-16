package ae2.crafting.graph;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyAmounts;
import ae2.crafting.CraftingCalculation;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.helpers.patternprovider.PseudoPatternDetails;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import org.jetbrains.annotations.Nullable;

/**
 * Structural program for exact, single-output DAGs. Each attempt owns all mutable numeric storage.
 */
public final class CompiledCraftingGraph {
    private final CraftingGraphNode[] nodes;
    private final AEKey[] materials;
    private final int[] order, nodeMaterials, offsets, inputMaterials, producers;
    private final long[] amounts;
    private final CraftingGraphEdge[] edges;
    private final int root;
    private final Reference2IntOpenHashMap<IPatternDetails> patternNodes;

    private CompiledCraftingGraph(CraftingGraph graph, CraftingGraphNode[] nodes, int root) {
        this.nodes = nodes;
        this.root = root;
        patternNodes = new Reference2IntOpenHashMap<>(nodes.length);
        patternNodes.defaultReturnValue(-1);
        var ids = new Object2IntOpenHashMap<AEKey>(nodes.length);
        ids.defaultReturnValue(-1);
        var keys = new ObjectArrayList<AEKey>(nodes.length);
        nodeMaterials = new int[nodes.length];
        offsets = new int[nodes.length + 1];
        for (int n = 0; n < nodes.length; n++) {
            patternNodes.put(nodes[n].getPattern(), n);
            nodeMaterials[n] = material(ids, keys, nodes[n].getWhat());
            offsets[n + 1] = Math.addExact(offsets[n], nodes[n].getInputs().size());
        }
        int count = offsets[nodes.length];
        inputMaterials = new int[count];
        producers = new int[count];
        amounts = new long[count];
        edges = new CraftingGraphEdge[count];
        for (int n = 0; n < nodes.length; n++) {
            var inputs = nodes[n].getInputs();
            for (int i = 0, size = inputs.size(); i < size; i++) {
                var edge = inputs.get(i);
                int e = offsets[n] + i;
                edges[e] = edge;
                inputMaterials[e] = material(ids, keys, edge.inputKey());
                producers[e] = edge.producer() == null ? -1 : edge.producer().getOrdinal();
                amounts[e] = edge.amountPerCraft();
            }
        }
        materials = keys.toArray(AEKey[]::new);
        var sorted = graph.getTopologicalOrder();
        order = new int[sorted.size()];
        for (int i = 0; i < order.length; i++) order[i] = sorted.get(i).getOrdinal();
    }

    static @Nullable CompiledCraftingGraph compile(CraftingGraph graph) {
        var root = graph.getRootNode();
        if (root == null || graph.hasAlternatives() || graph.getTopology().isCondensed()) return null;
        var nodes = graph.getAllNodes().toArray(CraftingGraphNode[]::new);
        var produced = new ObjectOpenHashSet<AEKey>(nodes.length);
        for (var node : nodes) {
            var pattern = node.getPattern();
            if (node.getKind() != CraftingGraphNode.Kind.NATIVE_PATTERN || pattern == null
                || pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)
                || node.getOutputs().size() != 1 || node.getOutputPerCraft() <= 0
                || node.getOutputs().getFirst().amount() != node.getOutputPerCraft()
                || !node.getOutputs().getFirst().what().equals(node.getWhat()) || !produced.add(node.getWhat()))
                return null;
        }
        return new CompiledCraftingGraph(graph, nodes, root.getOrdinal());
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
        var attempt = new Attempt(calculation, false);
        for (int i = 0; i < materials.length; i++)
            attempt.initial[i] = inventory.extract(materials[i], Long.MAX_VALUE, Actionable.SIMULATE);
        return attempt;
    }

    /** For a fresh child of the network snapshot. Compiled edges only consume exact keys. */
    public Attempt newAttemptFromSnapshot(CraftingCalculation calculation, NetworkCraftingSimulationState snapshot) {
        var attempt = new Attempt(calculation, true);
        if (snapshot.getSnapshotEntryCount() != 0) {
            for (int i = 0; i < materials.length; i++) attempt.initial[i] = snapshot.getSnapshotAmount(materials[i]);
        }
        return attempt;
    }

    public final class Attempt {
        private final CraftingCalculation calculation;
        private final long[] initial = new long[materials.length];
        private final long[] planning = new long[nodes.length * 2];
        private final boolean freshInventory;
        private boolean propagated, applied, completed;
        private int activeNodes;

        private Attempt(CraftingCalculation calculation, boolean freshInventory) {
            this.calculation = calculation;
            this.freshInventory = freshInventory;
            planning[root * 2] = nodes[root].getDemandAmount();
        }

        public void propagate() throws InterruptedException {
            if (propagated || applied) throw new IllegalStateException("Indexed attempt already used");
            propagated = true;
            for (int n : order) {
                calculation.handlePausing();
                var node = nodes[n];
                int material = nodeMaterials[n];
                long demand = planning[n * 2];
                // Compilation requires distinct outputs. Each stock entry is debited by a single producer.
                if (n != root) demand -= Math.min(initial[material], demand);
                long unit = node.getOutputPerCraft();
                long minimum = calculation.minimumCrafts(node.getPattern());
                long times = Math.max(minimum, demand == 0 ? 0 : 1 + (demand - 1) / unit);
                planning[n * 2 + 1] = times;
                if (times > 0) activeNodes++;
                node.setDemandAmount(planning[n * 2]);
                node.setProductionDemand(Math.max(demand,
                    KeyAmounts.multiply(node.getWhat(), minimum, unit)));
                node.setCraftTimes(times);
                for (int e = offsets[n]; e < offsets[n + 1]; e++) {
                    int producer = producers[e];
                    if (producer >= 0)
                        planning[producer * 2] = KeyAmounts.add(materials[inputMaterials[e]], planning[producer * 2],
                            KeyAmounts.multiply(materials[inputMaterials[e]], amounts[e], times));
                }
            }
        }

        public CraftingGraphDisplaySnapshot.Builder apply(CraftingGraph graph, CraftingSimulationState inventory) throws InterruptedException {
            if (!propagated || applied)
                throw new IllegalStateException("Indexed attempt must be applied once after propagation");
            applied = true;
            var snapshot = CraftingGraphDisplaySnapshot.builder(graph);
            inventory.prepareCraftingCapacity(activeNodes);
            long[] held = initial.clone(), required = new long[materials.length];
            for (int index = order.length - 1; index >= 0; index--) {
                calculation.handlePausing();
                int n = order[index];
                var node = nodes[n];
                long times = planning[n * 2 + 1];
                if (times == 0) continue;
                for (int e = offsets[n]; e < offsets[n + 1]; e++) {
                    int id = inputMaterials[e];
                    var key = materials[id];
                    inventory.addStackBytes(key, amounts[e], times);
                    long needed = KeyAmounts.multiply(key, amounts[e], times);
                    long taken = Math.min(held[id], needed);
                    held[id] -= taken;
                    // A producer runs before every consumer and only once. The increase in stock
                    // drawdown is exactly the part of this edge not supplied by that producer.
                    long previous = required[id];
                    required[id] = Math.max(previous, initial[id] - held[id]);
                    snapshot.recordIndexedEdge(edges[e], required[id] - previous, needed - taken);
                    if (taken < needed) calculation.addMissing(key, needed - taken);
                }
                int id = nodeMaterials[n];
                long made = KeyAmounts.multiply(materials[id], node.getOutputPerCraft(), times);
                held[id] = KeyAmounts.add(materials[id], held[id], made);
                inventory.addCrafting(node.getPattern(), times);
                inventory.addBytes(times);
            }
            for (int i = 0; i < materials.length; i++) {
                if (freshInventory && initial[i] == held[i] && required[i] == 0) continue;
                inventory.applyIndexedResult(materials[i], initial[i], held[i], required[i]);
            }
            inventory.addStackBytes(nodes[root].getWhat(), planning[root * 2], 1);
            snapshot.sealIndexed(planning[root * 2], planning);
            completed = true;
            return snapshot;
        }

        /**
         * Each distinct output's product was checked during apply. Reuse that fact only for these exact counts and outputs.
         */
        public boolean verifiesOutputAmounts(Object2LongMap<IPatternDetails> crafts) {
            if (!completed || crafts.size() != activeNodes) return false;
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
