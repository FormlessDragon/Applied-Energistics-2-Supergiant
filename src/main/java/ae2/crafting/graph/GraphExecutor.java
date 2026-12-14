package ae2.crafting.graph;

import ae2.api.config.Actionable;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftBranchFailure;
import ae2.crafting.CraftingCalculation;
import ae2.crafting.inv.ChildCraftingSimulationState;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.List;
import java.util.Objects;

public class GraphExecutor {
    private final CraftingCalculation calc;
    private final CraftingGraph graph;

    public GraphExecutor(CraftingCalculation calc, CraftingGraph graph) {
        this.calc = calc;
        this.graph = graph;
    }

    private static void ensurePlannedBoundaryCovers(CraftingGraphNode node,
                                                    KeyCounter actual) {
        var planned = node.getPlannedBoundaryDemands();
        if (planned == null) {
            throw new IllegalStateException("Local crafting unit has no boundary plan for " + node.getWhat());
        }
        for (var entry : actual) {
            if (entry.getLongValue() > planned.get(entry.getKey())) throw new LocalBoundaryChanged(node, actual);
        }
    }

    private static CraftingGraphEdge findBoundaryEdge(CraftingGraphNode node, AEKey key) {
        for (var edge : node.getInputs()) {
            if (edge.inputKey().equals(key)) return edge;
        }
        return null;
    }

    private static CraftingGraphEdge findBoundaryEdge(CraftingGraphTopology topology, int componentId,
                                                      List<CraftingGraphNode> nodes, AEKey key) {
        for (var node : nodes) {
            for (var edge : node.getInputs()) {
                if (edge.inputKey().equals(key)
                    && (edge.producer() == null || topology.getComponentId(edge.producer()) != componentId)) {
                    return edge;
                }
            }
        }
        return null;
    }

    private static boolean hasCycleSeed(CraftingGraphNode node) {
        for (var edge : node.getInputs()) {
            if (edge.cycleCut() && edge.seedDemand() > 0) return true;
        }
        return false;
    }

    public CraftingGraphDisplaySnapshot.Builder applyGraph(CraftingSimulationState inv) throws InterruptedException {
        var cursor = start(inv);
        while (cursor.advance()) calc.handlePausing();
        return cursor.seal();
    }

    public Cursor start(CraftingSimulationState inv) { return new Cursor(inv); }

    /** Reverse application preserves the inventory, component membership and display ledger across slices. */
    public final class Cursor {
        private final CraftingSimulationState inv;
        private final java.util.List<CraftingGraphNode> order = graph.getTopologicalOrder();
        private final CraftingGraphDisplaySnapshot.Builder snapshot = CraftingGraphDisplaySnapshot.builder(graph);
        private final IntOpenHashSet appliedComponents = new IntOpenHashSet();
        private int index = order.size();
        private CraftingCalculation.Preview<LocalComponentPlan> componentPreview;
        private CraftingCalculation.Preview<LocalPatternPlan> unitPreview;
        private KeyCounter planned;
        private CraftingGraphNode pending;
        private NativeNode nativeNode;

        private Cursor(CraftingSimulationState inv) { this.inv = inv; }

