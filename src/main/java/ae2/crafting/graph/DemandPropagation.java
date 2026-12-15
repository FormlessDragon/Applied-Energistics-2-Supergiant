package ae2.crafting.graph;

import ae2.api.config.Actionable;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftingCalculation;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.api.stacks.AEKey;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;

import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.List;

public class DemandPropagation {
    private static final int MAX_RING_ROUNDS = 100_000;
    private final CraftingCalculation calculation;

    public DemandPropagation(CraftingCalculation calculation) {
        this.calculation = calculation;
    }

    private static SccPlan nativePlan(CraftingGraphTopology.Component component, CraftingGraphNode node,
                                      CraftingGraphEdge feedback, long seedRequired, long craftTimes,
                                      long plannedOutput, long reserve) {
        var craftTimesByNode = new Reference2LongOpenHashMap<CraftingGraphNode>();
        craftTimesByNode.put(node, craftTimes);
        var plannedOutputByNode = new Reference2LongOpenHashMap<CraftingGraphNode>();
        plannedOutputByNode.put(node, plannedOutput);
        var seeds = new Reference2ObjectOpenHashMap<CraftingGraphEdge, SccPlan.SeedLedger>();
        seeds.put(feedback, new SccPlan.SeedLedger(seedRequired, 0, 0, reserve));
        return SccPlan.nativePlan(component.id(), component.nodes(), craftTimesByNode, plannedOutputByNode, seeds);
    }

    private static void markLocalComponent(CraftingGraph graph, CraftingGraphTopology.Component component) {
        for (var node : component.nodes()) {
            node.setLocalComponentId(component.id());
            node.setCraftTimes(0);
        }
        installLocalPlan(graph, component);
    }

    private static void installLocalPlan(CraftingGraph graph, CraftingGraphTopology.Component component) {
        var sccPlan = graph.getSccPlan(component.id());
        if (sccPlan == null) {
            var localPlan = graph.getLocalComponentPlan(component.id());
            sccPlan = SccPlan.localPlan(component.id(), component.nodes(),
                localPlan == null ? KeyCounter.checked() : localPlan.boundaryDemands());
            graph.setSccPlan(component.id(), sccPlan);
        }
        sccPlan.restorePlanning();
    }

    /** Each boundary key belongs to the first eligible external producer in component order. */
    private static final class Boundary {
        final List<CraftingGraphNode> members;
        final CraftingGraphTopology topology;
        final int component;
        final KeyCounter demands;
        final ObjectOpenHashSet<AEKey> assigned = new ObjectOpenHashSet<>();
        int index, edge;
        boolean active;

        Boundary(List<CraftingGraphNode> members, CraftingGraphTopology topology, int component, KeyCounter demands) {
            this.members = members;
            this.topology = topology;
            this.component = component;
            this.demands = demands;
            active = component < 0;
        }

        boolean advance() {
            if (index >= members.size()) return false;
            var node = members.get(index);
            if (!active) {
                if (node.getDemandAmount() > 0) {
                    active = true;
                    index = 0;
                } else index++;
            } else if (edge == node.getInputs().size()) {
                index++;
                edge = 0;
            } else {
                var input = node.getInputs().get(edge++);
                var producer = input.producer();
                if (producer != null && (component < 0 || topology.getComponentId(producer) != component)
                    && assigned.add(input.inputKey())) {
                    long amount = demands.get(input.inputKey());
                    if (amount != 0) producer.addDemandAmount(amount);
                }
            }
            return true;
        }
    }

    private static long divideCeil(long dividend, long divisor) {
        if (dividend <= 0 || divisor <= 0) return 0;
        return 1 + (dividend - 1) / divisor;
    }

    public void propagate(CraftingGraph graph) throws InterruptedException {
        propagate(graph, null);
    }

    public void propagate(CraftingGraph graph, @Nullable CraftingSimulationState inventory)
        throws InterruptedException {
        var cursor = start(graph, inventory);
        while (cursor.advance()) calculation.handlePausing();
    }

