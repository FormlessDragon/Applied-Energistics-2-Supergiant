package ae2.crafting.graph;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.crafting.CraftingCalculation;
import ae2.crafting.CraftingPlan;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.util.CollectionLoops;

import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2DoubleMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class GraphBuilder {
    private final CraftingCalculation calc;
    private final boolean trackPerformance;
    private final Set<AEKey> substituteClosureVisited = new ObjectOpenHashSet<>();
    private final Map<AEKey, IPatternDetails> choices;
    private long patternLookupNanos;
    private long emitLookupNanos;
    private long nodeCount;

    public GraphBuilder(CraftingCalculation calc) {
        this(calc, Map.of());
    }

    /**
     * Builds the graph with the given pattern of each key instead of the one of highest priority.
     */
    public GraphBuilder(CraftingCalculation calc, Map<AEKey, IPatternDetails> choices) {
        this.calc = calc;
        this.trackPerformance = calc.isPerformanceTrackingEnabled();
        this.choices = choices;
    }

    private static List<MaterialClosure.Input> copyInputs(AEKey2LongMap inputs) {
        var result = new ObjectArrayList<MaterialClosure.Input>(inputs.size());
        for (var entryIterator = Object2LongMaps.fastIterator(inputs); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            result.add(new MaterialClosure.Input(entry.getKey(), entry.getLongValue()));
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * @return how much of the key one craft of the pattern yields, or 0 when the pattern cannot produce the key
     */
    private static long candidateOutputAmount(AEKey what, IPatternDetails pattern) {
        long amount = 0;
        for (var output : pattern.getOutputs()) {
            if (output.amount() > 0 && output.what().equals(what)) {
                amount = KeyAmounts.add(what, amount, output.amount());
            }
        }
        return amount;
    }

    private static long getRequestedOutputAmount(AEKey what, IPatternDetails pattern) {
        var outputs = pattern.getOutputs();
        long requestedOutputAmount = 0;
        for (var output : outputs) {
            if (output.amount() <= 0) {
                throw invalidPattern("empty pattern output");
            }
            if (output.what().equals(what)) {
                requestedOutputAmount = KeyAmounts.add(what, requestedOutputAmount, output.amount());
            }
        }
        if (requestedOutputAmount <= 0) {
            throw invalidPattern("mismatched pattern outputs");
        }
        return requestedOutputAmount;
    }

    private static void addExactClosure(CraftingGraphNode node, CraftingGraph graph, List<MaterialClosure.Input> inputs) {
        var demand = inputs;
        if (node.getPattern() instanceof AECraftingPattern pattern && pattern.canSubstitute()) {
            // Only the encoded keys are consumed now. Keep the other groups in the next inventory
            // snapshot so that previously absent alternatives can invalidate this projection.
            ObjectArrayList<MaterialClosure.Input> union = null;
            for (var input : pattern.getInputs()) {
                var options = input.possibleInputs();
                graph.addFuzzyKey(options[0].what());
                for (int i = 1; i < options.length; i++) {
                    var other = options[i];
                    graph.addFuzzyKey(other.what());
                    graph.addExtraSnapshotKey(other.what());
                    if (union == null) union = new ObjectArrayList<>(inputs);
                    union.add(new MaterialClosure.Input(other.what(),
                        KeyAmounts.multiply(other.what(), other.amount(), input.getMultiplier())));
                }
            }
            if (union != null) {
                inputs = union;
                demand = mandatoryInputs(pattern);
            }
        }
        graph.addClosureNode(node.getWhat(), new MaterialClosure.Node(false, null, inputs,
            List.of(new MaterialClosure.Candidate(node.getOutputPerCraft(), demand))));
    }

    // A snapshot precheck can prove a shortage only for obligations shared by every choice of grid.
    private static List<MaterialClosure.Input> mandatoryInputs(IPatternDetails pattern) {
        var required = new AEKey2LongMap.CheckedOpenHashMap();
        for (var input : pattern.getInputs()) {
            var options = input.possibleInputs();
            if (options.length != 1) continue;
            var only = options[0];
            required.addTo(only.what(), KeyAmounts.multiply(only.what(), only.amount(), input.getMultiplier()));
        }
        return copyInputs(required);
    }

    private static List<MaterialClosure.Input> candidateInputs(IPatternDetails pattern, AEKey2LongMap inputs) {
        return pattern instanceof AECraftingPattern assembler && assembler.canSubstitute()
            ? mandatoryInputs(pattern) : copyInputs(inputs);
    }

    private static InvalidPatternException invalidPattern(String reason) {
        return new InvalidPatternException(reason);
    }

    /** Invalid recipe data is an unavailable alternative, distinct from an internal planning error. */
    public static final class InvalidPatternException extends IllegalArgumentException {
        private InvalidPatternException(String reason) {
            super("Invalid graph crafting pattern: " + reason);
        }
    }

    public Map<AEKey, IPatternDetails> choosePatterns(AEKey output, Object2DoubleMap<AEKey> scarcity)
        throws InterruptedException {
        return choosePatterns(buildGraph(output, 1), scarcity, null);
    }

    /**
     * Price dependencies before consumers on the existing graph. Within a cycle only a route from outside
     * the component supplies an initial price. A back edge to an unresolved material is never free.
     */
    public Object2ObjectMap<AEKey, IPatternDetails> choosePatterns(CraftingGraph graph,
                                                                   Object2DoubleMap<AEKey> scarcity,
                                                                   @Nullable CraftingPlan plan)
        throws InterruptedException {
        var chosen = new Object2ObjectLinkedOpenHashMap<AEKey, IPatternDetails>();
        var prices = new double[graph.getNodeCount()];
        var topology = graph.getTopology();
        var order = topology.getTopologicalOrder();
        for (int i = order.size() - 1; i >= 0; ) {
            var node = order.get(i);
            if (!topology.isCyclic(node)) {
                prices[node.getOrdinal()] = price(graph, node, scarcity, prices, chosen, plan);
                i--;
                continue;
            }
            var members = topology.getComponents().get(topology.getComponentId(node)).nodes();
            int count = members.size();
            for (int j = 0; j < count; j++) prices[members.get(j).getOrdinal()] = Double.POSITIVE_INFINITY;
            // A simple route needs at most one visit per component member. Productive feedback, stock and
            // startup seeds are still handled by the quantity solver, not inferred from these estimates.
            for (int round = 0; round < count; round++) {
                boolean changed = false;
                for (int j = 0; j < count; j++) {
                    var member = members.get(j);
                    int index = member.getOrdinal();
                    double price = price(graph, member, scarcity, prices, null, null);
                    if (price < prices[index]) {
                        prices[index] = price;
                        changed = true;
                    }
                }
                if (!changed) break;
            }
            for (int j = 0; j < count; j++) {
                var member = members.get(j);
                if (member.getPatternCandidates().size() > 1) price(graph, member, scarcity, prices, chosen, plan);
            }
            // A closed component may be supplied by an existing seed. Propagate its own scarcity without
            // pricing an unavailable conversion as an infinite cost for all of its external consumers.
            for (int j = 0; j < count; j++) {
                var member = members.get(j);
                if (!Double.isFinite(prices[member.getOrdinal()]))
                    prices[member.getOrdinal()] = scarcity.getDouble(member.getWhat());
            }
            i -= count;
        }
        return chosen;
    }

    private double price(CraftingGraph graph, CraftingGraphNode node, Object2DoubleMap<AEKey> scarcity,
                         double[] prices, @Nullable Map<AEKey, IPatternDetails> chosen, @Nullable CraftingPlan plan)
        throws InterruptedException {
        calc.handlePausing();
        if (node.isEmitter()) return 0;
        var what = node.getWhat();
        var patterns = node.getPatternCandidates();
        double best = Double.POSITIVE_INFINITY;
        IPatternDetails selected = null;
        for (int index = 0, size = patterns.size(); index < size; index++) {
            var pattern = patterns.get(index);
            long made = index == 0 ? node.getOutputPerCraft() : candidateOutputAmount(what, pattern);
            double cost = 0;
            for (var input : pattern.getInputs()) {
                var possible = input.possibleInputs();
                if (possible.length == 0 || input.getMultiplier() <= 0 || possible[0].amount() <= 0) continue;
                var key = possible[0].what();
                if (key.equals(what)) {
                    if (possible[0].amount() > made / input.getMultiplier()) {
                        made = 0;
                        break;
                    }
                    made -= possible[0].amount() * input.getMultiplier();
                    continue;
                }
                var child = graph.getNodeFor(key);
                double amount = (double) possible[0].amount() * input.getMultiplier();
                cost += amount * (child == null ? scarcity.getDouble(key) : prices[child.getOrdinal()]);
            }
            if (made <= 0) continue;
            cost /= made;
            if (index > 0 && cost > 0 && plan != null && calc.canSupplyFromSurplus(node, pattern, made, plan)) {
                cost = 0;
            }
            if (cost < best) {
                best = cost;
                selected = pattern;
                if (cost == 0) break;
            }
        }
        if (chosen != null && selected != null && selected != node.getPattern()) chosen.put(what, selected);
        return scarcity.getDouble(what) + (patterns.isEmpty() ? 0 : best);
    }

    private boolean isNativePattern(IPatternDetails pattern) {
        if (PseudoPatternDetails.isPseudo(pattern)) return true;
        if (!calc.hasFixedAssemblerResult(pattern)) return false;
        // The built-in decoder guarantees positive occupied slots. Its complete grid, including all
        // remainders, was just validated against the material choices of this request.
        if (pattern.getClass() == AECraftingPattern.class) return true;
        for (var input : pattern.getInputs()) {
            var possible = input.possibleInputs();
            if (possible.length != 1 || possible[0].amount() <= 0 || input.getMultiplier() <= 0
                || input.getRemainingKey(possible[0].what()) != null) {
                return false;
            }
        }
        return true;
    }

    public CraftingGraph buildGraph(AEKey output, long requestedAmount) throws InterruptedException {
        long start = this.trackPerformance ? System.nanoTime() : 0;
        this.patternLookupNanos = 0;
        this.emitLookupNanos = 0;
        this.nodeCount = 0;
        this.substituteClosureVisited.clear();
        var graph = new CraftingGraph();

        var rootNode = buildNodeRecursive(output, graph, true, false);
        if (rootNode == null) throw new IllegalStateException("Graph root was not created");
        graph.setRootNode(rootNode);
        rootNode.setDemandAmount(requestedAmount);
        coordinateLocalUnits(graph);

        if (this.trackPerformance) {
            long total = System.nanoTime() - start;
            calc.recordPerformanceCount("buildGraphNodes", nodeCount);
            calc.recordPerformanceStage("buildGraphPatternLookup", patternLookupNanos);
            calc.recordPerformanceStage("buildGraphEmitLookup", emitLookupNanos);
            calc.recordPerformanceStage("buildGraphStructure",
                Math.max(0, total - patternLookupNanos - emitLookupNanos));
        }
        return graph;
    }

    private void coordinateLocalUnits(CraftingGraph graph) {
        // Stateful returns can couple two otherwise independent consumers. Keep their common consumers in
        // the same compatibility transaction; ordinary producer subgraphs remain outside its boundary.
        var nodes = graph.getAllNodes();
        for (int i = 0, size = nodes.size(); i < size; i++) {
            var node = nodes.get(i);
            if (!node.isLocalUnit() || CollectionLoops.noneMatch(node.getPatternCandidates(), calc::hasStatefulReturns))
                continue;
            var pending = new ObjectArrayFIFOQueue<CraftingGraphNode>();
            CollectionLoops.forEach(node.getParents(), pending::enqueue);
            var seen = new ObjectOpenHashSet<CraftingGraphNode>();
            while (!pending.isEmpty()) {
                var parent = pending.dequeue();
                if (!seen.add(parent)) continue;
                CollectionLoops.forEach(parent.getParents(), pending::enqueue);
            }
            for (var parent : seen) {
                if (CollectionLoops.anyMatch(node.getInputs(), edge -> edge.producer() == parent && edge.amountPerCraft() == 0))
                    continue;
                node.addInput(new CraftingGraphEdge(parent.getWhat(), 0, parent, false));
                parent.addParent(node);
            }
        }
    }

    public void addBoundary(CraftingGraph graph, CraftingGraphNode consumer, AEKey key, long amount)
        throws InterruptedException {
        for (var edge : consumer.getInputs()) if (edge.inputKey().equals(key)) return;
        var producer = buildNodeRecursive(key, graph, false, false);
        consumer.addInput(new CraftingGraphEdge(key, 0, producer, false));
        if (producer != null) producer.addParent(consumer);
        graph.addExtraSnapshotKey(key);
        coordinateLocalUnits(graph);
        graph.invalidateTopology();
    }

    /**
     * Records the material structure the tree can reach through fuzzy substitution.
     *
     * <p>The tree replaces a key without patterns of its own by a craftable fuzzy variant and crafts that variant's
     * patterns instead, so their material is consumed even though the graph never expands it. Every craftable fuzzy
     * variant and every candidate pattern is followed so the snapshot keeps a complete material set.</p>
     */
    private void collectSubstituteClosure(AEKey what, CraftingGraph graph) throws InterruptedException {
        if (!this.substituteClosureVisited.add(what)) {
            return;
        }
        graph.addExtraSnapshotKey(what);
        calc.handlePausing();
        var patterns = calc.getCraftingFor(what);
        for (int patternIndex = 0, patternCount = patterns.size(); patternIndex < patternCount; patternIndex++) {
            var pattern = patterns.get(patternIndex);
            graph.recordPatternDefinition(pattern.getDefinition());
        }
        var aggregated = new AEKey2LongMap.LinkdOpenHashMap();
        var candidates = new ObjectArrayList<MaterialClosure.Candidate>(patterns.size());
        for (int patternIndex = 0, patternCount = patterns.size(); patternIndex < patternCount; patternIndex++) {
            var pattern = patterns.get(patternIndex);
            var patternInputs = new AEKey2LongMap.LinkdOpenHashMap();
            for (var input : pattern.getInputs()) {
                if (input.getMultiplier() <= 0) {
                    continue;
                }
                for (var possible : input.possibleInputs()) {
                    if (possible.amount() <= 0) {
                        continue;
                    }
                    var amount = KeyAmounts.multiply(possible.what(), possible.amount(), input.getMultiplier());
                    patternInputs.put(possible.what(), Math.max(patternInputs.getLong(possible.what()), amount));
                }
            }
            for (var entryIterator = Object2LongMaps.fastIterator(patternInputs); entryIterator.hasNext(); ) {
                var entry = entryIterator.next();
                aggregated.put(entry.getKey(), Math.max(aggregated.getLong(entry.getKey()), entry.getLongValue()));
            }
            long candidateOutput = candidateOutputAmount(what, pattern);
            if (candidateOutput > 0) {
                candidates.add(new MaterialClosure.Candidate(candidateOutput, candidateInputs(pattern, patternInputs)));
            }
        }
        boolean emittable = calc.canEmitFor(what);
        graph.addClosureNode(what, new MaterialClosure.Node(emittable, null, copyInputs(aggregated), candidates));
        if (emittable) {
            return;
        }
        if (patterns.isEmpty()) {
            collectFuzzyVariants(what, graph);
            return;
        }
        for (int patternIndex = 0, patternCount = patterns.size(); patternIndex < patternCount; patternIndex++) {
            var pattern = patterns.get(patternIndex);
            for (var input : pattern.getInputs()) {
                if (input.getMultiplier() <= 0) {
                    continue;
                }
                for (var possible : input.possibleInputs()) {
                    if (possible.amount() > 0) {
                        collectSubstituteClosure(possible.what(), graph);
                    }
                }
            }
        }
    }

    private void collectFuzzyVariants(AEKey what, CraftingGraph graph) throws InterruptedException {
        var collected = new ObjectOpenHashSet<AEKey>();
        while (true) {
            var variant = calc.getFuzzyCraftable(what, candidate -> !collected.contains(candidate));
            if (variant == null) {
                return;
            }
            collected.add(variant);
            collectSubstituteClosure(variant, graph);
        }
    }

    private CraftingGraphNode buildNodeRecursive(
        AEKey what,
        CraftingGraph graph,
        boolean root,
        boolean substitutable
    ) throws InterruptedException {
        // Every producer choice is fixed for one build, including recursive visits. Registering
        // nodes before their inputs lets both back edges and shared dependencies reuse the node.
        var existing = graph.getNodeFor(what);
        if (existing != null) return existing;
        long emitStart = this.trackPerformance ? System.nanoTime() : 0;
        boolean canEmit = calc.canEmitFor(what);
        if (this.trackPerformance) {
            this.emitLookupNanos += System.nanoTime() - emitStart;
        }
        if (canEmit) {
            var nodeKey = new CraftingGraph.NodeKey(what, null);
            graph.addClosureNode(what, MaterialClosure.Node.EMITTER);
            var emitter = new CraftingGraphNode(what, null, List.of(new GenericStack(what, 1)), 1);
            graph.putNode(nodeKey, emitter);
            this.nodeCount++;
            return emitter;
        }

        long patternStart = this.trackPerformance ? System.nanoTime() : 0;
        var patterns = calc.getCraftingFor(what);
        if (this.trackPerformance) {
            this.patternLookupNanos += System.nanoTime() - patternStart;
        }
        if (patterns.isEmpty()) {
            var substitute = substitutable ? calc.getFuzzyCraftable(what) : null;
            if (substitute != null) {
                collectSubstituteClosure(substitute, graph);
            }
            graph.addClosureNode(what, new MaterialClosure.Node(false, substitute, List.of(), List.of()));
            if (root) {
                var nodeKey = new CraftingGraph.NodeKey(what, null);
                var leaf = new CraftingGraphNode(what, null, List.of(), 1, false, true);
                graph.putNode(nodeKey, leaf);
                this.nodeCount++;
                return leaf;
            }
            return null;
        }
        // With several patterns, the graph is planned with the one of highest priority first, see
        // CraftingCalculation#tryAlternatives
        boolean localUnit = false;
        String localReason = null;
        if (patterns.size() != 1) {
            graph.markAlternatives();
            // A native node commits to one producer. Recursive alternatives may have to share the request
            // when each has a different finite fuel supply; choosing either one alone invents a shortage.
            var preferred = this.choices.getOrDefault(what, patterns.getFirst());
            localUnit = CollectionLoops.anyMatch(preferred.getInputs(), input ->
                CollectionLoops.anyMatch(input.possibleInputs(), stack -> stack.what().equals(what)));
            if (localUnit) localReason = "recursive-alternatives";
            else {
                localUnit = true;
                localReason = "alternative-producers";
            }
        }

        var primaryPattern = this.choices.getOrDefault(what, patterns.getFirst());
        for (int patternIndex = 0, patternCount = patterns.size(); patternIndex < patternCount; patternIndex++) {
            var pattern = patterns.get(patternIndex);
            graph.recordPatternDefinition(pattern.getDefinition());
        }
        var nodeKey = new CraftingGraph.NodeKey(what, primaryPattern);

        long outputAmount = getRequestedOutputAmount(what, primaryPattern);
        if ((!localUnit || "alternative-producers".equals(localReason)) && !isNativePattern(primaryPattern)) {
            localUnit = true;
            localReason = "unsupported-pattern-semantics";
        }
        List<IPatternDetails> orderedPatterns;
        boolean solePrimary = patterns.size() == 1 && patterns.getFirst() == primaryPattern;
        if (solePrimary) {
            orderedPatterns = List.of(primaryPattern);
        } else {
            var ordered = new ObjectArrayList<>(patterns);
            ordered.remove(primaryPattern);
            ordered.addFirst(primaryPattern);
            orderedPatterns = ordered;
        }
        var node = new CraftingGraphNode(what, primaryPattern, orderedPatterns, primaryPattern.getOutputs(), outputAmount,
            localUnit, false, localReason);
        graph.putNode(nodeKey, node);
        this.nodeCount++;

        calc.handlePausing();

        // Native validation proved the encoded grid is the only reachable grid for this snapshot.
        if (solePrimary && !localUnit && !PseudoPatternDetails.isPseudo(primaryPattern)) {
            buildExactInputs(node, graph);
            return node;
        }

        var graphInputs = new AEKey2LongMap.LinkdOpenHashMap();
        // The closure keeps the inputs of every candidate, the graph only those of the patterns it plans with
        var closureInputs = new AEKey2LongMap.LinkdOpenHashMap();
        var candidates = new ObjectArrayList<MaterialClosure.Candidate>(patterns.size());
        for (int patternIndex = 0, patternCount = patterns.size(); patternIndex < patternCount; patternIndex++) {
            var pattern = patterns.get(patternIndex);
            boolean planned = localUnit || pattern == primaryPattern;
            var patternInputs = new AEKey2LongMap.LinkdOpenHashMap();
            for (var inputEntry : pattern.getInputs()) {
                var possibleInputs = inputEntry.possibleInputs();
                if (possibleInputs.length == 0 || inputEntry.getMultiplier() <= 0) continue;
                // Fuzzy variants are only consumed by ingredient substitution, an assembler-pattern feature, so gate
                // on the pattern type instead of inferring it from the input list. Pseudo patterns wrap the real one.
                boolean inputSubstitutable = PseudoPatternDetails.unwrap(pattern) instanceof IAssemblerPattern assembler
                    && assembler.canSubstitute();
                int possibleInputIndex = 0;
                while (possibleInputIndex < possibleInputs.length) {
                    var possible = possibleInputs[possibleInputIndex++];
                    if (possible.amount() > 0 && (!possible.what().equals(what) || !localUnit)) {
                        long amount = KeyAmounts.multiply(possible.what(), possible.amount(), inputEntry.getMultiplier());
                        KeyAmounts.add(possible.what(), patternInputs.addTo(possible.what(), amount), amount);
                        if (inputSubstitutable) {
                            graph.addFuzzyKey(possible.what());
                        }
                    }
                }
            }
            // A local unit is previewed with one selected pattern. Keep the largest per-key demand
            // across candidates, while still summing repeated slots within the same candidate.
            for (var inputIterator = Object2LongMaps.fastIterator(patternInputs); inputIterator.hasNext(); ) {
                var input = inputIterator.next();
                closureInputs.put(input.getKey(),
                    Math.max(closureInputs.getLong(input.getKey()), input.getLongValue()));
                if (planned) {
                    graphInputs.put(input.getKey(),
                        Math.max(graphInputs.getLong(input.getKey()), input.getLongValue()));
                }
            }
            long candidateOutput = pattern == primaryPattern ? outputAmount : candidateOutputAmount(what, pattern);
            if (candidateOutput > 0) {
                candidates.add(new MaterialClosure.Candidate(candidateOutput, candidateInputs(pattern, patternInputs)));
            }
        }
        graph.addClosureNode(what, new MaterialClosure.Node(false, null, copyInputs(closureInputs), candidates));

        // Aggregate once per pattern, rather than rescanning all slots for every distinct input edge.
        boolean fixedFlow = calc.hasFixedFlow(primaryPattern);
        var primaryInputs = new AEKey2LongMap.CheckedOpenHashMap();
        var extractionUnits = new AEKey2LongMap.OpenHashMap();
        var returnedOutputs = new AEKey2LongMap.CheckedOpenHashMap();
        if (fixedFlow) {
            for (var input : primaryPattern.getInputs()) {
                var first = input.possibleInputs()[0];
                if (!graphInputs.containsKey(first.what())) continue;
                primaryInputs.addTo(first.what(), KeyAmounts.multiply(first.what(), first.amount(), input.getMultiplier()));
                long unit = extractionUnits.getLong(first.what());
                extractionUnits.put(first.what(), unit == 0 ? first.amount() : LongMath.gcd(unit, first.amount()));
            }
            CollectionLoops.forEach(primaryPattern.getOutputs(), output -> {
                if (!output.what().equals(what) && graphInputs.containsKey(output.what()))
                    returnedOutputs.addTo(output.what(), output.amount());
            });
        }
        for (var graphInputIterator = Object2LongMaps.fastIterator(graphInputs); graphInputIterator.hasNext(); ) {
            var graphInput = graphInputIterator.next();
            var inputKey = graphInput.getKey();
            long inputAmount = graphInput.getLongValue();

            boolean inputSubstitutable = PseudoPatternDetails.unwrap(primaryPattern) instanceof IAssemblerPattern assembler
                && assembler.canSubstitute();
            var childNode = buildNodeRecursive(inputKey, graph, false, inputSubstitutable);

            var edge = new CraftingGraphEdge(inputKey, inputAmount, childNode,
                PseudoPatternDetails.isPseudo(primaryPattern));
            if (fixedFlow) {
                edge.setNativeAmountPerCraft(primaryInputs.getLong(inputKey));
                edge.setExtractionUnit(Math.max(1, extractionUnits.getLong(inputKey)));
                if (!inputKey.equals(what)) edge.setReturnedPerCraft(returnedOutputs.getLong(inputKey));
            }
            node.addInput(edge);

            if (childNode != null) {
                childNode.addParent(node);
            }
        }

        // Material only the other patterns take still belongs in the snapshot and the closure, without nodes
        for (var closureInput : closureInputs.keySet()) {
            if (!graphInputs.containsKey(closureInput) && !graph.getClosureNodes().containsKey(closureInput)) {
                collectSubstituteClosure(closureInput, graph);
            }
        }

        return node;
    }

    private void buildExactInputs(CraftingGraphNode node, CraftingGraph graph)
        throws InterruptedException {
        var pattern = node.getPattern();
        var slots = pattern.getInputs();
        if (slots.length <= 1) {
            // Most ordinary producers have one slot. Avoid allocating any temporary hash tables for them.
            if (slots.length == 0) {
                addExactClosure(node, graph, List.of());
                return;
            }
            var input = slots[0];
            var stack = input.possibleInputs()[0];
            long amount = KeyAmounts.multiply(stack.what(), stack.amount(), input.getMultiplier());
            addExactClosure(node, graph, List.of(new MaterialClosure.Input(stack.what(), amount)));
            long returned = 0;
            if (!stack.what().equals(node.getWhat())) {
                var outputs = node.getOutputs();
                for (int i = 0, size = outputs.size(); i < size; i++) {
                    var output = outputs.get(i);
                    if (output.what().equals(stack.what())) {
                        returned = KeyAmounts.add(stack.what(), returned, output.amount());
                    }
                }
            }
            addExactEdge(node, graph, stack.what(), amount, stack.amount(), returned);
            return;
        }

        var amounts = new AEKey2LongMap.LinkdOpenHashMap();
        // A unit-sized first slot fixes the GCD at one regardless of later duplicates.
        AEKey2LongMap extractionUnits = null;
        for (var input : slots) {
            var stack = input.possibleInputs()[0];
            var key = stack.what();
            long amount = KeyAmounts.multiply(key, stack.amount(), input.getMultiplier());
            long previous = amounts.addTo(key, amount);
            KeyAmounts.add(key, previous, amount);
            if (previous == 0) {
                if (stack.amount() == 1) continue;
                if (extractionUnits == null) {
                    extractionUnits = new AEKey2LongMap.OpenHashMap();
                    extractionUnits.defaultReturnValue(1);
                }
                extractionUnits.put(key, stack.amount());
            } else if (extractionUnits != null) {
                long unit = extractionUnits.getLong(key);
                if (unit > 1 && unit != stack.amount()) extractionUnits.put(key, LongMath.gcd(unit, stack.amount()));
            }
        }
        addExactClosure(node, graph, copyInputs(amounts));

        // A single output can only be the requested key, which never counts as an input return.
        AEKey2LongMap returned = null;
        var outputs = node.getOutputs();
        int outputCount = outputs.size();
        if (outputCount > 1) {
            returned = new AEKey2LongMap.CheckedOpenHashMap();
            for (int i = 0; i < outputCount; i++) {
                var output = outputs.get(i);
                if (!output.what().equals(node.getWhat()) && amounts.containsKey(output.what())) {
                    returned.addTo(output.what(), output.amount());
                }
            }
        }
        for (var iterator = Object2LongMaps.fastIterator(amounts); iterator.hasNext(); ) {
            var input = iterator.next();
            var key = input.getKey();
            addExactEdge(node, graph, key, input.getLongValue(), extractionUnits == null ? 1 : extractionUnits.getLong(key),
                returned == null ? 0 : returned.getLong(key));
        }
    }

    private void addExactEdge(CraftingGraphNode node, CraftingGraph graph,
                              AEKey key, long amount, long extractionUnit, long returned)
        throws InterruptedException {
        var child = buildNodeRecursive(key, graph, false, false);
        var edge = new CraftingGraphEdge(key, amount, child, false);
        edge.setExtractionUnit(extractionUnit);
        edge.setReturnedPerCraft(returned);
        node.addInput(edge);
        if (child != null) child.addParent(node);
    }
}