        public boolean advance() throws InterruptedException {
            if (nativeNode != null) {
                if (nativeNode.advance()) nativeNode = null;
                return true;
            }
            if (pending != null) {
                try {
                    if (componentPreview != null) {
                        var actual = componentPreview.advance();
                        if (actual == null) return true;
                        var demands = actual.boundaryDemands();
                        for (var entry : demands)
                            if (entry.getLongValue() > planned.get(entry.getKey()))
                                throw new LocalBoundaryChanged(pending, demands);
                        applyLocalComponent(pending.getLocalComponentId(), inv, snapshot, actual);
                        componentPreview = null;
                        planned = null;
                    } else {
                        var plan = unitPreview.advance();
                        if (plan == null) return true;
                        applyLocalUnit(pending, inv, snapshot, plan);
                        unitPreview = null;
                    }
                    pending = null;
                    return true;
                } catch (CraftBranchFailure failure) {
                    throw new IllegalStateException("Local plan refresh failed for " + pending.getWhat(), failure);
                }
            }
            if (index == 0) return false;
            var node = order.get(--index);
            if (node.getLocalComponentId() >= 0) {
                if (appliedComponents.add(node.getLocalComponentId())) {
                    int id = node.getLocalComponentId();
                    var plan = graph.getLocalComponentPlan(id);
                    if (plan == null) throw new IllegalStateException("Missing component plan " + id);
                    if (plan.canApplyTo(inv)) applyLocalComponent(id, inv, snapshot, plan);
                    else {
                        calc.recordLocalReplan();
                        var members = graph.getTopology().getComponents().get(id).nodes();
                        pending = members.getFirst();
                        planned = graph.getSccPlan(id).boundaryDemands();
                        componentPreview = calc.startComponent(members, inv);
                    }
                }
                return true;
            }
            if (node.isExternalLeaf()) {
                boolean root = node == graph.getRootNode();
                inv.addStackBytes(node.getWhat(), 1, node.getDemandAmount());
                long extracted = root ? 0 : inv.extract(node.getWhat(), node.getDemandAmount(), Actionable.MODULATE);
                long missing = node.getDemandAmount() - extracted;
                snapshot.recordNode(node);
                snapshot.recordExternal(node, extracted);
                snapshot.recordMissing(node, missing);
                if (missing > 0) calc.addMissing(node.getWhat(), missing);
                return true;
            }
            snapshot.recordNode(node);
            if (node.getCraftTimes() == 0 && !hasCycleSeed(node)) return true;
            var componentPlan = graph.getTopology().isCyclic(node)
                ? graph.getSccPlan(graph.getTopology().getComponentId(node)) : null;
            if (node.isLocalUnit() && (componentPlan == null || componentPlan.local())) {
                var plan = graph.getLocalUnitPlan(node);
                if (plan == null || !plan.canApplyTo(inv) || plan.requestedAmount() != node.getProductionDemand()) {
                    calc.recordLocalReplan();
                    pending = node;
                    unitPreview = calc.startUnit(node.getWhat(), node.getPatternCandidates(), node.getProductionDemand(), inv);
                } else applyLocalUnit(node, inv, snapshot, plan);
            } else {
                if (node.isEmitter()) applyEmitter(node, inv, snapshot, node.getCraftTimes(), node == graph.getRootNode());
                else nativeNode = new NativeNode(node, inv, snapshot, componentPlan);
            }
            return true;
        }

        public CraftingGraphDisplaySnapshot.Builder seal() {
            if (index != 0 || pending != null || nativeNode != null) throw new IllegalStateException("Incomplete graph execution");
            var root = graph.getRootNode();
            if (root == null) {
                throw new IllegalStateException("Graph has no root node");
            }
            if (root.getLocalComponentId() < 0 && !root.isLocalUnit() && !root.isExternalLeaf()
                && root.getCraftTimes() >= 0) {
                // No parent edge owns the root native/emitter output stack.
                inv.addStackBytes(root.getWhat(), root.getDemandAmount(), 1);
            }
            snapshot.setRequestedAmount(root.getDemandAmount());
            return snapshot;
        }
    }

    private void applyLocalComponent(int componentId, CraftingSimulationState inv,
                                     CraftingGraphDisplaySnapshot.Builder snapshot, LocalComponentPlan discovery)
        throws InterruptedException {
        var component = graph.getTopology().getComponents().get(componentId);
        var topology = graph.getTopology();
        var marker = calc.createCalculationMarker();
        var transaction = new ChildCraftingSimulationState(inv);
        var boundaryResults = new ObjectArrayList<BoundaryResult>();
        try {
            for (var boundary : discovery.boundarySupply()) {
                calc.handlePausing();
                var edge = findBoundaryEdge(topology, componentId, component.nodes(), boundary.getKey());
                long canTake = Math.max(0, transaction.getAvailableAmount(boundary.getKey()) - discovery.realConsumption(boundary.getKey()));
                long extracted = transaction.extract(boundary.getKey(), Math.min(boundary.getLongValue(), canTake), Actionable.MODULATE);
                transaction.addStackBytes(boundary.getKey(), extracted, 1);
                boundaryResults.add(new BoundaryResult(boundary.getKey(), boundary.getLongValue(), extracted, edge));
            }
            discovery.commit(calc, transaction);
            transaction.applyDiff(inv);
        } catch (RuntimeException | Error failure) {
            calc.restoreCalculationMarker(marker);
            throw failure;
        }

        for (var result : boundaryResults) {
            if (result.edge != null) snapshot.recordEdge(result.edge, result.needed, result.extracted);
            if (result.extracted < result.needed) {
                calc.addMissing(result.key, result.needed - result.extracted);
            }
        }
        for (var entry : discovery.entries()) {
            if (entry.nodeIndex() < 0 || entry.nodeIndex() >= component.nodes().size()) {
                throw new IllegalStateException("Local component entry node index out of range: " + entry.nodeIndex());
            }
            var node = component.nodes().get(entry.nodeIndex());
            node.setCraftTimes(entry.craftTimes());
            snapshot.recordNode(node);
            snapshot.recordLocalDisplay(node, entry.display());
            if (entry.pattern() == null) continue;
            for (var output : entry.pattern().getOutputs()) {
                snapshot.recordOutput(node, output.what(),
                    KeyAmounts.multiply(output.what(), output.amount(), entry.craftTimes()));
            }
        }
        for (var entry : discovery.entries()) {
            var node = component.nodes().get(entry.nodeIndex());
            for (var edge : node.getInputs()) {
                if (edge.producer() != null && topology.getComponentId(edge.producer()) == componentId) {
                    snapshot.recordInternalEdge(edge,
                        KeyAmounts.multiply(edge.inputKey(), edge.amountPerCraft(), entry.craftTimes()));
                }
            }
        }
    }