    public Cursor start(CraftingGraph graph, @Nullable CraftingSimulationState inventory) {
        return new Cursor(graph, inventory);
    }

    /** Component membership is retained while the VM walks nodes in topological order. */
    public final class Cursor {
        private final CraftingGraph graph;
        private final CraftingSimulationState inventory;
        private final CraftingGraphTopology topology;
        private final IntOpenHashSet solvedComponents = new IntOpenHashSet();
        private final java.util.Iterator<CraftingGraphNode> order;

        private Cursor(CraftingGraph graph, CraftingSimulationState inventory) {
            this.graph = graph;
            this.inventory = inventory;
            topology = graph.getTopology();
            order = graph.getTopologicalOrder().iterator();
        }

        private ComponentSolver solver;
        private Boundary boundary;
        private CraftingGraphNode pending, emitting;
        private GenericStack byproduct;
        private int outputIndex, inputIndex;
        private long made;

        /** Return byproducts before forwarding demand to any external producer. */
        private void propagateNext() {
            var node = emitting;
            long times = node.getCraftTimes();
            if (byproduct != null) {
                if (inputIndex < node.getInputs().size()) {
                    var edge = node.getInputs().get(inputIndex++);
                    if (edge.inputKey().equals(byproduct.what()))
                        made = KeyAmounts.subtract(byproduct.what(), made, edge.reusedForCrafts(times));
                } else {
                    inventory.insert(byproduct.what(), made, Actionable.MODULATE);
                    byproduct = null;
                    inputIndex = 0;
                }
            } else if (outputIndex < node.getOutputs().size()) {
                var output = node.getOutputs().get(outputIndex++);
                if (!output.what().equals(node.getWhat())) {
                    byproduct = output;
                    made = KeyAmounts.multiply(output.what(), output.amount(), times);
                }
            } else if (node.getLocalComponentId() >= 0 || inputIndex == node.getInputs().size()) {
                emitting = null;
            } else {
                var edge = node.getInputs().get(inputIndex++);
                if (!edge.cycleCut() && edge.producer() != null
                    && !(topology.isCyclic(node) && topology.getComponentId(edge.producer()) == topology.getComponentId(node))) {
                    edge.producer().addDemandAmount(edge.requiredForCrafts(times));
                }
                if (inputIndex == node.getInputs().size()) emitting = null;
            }
        }

        public boolean advance() throws InterruptedException {
            if (emitting != null) {
                propagateNext();
                return true;
            }
            if (boundary != null) {
                if (!boundary.advance()) boundary = null;
                return true;
            }
            if (solver != null) {
                if (solver.advance()) return true;
                int id = solver.component.id();
                var plan = graph.getLocalComponentPlan(id);
                if (plan != null) {
                    var scc = graph.getSccPlan(id);
                    boundary = new Boundary(solver.nodes, topology, id,
                        scc == null ? plan.boundaryDemands() : scc.boundaryDemands());
                }
                solver = null;
                return true;
            }
            if (pending == null && !order.hasNext()) return false;
            var node = pending == null ? order.next() : pending;
            pending = null;
            long times;
            if (topology.isCyclic(node)) {
                int componentId = topology.getComponentId(node);
                if (solvedComponents.add(componentId)) {
                    var component = topology.getComponents().get(componentId);
                    pending = node;
                    solver = new ComponentSolver(graph, topology, component, inventory);
                    return true;
                }
                times = node.getCraftTimes();
            } else {
                long demand = node.getDemandAmount();
                if (inventory != null && node != graph.getRootNode() && !node.isEmitter() && !node.isExternalLeaf()) {
                    long available = inventory.extract(node.getWhat(), demand, Actionable.MODULATE);
                    demand = Math.max(0, demand - available);
                }
                node.setProductionDemand(Math.max(demand, KeyAmounts.multiply(node.getWhat(),
                    calculation.minimumCrafts(node.getPattern()), node.getOutputPerCraft())));
                times = Math.max(calculation.minimumCrafts(node.getPattern()), divideCeil(demand, node.getOutputPerCraft()));
                node.setCraftTimes(times);
            }

            var planned = node.isLocalUnit() ? node.getPlannedBoundaryDemands() : null;
            if (planned != null) {
                if (node.getProductionDemand() > 0) boundary = new Boundary(List.of(node), topology, -1, planned);
                return true;
            }
            var outputs = node.getOutputs();
            boolean returns = inventory != null && !node.isLocalUnit() && node.getPattern() != null && times > 0
                && (outputs.size() > 1 || !outputs.isEmpty() && !outputs.getFirst().what().equals(node.getWhat()));
            if (returns || node.getLocalComponentId() < 0 && !node.getInputs().isEmpty()) {
                emitting = node;
                inputIndex = 0;
                outputIndex = returns ? 0 : outputs.size();
            }
            return true;
        }
    }

