package ae2.crafting.graph;

import ae2.api.config.Actionable;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftingCalculation;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.util.CollectionLoops;

import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;

public class DemandPropagation {
    /**
     * Rounds of going around a ring before giving it to the legacy tree, see {@link #fillRingRuns}. Each round takes
     * the remaining shortfall times the inverse of the ring's gain, so only a ring gaining very little needs many.
     */
    private static final int MAX_RING_ROUNDS = 100_000;
    private static final int RING_ROUNDS_PER_PAUSE = 1024;

    private final CraftingCalculation calculation;

    public DemandPropagation(CraftingCalculation calculation) {
        this.calculation = calculation;
    }

    /**
     * In a ring each node takes exactly one input made inside its component, so the component is a single cycle the
     * crafts go around, like 4 stone -> 5 bricks and 1 brick -> 2 stone. Native patterns make nothing but their own
     * output, so what goes around is fixed by the edges alone.
     *
     * @return the input of each node made inside the component, in component order, or null if the component is not a
     * ring of native patterns that makes more than it takes going around once
     */
    public static CraftingGraphEdge @Nullable [] ringEdges(CraftingGraphTopology topology,
                                                           CraftingGraphTopology.Component component) {
        var nodes = component.nodes();
        if (nodes.size() < 2) return null;
        var ring = new CraftingGraphEdge[nodes.size()];
        var made = BigInteger.ONE;
        var taken = BigInteger.ONE;
        for (int i = 0, iLimit = nodes.size(); i < iLimit; i++) {
            var node = nodes.get(i);
            if (node.getKind() != CraftingGraphNode.Kind.NATIVE_PATTERN || node.getLocalComponentId() >= 0
                || PseudoPatternDetails.isPseudo(node.getPattern()) || node.getOutputPerCraft() <= 0
                || node.getOutputs().size() != 1) {
                return null;
            }
            for (var edge : node.getInputs()) {
                var producer = edge.producer();
                if (producer == null || topology.getComponentId(producer) != component.id()) continue;
                if (ring[i] != null || edge.pseudoLane() || edge.amountPerCraft() <= 0
                    || !edge.inputKey().equals(producer.getWhat())) {
                    return null;
                }
                ring[i] = edge;
            }
            if (ring[i] == null) return null;
            made = made.multiply(BigInteger.valueOf(node.getOutputPerCraft()));
            taken = taken.multiply(BigInteger.valueOf(ring[i].amountPerCraft()));
        }
        // A ring breaking even or losing has no net output; the legacy tree reports which cycle
        return made.compareTo(taken) > 0 ? ring : null;
    }

    private static boolean hasRuns(long[] runs) {
        for (long times : runs) {
            if (times > 0) return true;
        }
        return false;
    }

    // Whether the stock of an item made in the ring covers one craft of the node taking it
    private static boolean canStart(CraftingGraphEdge[] ring, int[] consumer, long[] stock) {
        for (int i = 0; i < stock.length; i++) {
            if (stock[i] >= ring[consumer[i]].amountPerCraft()) return true;
        }
        return false;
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
        var sccPlan = graph.getSccPlan(component.id());
        if (sccPlan == null) {
            var localPlan = graph.getLocalComponentPlan(component.id());
            sccPlan = SccPlan.localPlan(component.id(), component.nodes(),
                localPlan == null ? KeyCounter.checked() : localPlan.boundaryDemands());
            graph.setSccPlan(component.id(), sccPlan);
        }
        sccPlan.restorePlanning();
    }

    private static void propagateLocalComponentBoundary(CraftingGraph graph, CraftingGraphTopology topology,
                                                        CraftingGraphTopology.Component component) {
        if (CollectionLoops.noneMatch(component.nodes(), node -> node.getDemandAmount() > 0)) return;
        var plan = graph.getLocalComponentPlan(component.id());
        if (plan == null) return;
        var sccPlan = graph.getSccPlan(component.id());
        var boundaryDemands = sccPlan == null ? plan.boundaryDemands() : sccPlan.boundaryDemands();
        boundaryDemands.forEach((entryKey, entryAmount) -> {
            long remaining = entryAmount;
            for (var node : component.nodes()) {
                for (var edge : node.getInputs()) {
                    if (edge.inputKey().equals(entryKey) && edge.producer() != null
                        && topology.getComponentId(edge.producer()) != component.id()) {
                        edge.producer().addDemandAmount(remaining);
                        remaining = 0;
                        break;
                    }
                }
                if (remaining == 0) break;
            }
        });
    }