    private void applyLocalUnit(CraftingGraphNode node, CraftingSimulationState inv,
                                CraftingGraphDisplaySnapshot.Builder snapshot, LocalPatternPlan plan) {
        var boundaryDemands = plan.boundaryDemands();
        ensurePlannedBoundaryCovers(node, boundaryDemands);
        var transaction = new ChildCraftingSimulationState(inv);
        var marker = calc.createCalculationMarker();
        var boundaryResults = new ObjectArrayList<BoundaryResult>();
        try {
            var selectedPlan = plan;
            plan.boundarySupply().forEach((entryKey, entryAmount) -> {
                var edge = findBoundaryEdge(node, entryKey);
                long canTake = Math.max(0, transaction.getAvailableAmount(entryKey) - selectedPlan.realConsumption(entryKey));
                long extracted = transaction.extract(entryKey, Math.min(entryAmount, canTake), Actionable.MODULATE);
                transaction.addStackBytes(entryKey, extracted, 1);
                boundaryResults.add(new BoundaryResult(entryKey, entryAmount, extracted, edge));
            });
            calc.commitLocalPattern(plan, transaction);
            transaction.applyDiff(inv);
        } catch (RuntimeException | Error failure) {
            calc.restoreCalculationMarker(marker);
            throw failure;
        }
        node.setCraftTimes(plan.craftTimes());
        for (var result : boundaryResults) {
            if (result.edge != null) {
                snapshot.recordEdge(result.edge, result.needed, result.extracted);
            }
            if (result.extracted < result.needed) {
                calc.addMissing(result.key, result.needed - result.extracted);
            }
        }
        snapshot.recordLocalDisplay(node, plan.displayFragment());
        for (var output : plan.outputs()) {
            snapshot.recordOutput(node, output.getKey(), output.getLongValue());
        }
    }

    /** A pending bootstrap remains attached to its input until the seed can be debited exactly once. */
    private final class NativeNode {
        final CraftingGraphNode node;
        final CraftingSimulationState inv;
        final CraftingGraphDisplaySnapshot.Builder snapshot;
        final SccPlan sccPlan;
        final boolean ring;
        final long times;
        CraftingGraphEdge cycleCut;
        CraftingCalculation.Production bootstrap;
        int inputIndex, outputIndex;

        NativeNode(CraftingGraphNode node, CraftingSimulationState inv,
                   CraftingGraphDisplaySnapshot.Builder snapshot, SccPlan sccPlan) {
            this.node = node;
            this.inv = inv;
            this.snapshot = snapshot;
            this.sccPlan = sccPlan;
            ring = sccPlan != null && sccPlan.ring();
            times = node.getCraftTimes();
        }

        boolean advance() throws InterruptedException {
            if (inputIndex < node.getInputs().size()) {
                if (consume()) inputIndex++;
            } else if (outputIndex < node.getOutputs().size()) {
                produce(outputIndex++);
            } else {
                inv.addCrafting(node.getPattern(), times);
                inv.addBytes(times);
                if ((ring || cycleCut != null) && node == graph.getRootNode()) {
                    long crafted = KeyAmounts.multiply(node.getWhat(), node.getOutputPerCraft(), times);
                    calc.addGraphIntermediateFinalOutput(Math.max(0, crafted - node.getDemandAmount()));
                }
                return true;
            }
            return false;
        }