    private void solveSelfLoop(CraftingGraph graph, CraftingGraphTopology.Component component,
                               CraftingSimulationState inventory, CraftingGraphEdge feedback) throws InterruptedException {
        var node = component.nodes().getFirst();
        var pattern = node.getPattern();
        long totalDemand = Math.max(0, node.getDemandAmount());
        long demand = totalDemand;
        long stock = inventory == null ? 0 : inventory.extract(node.getWhat(), Long.MAX_VALUE, Actionable.SIMULATE);
        if (inventory != null && node != graph.getRootNode()) {
            long available = inventory.extract(node.getWhat(), demand, Actionable.MODULATE);
            demand = Math.max(0, demand - available);
        }
        long directNet = LongMath.saturatedSubtract(node.getOutputPerCraft(), feedback.amountPerCraft());
        long expandedNet = calculation.getExpandedPatternNetOutput(pattern, node.getWhat());
        var batch = calculation.getRecursivePatternBatch(pattern, node.getWhat());

        if (demand == 0 && calculation.minimumCrafts(pattern) == 0) {
            node.setCraftTimes(0);
            feedback.markCycleCut(0);
            feedback.setReserveDemand(Math.max(0, directNet));
            graph.setSccPlan(component.id(), nativePlan(component, node, feedback, 0, 0, 0, Math.max(0, directNet)));
            return;
        }

        // A closure without any positive net output can never grow the inventory by crafting: only the real seed
        // inventory can satisfy the demand. Serve it natively as a seed-only plan instead of falling back to a legacy
        // transaction; execution records the actually allocated/missing seed amounts.
        if (expandedNet <= 0 && !calculation.hasPositiveRecursiveNet(pattern)) {
            node.setCraftTimes(0);
            // Intermediate demand can use stock directly. A root request must be newly produced; a zero-gain
            // loop cannot fulfill it from stock. An empty root plan is reported missing by final validation.
            long seedDemand = node == graph.getRootNode() ? 0 : totalDemand;
            feedback.markCycleCut(seedDemand);
            long reserve = seedDemand == 0 ? 0 : Math.max(1, feedback.amountPerCraft());
            feedback.setReserveDemand(reserve);
            graph.setSccPlan(component.id(), nativePlan(component, node, feedback, seedDemand, 0, seedDemand, reserve));
            return;
        }

        if (expandedNet != directNet || batch.rootTimes() != 1 || batch.netOutput() != directNet) {
            // Zero/negative-net recursion and expanded closures that differ from the single-pattern self-loop cannot
            // be expressed by the native closed form. The component-local legacy transaction records any seed
            // shortfall explicitly instead of silently treating it as fulfilled.
            markLocalComponent(graph, component);
            return;
        }

        // From here on the direct net is positive: non-positive nets never pass the expanded/batch guard above,
        // because getRecursivePatternBatch falls back to a positive direct output for them.
        long seedCapacity = feedback.amountPerCraft();
        boolean root = node == graph.getRootNode();
        long seedRequired = root ? seedCapacity : Math.min(totalDemand, seedCapacity);
        // Stock already includes the seed. Only a seed we must supply externally reduces the deficit again.
        // The requested output is new production: even when it is also the seed, stock cannot satisfy the request.
        long missingSeed = Math.max(0, seedRequired - stock);
        long batches = Math.max(calculation.minimumCrafts(pattern),
            divideCeil(root ? demand : Math.max(0, demand - missingSeed), directNet));
        long plannedOutput = KeyAmounts.add(node.getWhat(), seedRequired,
            KeyAmounts.multiply(node.getWhat(), batches, directNet));
        node.setCraftTimes(batches);
        feedback.markCycleCut(seedRequired);
        feedback.setReserveDemand(directNet);
        graph.setSccPlan(component.id(), nativePlan(component, node, feedback, seedRequired, batches, plannedOutput,
            directNet));
    }