    private static void propagateLocalUnitBoundary(CraftingGraphNode node, KeyCounter planned) {
        if (node.getProductionDemand() <= 0) return;
        var inputs = node.getInputs();
        planned.forEach((entryKey, entryAmount) -> {
            for (int i = 0, size = inputs.size(); i < size; i++) {
                var edge = inputs.get(i);
                if (edge.inputKey().equals(entryKey) && edge.producer() != null) {
                    edge.producer().addDemandAmount(entryAmount);
                    break;
                }
            }
        });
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
        var order = graph.getTopologicalOrder();
        var topology = graph.getTopology();
        var solvedComponents = new IntOpenHashSet();

        for (int n = 0, size = order.size(); n < size; n++) {
            var node = order.get(n);
            calculation.handlePausing();
            long times;
            int componentId = topology.getComponentId(node);
            boolean cyclic = componentId >= 0 && topology.getComponents().get(componentId).cyclic();
            if (cyclic) {
                if (solvedComponents.add(componentId)) {
                    var component = topology.getComponents().get(componentId);
                    solveCyclicComponent(graph, topology, component, inventory);
                    propagateLocalComponentBoundary(graph, topology, component);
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

            var inputs = node.getInputs();
            int inputCount = inputs.size();
            if (inventory != null && !node.isLocalUnit() && node.getPattern() != null && times > 0) {
                var outputs = node.getOutputs();
                for (int i = 0, count = outputs.size(); i < count; i++) {
                    var output = outputs.get(i);
                    if (output.what().equals(node.getWhat())) continue;
                    long made = KeyAmounts.multiply(output.what(), output.amount(), times);
                    for (int j = 0; j < inputCount; j++) {
                        var edge = inputs.get(j);
                        if (edge.inputKey().equals(output.what()))
                            made = KeyAmounts.subtract(output.what(), made, edge.reusedForCrafts(times));
                    }
                    inventory.insert(output.what(), made, Actionable.MODULATE);
                }
            }

            var planned = node.isLocalUnit() ? node.getPlannedBoundaryDemands() : null;
            if (planned != null) {
                propagateLocalUnitBoundary(node, planned);
                continue;
            }
            if (node.getLocalComponentId() >= 0) continue;
            for (int i = 0; i < inputCount; i++) {
                var edge = inputs.get(i);
                // A solved component already planned what its nodes take from each other.
                if (!edge.cycleCut() && edge.producer() != null
                    && !(cyclic && topology.getComponentId(edge.producer()) == componentId)) {
                    edge.producer().addDemandAmount(edge.requiredForCrafts(times));
                }
            }
        }
    }

    private void solveCyclicComponent(CraftingGraph graph, CraftingGraphTopology topology,
                                      CraftingGraphTopology.Component component,
                                      @Nullable CraftingSimulationState inventory) throws InterruptedException {
        // Multi-pattern components cannot be solved from graph edge weights alone: expanded legacy closure can select
        // patterns and account for remainders that are intentionally absent from the graph. Keep that transaction local,
        // unless the component is a simple ring of native patterns.
        if (component.nodes().size() != 1) {
            var ring = ringEdges(topology, component);
            if ((ring == null || !solveRing(graph, component, ring, inventory))
                && !solveFixedComponent(graph, topology, component, inventory)) {
                markLocalComponent(graph, component);
            }
            return;
        }

        var node = component.nodes().getFirst();
        var pattern = node.getPattern();
        if (pattern == null || node.isLocalUnit()) {
            markLocalComponent(graph, component);
            return;
        }

        CraftingGraphEdge feedback = null;
        for (var edge : node.getInputs()) {
            if (edge.producer() != null && topology.getComponentId(edge.producer()) == component.id()) {
                if (feedback != null || !edge.inputKey().equals(node.getWhat())) {
                    markLocalComponent(graph, component);
                    return;
                }
                feedback = edge;
            }
        }
        if (feedback == null) {
            markLocalComponent(graph, component);
            return;
        }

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
        boolean root = node == graph.getRootNode() || calculation.isBatchProductionTarget(node.getWhat());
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

    /**
     * Plans how often each node of a ring crafts: enough that its crafts and stock cover the demand from outside the
     * ring, what the next node of the ring takes and the reserve kept of what was stocked. The requested item is never
     * taken from storage, only what the ring takes back of it.
     * <p/>
     * The executor applies the ring in reverse component order, see {@link GraphExecutor}, so a node taking from one
     * applied after it cannot take that node's output yet. Such an input is cut: it only takes stock, or the seed the
     * ring is started from when no stock covers a craft, and the producer later leaves out what it takes.
     *
     * @return false if the ring needs too many rounds or crafts to plan natively
     */
    private boolean solveRing(CraftingGraph graph, CraftingGraphTopology.Component component, CraftingGraphEdge[] ring,
                              @Nullable CraftingSimulationState inventory) throws InterruptedException {
        var nodes = component.nodes();
        int count = nodes.size();
        var indexes = new Reference2IntOpenHashMap<CraftingGraphNode>(count);
        for (int i = 0; i < count; i++) indexes.put(nodes.get(i), i);
        // consumer[i] takes what node i makes
        int[] consumer = new int[count];
        for (int i = 0; i < count; i++) consumer[indexes.getInt(ring[i].producer())] = i;

        long reserveCrafts = this.calculation.getRecursiveIngredientReserveAmount();
        long[] demand = new long[count];
        long[] stock = new long[count];
        long[] reserve = new long[count];
        for (int i = 0; i < count; i++) {
            var node = nodes.get(i);
            demand[i] = Math.max(0, node.getDemandAmount());
            if (inventory != null) {
                // Nodes planned later are below the ring and cannot take its items, so the stock is not claimed
                stock[i] = inventory.extract(node.getWhat(), Long.MAX_VALUE, Actionable.SIMULATE);
                reserve[i] = Math.min(stock[i],
                    LongMath.saturatedMultiply(reserveCrafts, ring[consumer[i]].amountPerCraft()));
            }
        }

        var root = graph.getRootNode();
        long[] seed = new long[count];
        long[] runs = new long[count];
        if (!fillRingRuns(nodes, ring, consumer, root, demand, stock, seed, reserve, runs)) return false;
        if (hasRuns(runs) && !canStart(ring, consumer, stock)) {
            // Nothing stocked covers a craft: the ring starts from one craft of the first cut input, which is missing
            for (int i = 0; i < count; i++) {
                int producer = indexes.getInt(ring[i].producer());
                if (i > producer) {
                    seed[producer] = ring[i].amountPerCraft() - stock[producer];
                    // A borrowed batch target must still be there after the delivery takes its share.
                    if (calculation.isBatchProductionTarget(nodes.get(producer).getWhat())) {
                        reserve[producer] += seed[producer];
                    }
                    break;
                }
            }
            if (!fillRingRuns(nodes, ring, consumer, root, demand, stock, seed, reserve, runs)) return false;
        }

        var craftTimes = new Reference2LongOpenHashMap<CraftingGraphNode>(count);
        var plannedOutput = new Reference2LongOpenHashMap<CraftingGraphNode>(count);
        var takenByCycle = new Reference2LongOpenHashMap<CraftingGraphNode>(count);
        var seeds = new Reference2ObjectOpenHashMap<CraftingGraphEdge, SccPlan.SeedLedger>();
        for (int i = 0; i < count; i++) {
            var node = nodes.get(i);
            node.setCraftTimes(runs[i]);
            craftTimes.put(node, runs[i]);
            plannedOutput.put(node, KeyAmounts.multiply(node.getWhat(), node.getOutputPerCraft(), runs[i]));
            int producer = indexes.getInt(ring[i].producer());
            if (i > producer) {
                long taken = KeyAmounts.multiply(ring[i].inputKey(), ring[i].amountPerCraft(), runs[i]);
                long fromStorage = Math.min(LongMath.saturatedAdd(stock[producer], seed[producer]), taken);
                ring[i].markCycleCut(fromStorage);
                ring[i].setReserveDemand(0);
                takenByCycle.put(nodes.get(producer), taken - fromStorage);
                seeds.put(ring[i], new SccPlan.SeedLedger(fromStorage, 0, 0, 0));
            }
        }
        graph.setSccPlan(component.id(),
            SccPlan.ringPlan(component.id(), nodes, craftTimes, plannedOutput, seeds, takenByCycle));
        return true;
    }

    /**
     * Raises the crafts of each node of the ring until they cover what it has to make. Starting from none, they only
     * grow, and settle on the fewest that do since the ring makes more than it takes going around.
     */
    private boolean fillRingRuns(List<CraftingGraphNode> nodes, CraftingGraphEdge[] ring, int[] consumer,
                                 @Nullable CraftingGraphNode root, long[] demand, long[] stock, long[] seed,
                                 long[] reserve, long[] runs) throws InterruptedException {
        Arrays.fill(runs, 0);
        for (int round = 0; round < MAX_RING_ROUNDS; round++) {
            if (round % RING_ROUNDS_PER_PAUSE == RING_ROUNDS_PER_PAUSE - 1) {
                calculation.handlePausing();
            }
            boolean changed = false;
            for (int i = 0; i < runs.length; i++) {
                long taken = KeyAmounts.multiply(nodes.get(i).getWhat(), ring[consumer[i]].amountPerCraft(), runs[consumer[i]]);
                long internal = KeyAmounts.add(nodes.get(i).getWhat(), taken, reserve[i]);
                long supply = LongMath.saturatedAdd(stock[i], seed[i]);
                long needed = nodes.get(i) == root
                    ? KeyAmounts.add(nodes.get(i).getWhat(), demand[i], Math.max(0, internal - supply))
                    : Math.max(0, KeyAmounts.add(nodes.get(i).getWhat(), demand[i], internal) - supply);
                long times = divideCeil(needed, nodes.get(i).getOutputPerCraft());
                if (times != runs[i]) {
                    runs[i] = times;
                    changed = true;
                }
            }
            if (!changed) return true;
        }
        return false;
    }

    /**
     * Follow one circuit of required inputs. If x units must be produced here, the next producer
     * must make at least x * input / output + demand - stock. Compose those lower bounds exactly.
     * A bound x >= a*x + b with a >= 1 and b > 0 cannot have a nonnegative solution. Rounding,
     * additional inputs and startup seeds can only increase the requirement.
     */
    private static boolean diverges(List<CraftingGraphNode> nodes, Reference2IntOpenHashMap<CraftingGraphNode> indexes,
                                    long[] stock) {
        var path = new CraftingGraphEdge[nodes.size()];
        int index = 0;
        while (path[index] == null) {
            var edges = nodes.get(index).getInputs();
            for (int j = 0, size = edges.size(); j < size; j++) {
                var edge = edges.get(j);
                if (edge.producer() != null && edge.netInputPerCraft() > 0 && indexes.containsKey(edge.producer())) {
                    path[index] = edge;
                    break;
                }
            }
            if (path[index] == null) return false;
            index = indexes.getInt(path[index].producer());
        }
        // Alternative edges can make the selected circuit a proper subset of the SCC.
        // Ignore the incoming path and compose the bound exactly once around the circuit.
        int start = index;
        var inputs = BigInteger.ONE;
        var outputs = BigInteger.ONE;
        var deficit = BigInteger.ZERO;
        do {
            var edge = path[index];
            var input = BigInteger.valueOf(edge.netInputPerCraft());
            inputs = inputs.multiply(input);
            outputs = outputs.multiply(BigInteger.valueOf(nodes.get(index).getOutputPerCraft()));
            index = indexes.getInt(edge.producer());
            var shortfall = BigInteger.valueOf(nodes.get(index).getDemandAmount() - stock[index]);
            deficit = deficit.multiply(input).add(shortfall.multiply(outputs));
        } while (index != start);
        return inputs.compareTo(outputs) >= 0 && deficit.signum() > 0;
    }

    /**
     * Fixed-input components need quantities, not an expanded tree of repeated availability probes.
     */
    private boolean solveFixedComponent(CraftingGraph graph, CraftingGraphTopology topology,
                                        CraftingGraphTopology.Component component,
                                        @Nullable CraftingSimulationState inventory) throws InterruptedException {
        var nodes = component.nodes();
        int count = nodes.size();
        var indexes = new Reference2IntOpenHashMap<CraftingGraphNode>(count);
        var stock = new long[count];
        var runs = new long[count];
        for (int i = 0; i < count; i++) {
            var node = nodes.get(i);
            if ((node.isLocalUnit() && (!calculation.hasFixedFlow(node.getPattern())
                || "recursive-alternatives".equals(node.getLocalReason())))
                || node.getPattern() == null || node.getOutputPerCraft() <= 0
                || PseudoPatternDetails.isPseudo(node.getPattern())) return false;
            indexes.put(node, i);
            stock[i] = inventory == null ? 0 : inventory.getAvailableAmount(node.getWhat());
        }
        boolean settled = false;
        var consumed = new long[count];
        try {
            for (int round = 0; round < MAX_RING_ROUNDS; round++) {
                if ((round & 255) == 0) calculation.handlePausing();
                // Most components settle in a handful of passes. Prove divergence only on the slow path.
                if (round == 8 && diverges(nodes, indexes, stock)) return false;
                Arrays.fill(consumed, 0);
                for (int i = 0; i < count; i++) {
                    var edges = nodes.get(i).getInputs();
                    for (int j = 0, size = edges.size(); j < size; j++) {
                        var edge = edges.get(j);
                        if (edge.producer() == null || topology.getComponentId(edge.producer()) != component.id())
                            continue;
                        int producer = indexes.getInt(edge.producer());
                        // Saturating a diverging cycle would make consecutive rounds appear equal
                        // at Long.MAX_VALUE. Reject the speculative flow before it reaches execution.
                        consumed[producer] = KeyAmounts.add(edge.inputKey(), consumed[producer],
                            edge.requiredForCrafts(runs[i]));
                    }
                }
                boolean changed = false;
                for (int i = 0; i < count; i++) {
                    var node = nodes.get(i);
                    long needed = node == graph.getRootNode()
                        ? KeyAmounts.add(node.getWhat(), node.getDemandAmount(), Math.max(0, consumed[i] - stock[i]))
                        : Math.max(0, KeyAmounts.add(node.getWhat(), node.getDemandAmount(), consumed[i]) - stock[i]);
                    long times = Math.max(calculation.minimumCrafts(node.getPattern()), divideCeil(needed, node.getOutputPerCraft()));
                    if (times > Long.MAX_VALUE / node.getOutputPerCraft()) return false;
                    if (times != runs[i]) {
                        runs[i] = times;
                        changed = true;
                    }
                }
                if (!changed) {
                    settled = true;
                    break;
                }
            }
        } catch (AmountOverflowException overflow) {
            // These are speculative fixed-point iterates, not an accepted material requirement.
            // A lossy component is resolved by its bounded local transaction.
            return false;
        }
        if (!settled) return false;
        var root = graph.getRootNode();
        if (indexes.containsKey(root)) {
            int index = indexes.getInt(root);
            // Stored output can start a cycle, but it cannot make a zero-gain or losing batch productive.
            if (consumed[index] > 0 && consumed[index] >= runs[index] * root.getOutputPerCraft()) return false;
        }
        var craftTimes = new Reference2LongOpenHashMap<CraftingGraphNode>(count);
        var output = new Reference2LongOpenHashMap<CraftingGraphNode>(count);
        var taken = new Reference2LongOpenHashMap<CraftingGraphNode>(count);
        var seeds = new Reference2ObjectOpenHashMap<CraftingGraphEdge, SccPlan.SeedLedger>();
        for (int i = 0; i < count; i++) {
            var node = nodes.get(i);
            node.setCraftTimes(runs[i]);
            craftTimes.put(node, runs[i]);
            output.put(node, KeyAmounts.multiply(node.getWhat(), runs[i], node.getOutputPerCraft()));
            for (var edge : node.getInputs()) {
                if (edge.producer() == null || topology.getComponentId(edge.producer()) != component.id()) continue;
                int producer = indexes.getInt(edge.producer());
                if (i <= producer) continue;
                long needed = edge.requiredForCrafts(runs[i]);
                long available = Math.min(stock[producer], needed);
                stock[producer] -= available;
                edge.markCycleCut(available);
                taken.addTo(edge.producer(), needed - available);
                seeds.put(edge, new SccPlan.SeedLedger(available, 0, 0, 0));
            }
        }
        graph.setSccPlan(component.id(), SccPlan.ringPlan(component.id(), nodes, craftTimes, output, seeds, taken));
        return true;
    }
}