        boolean consume() throws InterruptedException {
            var edge = node.getInputs().get(inputIndex);
            if (cycleCut == null && edge.cycleCut()) cycleCut = edge;
            long needed = edge.cycleCut() ? edge.seedDemand()
                : edge.requiredForCrafts(times);
            boolean ownsInputBytes = edge.producer() == null
                || (edge.producer().getLocalComponentId() < 0 && !edge.producer().isLocalUnit());
            if (ownsInputBytes && !edge.cycleCut()) {
                inv.addStackBytes(edge.inputKey(), edge.amountPerCraft(), times);
            }
            if (edge.cycleCut() && needed == 0) {
                snapshot.recordEdge(edge, 0, 0);
                return true;
            }
            if (bootstrap != null) {
                if (bootstrap.advance() == null) return false;
                bootstrap = null;
            } else if (edge.cycleCut() && !ring) {
                long stocked = inv.extract(edge.inputKey(), needed, Actionable.SIMULATE);
                if (stocked < needed) {
                    bootstrap = calc.startBootstrap(edge.inputKey(), needed - stocked, node.getPattern(), inv);
                    return false;
                }
            }
            long got = inv.extract(edge.inputKey(), needed, Actionable.MODULATE);
            if (edge.pseudoLane() && got < needed) {
                got = LongMath.saturatedAdd(got,
                    inv.extractPseudo(edge.inputKey(), needed - got, Actionable.MODULATE));
            }

            long shortfall = needed - got;
            if (edge.cycleCut()) {
                if (ownsInputBytes) inv.addStackBytes(edge.inputKey(), got, 1);
                edge.recordSeedResult(got, shortfall);
                if (ring) {
                    // A ring plans its reserve itself. A seed it lacks is a recursive missing seed, which keeps it
                    // missing although the ring crafts more of it.
                    if (shortfall > 0) {
                        calc.recordGraphRecursiveSeed(node.getWhat(), edge.inputKey(), needed, got, shortfall, 0);
                    }
                } else {
                    calc.recordGraphRecursiveSeed(node.getWhat(), edge.inputKey(), needed, got, shortfall,
                        edge.reserveDemand());
                }
            }
            snapshot.recordEdge(edge, needed, got);
            if (shortfall > 0) {
                if (!edge.cycleCut()) {
                    calc.addMissing(edge.inputKey(), shortfall);
                }
            }
            return true;
        }

        void produce(int outputIndex) {
            var output = node.getOutputs().get(outputIndex);
            long outputAmount = KeyAmounts.multiply(output.what(), output.amount(), times);
            for (var edge : node.getInputs()) {
                if (edge.inputKey().equals(output.what())) {
                    outputAmount = KeyAmounts.subtract(output.what(), outputAmount, edge.reusedForCrafts(times));
                }
            }
            if (ring && output.what().equals(node.getWhat())) {
                // A node of the ring applied before this one already took its share by a cut input
                outputAmount = Math.max(0, outputAmount - Objects.requireNonNull(sccPlan).takenByCycle(node));
            } else if (cycleCut != null && output.what().equals(node.getWhat())) {
                if (sccPlan != null) {
                    // Missing seed is already recorded separately. As with other missing inputs, downstream
                    // accounting assumes it will be supplied; otherwise the same shortage is charged twice.
                    outputAmount = sccPlan.plannedOutput(node);
                }
            }
            if (PseudoPatternDetails.isPseudo(node.getPattern()) && output.what().equals(calc.getOutput())) {
                inv.insertPseudo(output.what(), outputAmount, Actionable.MODULATE);
            } else {
                inv.insert(output.what(), outputAmount, Actionable.MODULATE);
            }
            snapshot.recordOutput(node, output.what(), outputAmount);
        }
    }

    private void applyEmitter(CraftingGraphNode node, CraftingSimulationState inv,
                              CraftingGraphDisplaySnapshot.Builder snapshot, long amount, boolean root) {
        long extracted = root ? 0 : inv.extract(node.getWhat(), amount, Actionable.MODULATE);
        long emitted = amount - extracted;
        if (emitted > 0) {
            inv.emitItems(node.getWhat(), emitted);
        }
        // Downstream graph consumers still extract their input from the simulation inventory. Reinsert the fulfilled
        // amount for them; at the root, the extraction/emission itself is the final fulfillment.
        if (!node.getParents().isEmpty()) {
            inv.insert(node.getWhat(), amount, Actionable.MODULATE);
        }
        snapshot.recordOutput(node, node.getWhat(), amount);
    }

    private record BoundaryResult(AEKey key, long needed, long extracted,
                                  CraftingGraphEdge edge) {
    }
}