    /** Each instruction visits one node or edge. Iterates remain private until convergence. */
    private final class ComponentSolver {
        enum Phase { START, FEEDBACK, CLASSIFY, LINK, STOCK, RING, SEED, FIXED, FLOW, UPDATE, WRITE, CUT, LOCAL, DONE }

        final CraftingGraph graph;
        final CraftingGraphTopology topology;
        final CraftingGraphTopology.Component component;
        final CraftingSimulationState inventory;
        final List<CraftingGraphNode> nodes;
        final int size;
        final Reference2IntOpenHashMap<CraftingGraphNode> indexes = new Reference2IntOpenHashMap<>();
        final Reference2LongOpenHashMap<CraftingGraphNode> times = new Reference2LongOpenHashMap<>();
        final Reference2LongOpenHashMap<CraftingGraphNode> outputs = new Reference2LongOpenHashMap<>();
        final Reference2LongOpenHashMap<CraftingGraphNode> taken = new Reference2LongOpenHashMap<>();
        final Reference2ObjectOpenHashMap<CraftingGraphEdge, SccPlan.SeedLedger> seeds = new Reference2ObjectOpenHashMap<>();
        final CraftingGraphEdge[] ring;
        final int[] consumer;
        final long[] stock, reserve, seed, runs, consumed;
        Phase phase = Phase.START;
        int i, edgeIndex, round;
        boolean changed, active, canStart, seeded, fixed;

        ComponentSolver(CraftingGraph graph, CraftingGraphTopology topology, CraftingGraphTopology.Component component,
                        CraftingSimulationState inventory) {
            this.graph = graph;
            this.topology = topology;
            this.component = component;
            this.inventory = inventory;
            nodes = component.nodes();
            size = nodes.size();
            ring = new CraftingGraphEdge[size];
            consumer = new int[size];
            stock = new long[size];
            reserve = new long[size];
            seed = new long[size];
            runs = new long[size];
            consumed = new long[size];
        }

        private void begin(Phase next) {
            phase = next;
            i = edgeIndex = 0;
        }

        private boolean internal(CraftingGraphEdge edge) {
            return edge.producer() != null && topology.getComponentId(edge.producer()) == component.id();
        }

        private BigInteger made = BigInteger.ONE, required = BigInteger.ONE;

        private void classify(CraftingGraphNode node) {
            if (node.getKind() != CraftingGraphNode.Kind.NATIVE_PATTERN || node.getLocalComponentId() >= 0
                || PseudoPatternDetails.isPseudo(node.getPattern()) || node.getOutputPerCraft() <= 0
                || node.getOutputs().size() != 1) {
                begin(Phase.FIXED);
                return;
            }
            if (edgeIndex < node.getInputs().size()) {
                var edge = node.getInputs().get(edgeIndex++);
                if (!internal(edge)) return;
                if (ring[i] != null || edge.pseudoLane() || edge.amountPerCraft() <= 0
                    || !edge.inputKey().equals(edge.producer().getWhat())) begin(Phase.FIXED);
                else ring[i] = edge;
                return;
            }
            if (ring[i] == null) {
                begin(Phase.FIXED);
                return;
            }
            indexes.put(node, i);
            made = made.multiply(BigInteger.valueOf(node.getOutputPerCraft()));
            required = required.multiply(BigInteger.valueOf(ring[i].amountPerCraft()));
            edgeIndex = 0;
            if (++i == size) begin(made.compareTo(required) > 0 ? Phase.LINK : Phase.FIXED);
        }

