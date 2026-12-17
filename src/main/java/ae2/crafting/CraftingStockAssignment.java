package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.crafting.graph.CraftingGraph;
import ae2.crafting.graph.CraftingGraphNode;
import ae2.crafting.graph.MaterialClosure;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.jetbrains.annotations.Nullable;

/**
 * Find a joint switch when freeing stock for one producer requires changing another producer first.
 * Only fixed, interchangeable batches drawing directly on stock are modeled here. The graph planner
 * still evaluates the proposal with all other demands, priorities and execution constraints intact.
 */
final class CraftingStockAssignment {
    private static final int MAX_FAILED_TRIALS = 4096;

    private final CraftingCalculation calculation;
    private final AEKey2LongMap available = new AEKey2LongMap.CheckedOpenHashMap();
    private final ObjectArrayList<Decision> decisions = new ObjectArrayList<>();
    private final Object2ObjectMap<AEKey, IPatternDetails> choices = new Object2ObjectLinkedOpenHashMap<>();

    private CraftingStockAssignment(CraftingCalculation calculation) {
        this.calculation = calculation;
    }

    static @Nullable Object2ObjectMap<AEKey, IPatternDetails> propose(CraftingCalculation calculation,
                                                                    CraftingGraph graph, CraftingPlan plan)
        throws InterruptedException {
        var search = new CraftingStockAssignment(calculation);
        try {
            if (search.prepare(graph, plan) && search.assign() && !search.choices.isEmpty()) return search.choices;
        } catch (ArithmeticException overflow) {
            // An optional assignment may exceed the aggregate range even when the original plan fits.
        }
        return null;
    }

    private boolean prepare(CraftingGraph graph, CraftingPlan plan) throws InterruptedException {
        var nodes = graph.getAllNodes();
        boolean affected = false;
        for (int i = 0, size = nodes.size(); i < size; i++) {
            var node = nodes.get(i);
            var patterns = node.getPatternCandidates();
            int options = patterns.size();
            if (options < 2 || node.getDemandAmount() == 0) continue;
            calculation.handlePausing();
            var closure = graph.getClosureNodes().get(node.getWhat());
            if (closure.candidates().size() != options || !interchangeable(graph, node)) continue;
            long crafts = 0;
            for (int j = 0; j < options; j++)
                crafts = Math.addExact(crafts, plan.patternTimes().getLong(patterns.get(j)));
            if (crafts == 0) continue;

            // Leave all other consumers reserved. Release just the actual batches being reassigned.
            var inputs = closure.inputs();
            for (int j = 0, inputCount = inputs.size(); j < inputCount; j++) {
                var key = inputs.get(j).key();
                if (available.containsKey(key)) continue;
                long missing = plan.missingItems().get(key);
                affected |= missing > 0;
                available.put(key, calculation.getNetworkAmount(key) - plan.usedItems().get(key) - missing);
            }
            var candidates = closure.candidates().toArray(MaterialClosure.Candidate[]::new);
            for (int j = 0; j < options; j++) {
                long used = plan.patternTimes().getLong(patterns.get(j));
                if (used > 0) adjust(candidates[j], used);
            }
            decisions.add(new Decision(node, candidates, crafts));
        }
        return affected && decisions.size() > 1;
    }

    private static boolean interchangeable(CraftingGraph graph, CraftingGraphNode node) {
        var patterns = node.getPatternCandidates();
        for (int i = 0, size = patterns.size(); i < size; i++) {
            var pattern = patterns.get(i);
            var outputs = pattern.getOutputs();
            if (pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern) || outputs.size() != 1
                || !outputs.getFirst().what().equals(node.getWhat()) || outputs.getFirst().amount() != node.getOutputPerCraft())
                return false;
            for (var input : pattern.getInputs()) {
                var options = input.possibleInputs();
                if (options.length != 1 || options[0].amount() <= 0 || input.getMultiplier() <= 0
                    || graph.getNodeFor(options[0].what()) != null || input.getRemainingKey(options[0].what()) != null)
                    return false;
            }
        }
        return true;
    }

    private boolean assign() throws InterruptedException {
        int count = decisions.size();
        int[] selected = new int[count];
        Object[] elements = decisions.elements();
        int index = 0, failedTrials = 0;
        while (true) {
            calculation.handlePausing();
            var decision = (Decision) elements[index];
            int candidate = selected[index];
            if (candidate == decision.candidates.length) {
                selected[index] = 0;
                if (--index < 0 || ++failedTrials > MAX_FAILED_TRIALS) return false;
                var previous = (Decision) elements[index];
                adjust(previous.candidates[selected[index]++], previous.crafts);
                continue;
            }
            var next = decision.candidates[candidate];
            if (!fits(next, decision.crafts)) {
                if (++failedTrials > MAX_FAILED_TRIALS) return false;
                selected[index]++;
                continue;
            }
            adjust(next, -decision.crafts);
            if (++index < count) continue;
            // Linear successful assignments do not spend the budget for failed combinations.
            for (int i = count - 1; i >= 0; i--) {
                var chosen = (Decision) elements[i];
                if (selected[i] != 0) choices.put(chosen.node.getWhat(),
                    chosen.node.getPatternCandidates().get(selected[i]));
            }
            return true;
        }
    }

    private boolean fits(MaterialClosure.Candidate candidate, long crafts) {
        var inputs = candidate.inputs();
        for (int i = 0, size = inputs.size(); i < size; i++) {
            var input = inputs.get(i);
            if (available.getLong(input.key()) / crafts < input.amount()) return false;
        }
        return true;
    }

    private void adjust(MaterialClosure.Candidate candidate, long crafts) {
        var inputs = candidate.inputs();
        for (int i = 0, size = inputs.size(); i < size; i++) {
            var input = inputs.get(i);
            available.addTo(input.key(), Math.multiplyExact(input.amount(), crafts));
        }
    }

    private record Decision(CraftingGraphNode node, MaterialClosure.Candidate[] candidates, long crafts) {}
}