        boolean advance() throws InterruptedException {
            if (phase == Phase.DONE) return false;
            var node = nodes.get(i);
            switch (phase) {
                case START -> {
                    if (!calculation.cyclesEnabled()) {
                        graph.requireLegacyFallback();
                        begin(Phase.LOCAL);
                    } else if (size == 1) {
                        begin(node.getPattern() == null || node.isLocalUnit() ? Phase.LOCAL : Phase.FEEDBACK);
                    } else begin(Phase.CLASSIFY);
                }
                case FEEDBACK -> {
                    if (edgeIndex < node.getInputs().size()) {
                        var edge = node.getInputs().get(edgeIndex++);
                        if (internal(edge)) {
                            if (ring[0] != null || !edge.inputKey().equals(node.getWhat())) begin(Phase.LOCAL);
                            else ring[0] = edge;
                        }
                    } else if (ring[0] == null) begin(Phase.LOCAL);
                    else {
                        solveSelfLoop(graph, component, inventory, ring[0]);
                        begin(Phase.DONE);
                    }
                }
                case CLASSIFY -> classify(node);
                case LINK -> {
                    consumer[indexes.getInt(ring[i].producer())] = i;
                    if (++i == size) begin(Phase.STOCK);
                }
                case STOCK -> {
                    runs[i] = 0;
                    if (inventory != null && !seeded) {
                        stock[i] = inventory.extract(node.getWhat(), Long.MAX_VALUE, Actionable.SIMULATE);
                        long unit = ring[consumer[i]].amountPerCraft();
                        canStart |= stock[i] >= unit;
                        reserve[i] = Math.min(stock[i],
                            LongMath.saturatedMultiply(calculation.getRecursiveIngredientReserveAmount(), unit));
                    }
                    if (++i == size) begin(Phase.RING);
                }
                case RING -> {
                    long need = KeyAmounts.multiply(node.getWhat(), ring[consumer[i]].amountPerCraft(), runs[consumer[i]]);
                    update(node, KeyAmounts.add(node.getWhat(), need, reserve[i]),
                        LongMath.saturatedAdd(stock[i], seed[i]));
                }
                case SEED -> {
                    int producer = indexes.getInt(ring[i].producer());
                    if (i > producer) {
                        seed[producer] = ring[i].amountPerCraft() - stock[producer];
                        seeded = true;
                        round = 0;
                        begin(Phase.STOCK);
                    } else if (++i == size) begin(Phase.FIXED);
                }
                case FIXED -> {
                    fixed = true;
                    if ((node.isLocalUnit() && (!calculation.hasFixedFlow(node.getPattern())
                        || "recursive-alternatives".equals(node.getLocalReason())))
                        || node.getPattern() == null || node.getOutputPerCraft() <= 0
                        || PseudoPatternDetails.isPseudo(node.getPattern())) {
                        begin(Phase.LOCAL);
                        break;
                    }
                    indexes.put(node, i);
                    stock[i] = inventory == null ? 0 : inventory.getAvailableAmount(node.getWhat());
                    deficit = deficit.add(BigInteger.valueOf(node.getDemandAmount())).subtract(BigInteger.valueOf(stock[i]));
                    runs[i] = 0;
                    round = 0;
                    changed = false;
                    if (++i == size) begin(Phase.FLOW);
                }
                case FLOW, UPDATE -> {
                    try {
                        if (phase == Phase.UPDATE) {
                            update(node, consumed[i], stock[i]);
                        } else if (edgeIndex < node.getInputs().size()) {
                            var edge = node.getInputs().get(edgeIndex++);
                            if (internal(edge)) {
                                if (round == 0) internalCost = LongMath.saturatedAdd(internalCost,
                                    edge.minimumConsumptionPerCraft());
                                int producer = indexes.getInt(edge.producer());
                                consumed[producer] = KeyAmounts.add(edge.inputKey(), consumed[producer],
                                    edge.requiredForCrafts(runs[i]));
                            }
                        } else {
                            edgeIndex = 0;
                            if (round == 0) {
                                nonGrowing &= internalCost >= node.getOutputPerCraft();
                                internalCost = 0;
                            }
                            // Summing all node constraints cancels internal production. If every craft costs
                            // at least its output, no finite fixed point can cover a positive external deficit.
                            if (++i == size) begin(nonGrowing && deficit.signum() > 0 ? Phase.LOCAL : Phase.UPDATE);
                        }
                    } catch (AmountOverflowException divergent) {
                        begin(Phase.LOCAL);
                    }
                }
                case WRITE -> {
                    node.setCraftTimes(runs[i]);
                    times.put(node, runs[i]);
                    outputs.put(node, KeyAmounts.multiply(node.getWhat(), runs[i], node.getOutputPerCraft()));
                    phase = Phase.CUT;
                }
                case CUT -> {
                    if (edgeIndex < node.getInputs().size()) {
                        var edge = node.getInputs().get(edgeIndex++);
                        if (internal(edge)) cut(edge);
                    } else if (++i < size) {
                        edgeIndex = 0;
                        phase = Phase.WRITE;
                    } else {
                        graph.setSccPlan(component.id(),
                            SccPlan.ringPlan(component.id(), nodes, times, outputs, seeds, taken));
                        begin(Phase.DONE);
                    }
                }
                case LOCAL -> {
                    node.setLocalComponentId(component.id());
                    node.setCraftTimes(0);
                    if (++i == size) {
                        if (calculation.cyclesEnabled()) installLocalPlan(graph, component);
                        begin(Phase.DONE);
                    }
                }
                default -> throw new IllegalStateException();
            }
            return true;
        }

        private boolean losingRoot;
        private boolean nonGrowing = true;
        private BigInteger deficit = BigInteger.ZERO;
        private long internalCost;

        private void update(CraftingGraphNode node, long internal, long supply) {
            long demand = fixed ? node.getDemandAmount() : Math.max(0, node.getDemandAmount());
            long needed = node == graph.getRootNode()
                ? KeyAmounts.add(node.getWhat(), demand, Math.max(0, internal - supply))
                : Math.max(0, KeyAmounts.add(node.getWhat(), demand, internal) - supply);
            long count = divideCeil(needed, node.getOutputPerCraft());
            if (fixed) {
                count = Math.max(calculation.minimumCrafts(node.getPattern()), count);
                if (count > Long.MAX_VALUE / node.getOutputPerCraft()) {
                    begin(Phase.LOCAL);
                    return;
                }
                if (node == graph.getRootNode()) losingRoot = internal > 0 && internal >= count * node.getOutputPerCraft();
                consumed[i] = 0;
            }
            active |= count > 0;
            changed |= count != runs[i];
            runs[i] = count;
            if (++i < size) return;
            if (changed) {
                changed = false;
                if (++round >= MAX_RING_ROUNDS) begin(fixed ? Phase.LOCAL : Phase.FIXED);
                else begin(fixed ? Phase.FLOW : Phase.RING);
            } else if (fixed && losingRoot) begin(Phase.LOCAL);
            else if (!fixed && active && !canStart && !seeded) begin(Phase.SEED);
            else begin(Phase.WRITE);
        }

        private void cut(CraftingGraphEdge edge) {
            int producer = indexes.getInt(edge.producer());
            if (i <= producer) return;
            long need = fixed ? edge.requiredForCrafts(runs[i])
                : KeyAmounts.multiply(edge.inputKey(), edge.amountPerCraft(), runs[i]);
            long available = Math.min(need, fixed ? stock[producer]
                : LongMath.saturatedAdd(stock[producer], seed[producer]));
            if (fixed) stock[producer] -= available;
            else edge.setReserveDemand(0);
            edge.markCycleCut(available);
            taken.addTo(edge.producer(), need - available);
            seeds.put(edge, new SccPlan.SeedLedger(available, 0, 0, 0));
        }
    }
}
