package ae2.crafting.graph;

import ae2.crafting.planning.RecipeDefinitions;
import ae2.crafting.matching.InputMatching;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.crafting.CraftingCalculation;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.util.CollectionLoops;

import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2DoubleMap;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;

import java.util.ArrayDeque;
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

    private static List<MaterialClosure.Input> copyInputs(AEKey2LongMap.LinkdOpenHashMap inputs) {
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

    private static long getRequestedOutputAmount(AEKey what, List<GenericStack> outputs) {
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
        graph.addClosureNode(node.getWhat(), new MaterialClosure.Node(false, null, inputs,
            List.of(new MaterialClosure.Candidate(node.getOutputPerCraft(), inputs))));
    }

    private static IllegalArgumentException invalidPattern(String reason) {
        return new IllegalArgumentException("Invalid graph crafting pattern: " + reason);
    }


    /** Postorder prices retain the priority of the first producer at equal cost. */
    public final class ChoiceCursor {
        private final Map<AEKey, IPatternDetails> chosen = new Object2ObjectOpenHashMap<>();
        private final Object2DoubleOpenHashMap<AEKey> prices = new Object2DoubleOpenHashMap<>();
        private final Object2DoubleMap<AEKey> scarcity;
        private final ArrayDeque<Visit> stack = new ArrayDeque<>();

        public ChoiceCursor(AEKey output, Object2DoubleMap<AEKey> scarcity) {
            this.scarcity = scarcity;
            stack.push(new Visit(output));
        }

        public Map<AEKey, IPatternDetails> advance() {
            if (stack.isEmpty()) return chosen;
            var visit = stack.peek();
            if (visit.patterns == null) {
                if (prices.containsKey(visit.key)) stack.pop();
                else {
                    prices.put(visit.key, 0);
                    if (calc.canEmitFor(visit.key)) stack.pop();
                    else visit.patterns = calc.getCraftingFor(visit.key);
                }
            } else visit.advance();
            return null;
        }

        private final class Visit {
            final AEKey key;
            List<IPatternDetails> patterns;
            IPatternDetails winner;
            boolean pricing;
            int candidate, slot;
            double cost, best = Double.POSITIVE_INFINITY;

            Visit(AEKey key) { this.key = key; }

            void advance() {
                if (candidate == patterns.size()) {
                    if (!pricing) {
                        pricing = true;
                        candidate = 0;
                    } else {
                        if (winner != null && winner != patterns.getFirst()) chosen.put(key, winner);
                        prices.put(key, scarcity.getDouble(key) + (best == Double.POSITIVE_INFINITY ? 0 : best));
                        stack.pop();
                    }
                    return;
                }
                var pattern = patterns.get(candidate);
                var inputs = pattern.getInputs();
                if (slot < inputs.length) {
                    var input = inputs[slot++];
                    var options = input.possibleInputs();
                    if (input.getMultiplier() > 0 && options.length > 0) {
                        var option = options[0];
                        if (pricing) cost += (double) option.amount() * input.getMultiplier() * prices.getDouble(option.what());
                        else stack.push(new Visit(option.what()));
                    }
                    return;
                }
                if (pricing) {
                    long made = candidateOutputAmount(key, pattern);
                    if (made > 0 && cost / made < best) {
                        best = cost / made;
                        winner = pattern;
                    }
                }
                candidate++;
                slot = 0;
                cost = 0;
            }
        }
    }

    private boolean isNativePattern(IPatternDetails pattern) {
        if (PseudoPatternDetails.isPseudo(pattern)) return true;
        if (!calc.hasFixedAssemblerResult(pattern)) return false;
        for (var input : pattern.getInputs()) {
            var possible = input.possibleInputs();
            if (input.match() != IPatternDetails.IInput.Match.EXACT || possible.length != 1 || possible[0].amount() <= 0 || input.getMultiplier() <= 0
                || input.getRemainingKey(possible[0].what()) != null) {
                return false;
            }
        }
        return true;
    }

    public CraftingGraph buildGraph(AEKey output, long requestedAmount) throws InterruptedException {
        var cursor = start(output, requestedAmount);
        while (!cursor.advance()) { }
        return cursor.graph();
    }

    public BuildCursor start(AEKey output, long requestedAmount) {
        patternLookupNanos = 0;
        emitLookupNanos = 0;
        nodeCount = 0;
        substituteClosureVisited.clear();
        return new BuildCursor(output, requestedAmount);
    }

    /** Retains breadth-first expansion and stateful boundary traversal across VM slices. */
    public final class BuildCursor {
        private final long start = trackPerformance ? System.nanoTime() : 0;
        private final CraftingGraph graph = new CraftingGraph();
        private final ArrayDeque<Expansion> pending = new ArrayDeque<>();
        private Coordination coordination;
        private Captured captured;
        private boolean complete;

        private BuildCursor(AEKey output, long requestedAmount) {
            pending.add(() -> {
                // The branch installs its producer restrictions only while advancing this cursor.
                var materials = choices.isEmpty() ? calc.materialsFor(output) : null;
                if (materials != null) {
                    captured = new Captured(graph, materials, requestedAmount);
                    return;
                }
                var root = index(output, graph, pending, true, false);
                if (root == null) throw new IllegalStateException("Graph root was not created");
                graph.setRootNode(root);
                root.setDemandAmount(requestedAmount);
            });
        }

        public boolean advance() throws InterruptedException {
            if (complete) throw new IllegalStateException("Graph already built");
            if (captured != null) {
                if (!captured.advance()) return false;
                captured = null;
            }
            if (!pending.isEmpty()) {
                pending.remove().expand();
                return false;
            }
            if (graph.hasLocalUnits()) {
                if (coordination == null) coordination = new Coordination(graph);
                if (!coordination.advance()) return false;
            }
            if (trackPerformance) {
                long total = System.nanoTime() - start;
                calc.recordPerformanceCount("buildGraphNodes", nodeCount);
                calc.recordPerformanceStage("buildGraphPatternLookup", patternLookupNanos);
                calc.recordPerformanceStage("buildGraphEmitLookup", emitLookupNanos);
                calc.recordPerformanceStage("buildGraphStructure", Math.max(0, total - patternLookupNanos - emitLookupNanos));
                calc.recordPerformanceStage("buildGraph", total);
            }
            complete = true;
            return true;
        }

        public CraftingGraph graph() {
            if (!complete) throw new IllegalStateException("Incomplete graph");
            return graph;
        }
    }

    /** Snapshot discovery order is breadth first. Material IDs include leaves, node ordinals do not. */
    private final class Captured {
        final CraftingGraph graph;
        final RecipeDefinitions materials;
        final long requested;
        final CraftingGraphNode[] producers;
        final int[] positions;
        int next, owner, slot, start, end;
        ae2.crafting.planning.WorkerTrace.EdgeReads reads;

        Captured(CraftingGraph graph, RecipeDefinitions materials, long requested) {
            this.graph = graph;
            this.materials = materials;
            this.requested = requested;
            calc.graphStage("nodes");
            producers = new CraftingGraphNode[materials.size()];
            positions = materials.distinctInputs() ? null : new int[materials.size()];
            graph.prepareCaptured(materials);
        }

        boolean advance() throws InterruptedException {
            if (next < materials.size()) {
                int id = next++;
                var pattern = materials.pattern(id);
                if (pattern != null) {
                    graph.recordPatternDefinition(pattern.getDefinition());
                    var node = new CraftingGraphNode(materials, id);
                    producers[id] = node;
                    graph.putNode(node);
                    nodeCount++;
                    if (id == 0) {
                        graph.setRootNode(node);
                        node.setDemandAmount(requested);
                    }
                    calc.handlePausing();
                }
                return false;
            }
            if (owner == materials.size()) {
                if (reads != null) {
                    batch.flush();
                    reads.commit();
                }
                return true;
            }
            if (graph.recipeEdges == null) {
                calc.graphStage("edgeAllocation");
                graph.recipeEdges = new RecipeEdges(materials, graph.getAllNodes());
                calc.graphStage("edges");
                reads = calc.edgeReads();
                if (reads != null) batch = new LinkBatch();
            }
            var node = producers[owner];
            if (node == null) {
                owner++;
                return false;
            }
            var edges = graph.recipeEdges;
            if (slot == 0) {
                start = materials.inputOffset(owner);
                end = materials.inputOffset(owner + 1);
            }
            if (start + slot < end) {
                int index = start + slot++;
                long before = reads == null ? 0 : System.nanoTime();
                int id = materials.edgeMaterial(index);
                var key = materials.key(id);
                long resolved = reads == null ? 0 : System.nanoTime();
                long unit = materials.inputUnit(owner, index);
                long multiplier = materials.inputMultiplier(owner, index);
                if (reads == null) {
                    link(node, id, key, unit, multiplier);
                } else {
                    reads.material += resolved - before;
                    reads.quantity += System.nanoTime() - resolved;
                    batch.append(node, id, key, unit, multiplier);
                    reads.slots++;
                }
            }
            if (start + slot == end) {
                if (reads == null) edges.finish(node);
                else batch.finish(node);
                slot = 0;
                owner++;
            }
            return false;
        }

        private void link(CraftingGraphNode node, int id, AEKey key, long unit, long multiplier) {
            var edges = graph.recipeEdges;
            long amount = KeyAmounts.multiply(key, unit, multiplier);
            int previous = positions == null ? -1 : positions[id] - 1;
            if (previous < edges.offsets[node.getOrdinal()]) {
                edges.add(id, amount, unit, producers[id]);
                if (positions != null) positions[id] = edges.size();
            } else {
                edges.merge(previous, amount, unit);
            }
        }

        private LinkBatch batch;

        /** Detailed profiling amortizes CPU clock reads over ordered link and row-end operations. */
        private final class LinkBatch {
            private static final int CAPACITY = 1024;
            final CraftingGraphNode[] nodes = new CraftingGraphNode[CAPACITY];
            final AEKey[] keys = new AEKey[CAPACITY];
            final int[] ids = new int[CAPACITY];
            final long[] units = new long[CAPACITY], multipliers = new long[CAPACITY];
            int size;

            void finish(CraftingGraphNode node) {
                append(node, -1, null, 0, 0);
            }

            void append(CraftingGraphNode node, int id, AEKey key, long unit, long multiplier) {
                nodes[size] = node;
                ids[size] = id;
                keys[size] = key;
                units[size] = unit;
                multipliers[size++] = multiplier;
                if (size == CAPACITY) flush();
            }

            void flush() {
                if (size == 0) return;
                long start = System.nanoTime();
                long before = reads.cpu();
                for (int i = 0; i < size; i++) {
                    if (ids[i] < 0) graph.recipeEdges.finish(nodes[i]);
                    else link(nodes[i], ids[i], keys[i], units[i], multipliers[i]);
                }
                reads.linked(before);
                reads.link += System.nanoTime() - start;
                size = 0;
            }
        }
    }

    private final class Coordination {
        private final java.util.Iterator<CraftingGraphNode> nodes;
        private CraftingGraphNode node;
        private ObjectArrayFIFOQueue<CraftingGraphNode> pending;
        private ObjectOpenHashSet<CraftingGraphNode> seen;
        private java.util.Iterator<CraftingGraphNode> parents;

        Coordination(CraftingGraph graph) { nodes = graph.getAllNodes().iterator(); }

        boolean advance() {
            if (node == null) {
                if (!nodes.hasNext()) return true;
                var next = nodes.next();
                if (!next.isLocalUnit() || CollectionLoops.noneMatch(next.getPatternCandidates(), calc::hasStatefulReturns))
                    return false;
                node = next;
                pending = new ObjectArrayFIFOQueue<>();
                CollectionLoops.forEach(node.getParents(), pending::enqueue);
                seen = new ObjectOpenHashSet<>();
                parents = null;
            } else if (!pending.isEmpty()) {
                var parent = pending.dequeue();
                if (seen.add(parent)) CollectionLoops.forEach(parent.getParents(), pending::enqueue);
            } else {
                if (parents == null) parents = seen.iterator();
                if (!parents.hasNext()) {
                    node = null;
                    return false;
                }
                var parent = parents.next();
                if (CollectionLoops.noneMatch(node.getInputs(), edge -> edge.producer() == parent && edge.amountPerCraft() == 0)) {
                    node.addInput(new CraftingGraphEdge(parent.getWhat(), 0, parent, false));
                    parent.addParent(node);
                }
            }
            return false;
        }
    }

    /** Recheck edges after each coordination pass because it may connect other pending boundaries. */
    public final class BoundaryCursor {
        private final CraftingGraph graph;
        private final CraftingGraphNode consumer;
        private final AEKey key;
        private final ArrayDeque<Expansion> pending = new ArrayDeque<>();
        private int edge;
        private CraftingGraphNode producer;
        private Coordination coordination;
        private boolean added;

        public BoundaryCursor(CraftingGraph graph, CraftingGraphNode consumer, AEKey key) {
            this.graph = graph;
            this.consumer = consumer;
            this.key = key;
        }

        public boolean added() { return added; }

        public boolean advance() throws InterruptedException {
            if (!added) {
                if (edge < consumer.getInputs().size()) return consumer.getInputs().get(edge++).inputKey().equals(key);
                producer = index(key, graph, pending, false, false);
                added = true;
            } else if (!pending.isEmpty()) pending.remove().expand();
            else if (coordination == null) {
                consumer.addInput(new CraftingGraphEdge(key, 0, producer, false));
                if (producer != null) producer.addParent(consumer);
                graph.addExtraSnapshotKey(key);
                coordination = new Coordination(graph);
            } else if (coordination.advance()) {
                graph.invalidateTopology();
                return true;
            }
            return false;
        }
    }

    /**
     * Records the material structure the tree can reach through fuzzy substitution.
     *
     * <p>The tree replaces a key without patterns of its own by a craftable fuzzy variant and crafts that variant's
     * patterns instead, so their material is consumed even though the graph never expands it. Every craftable fuzzy
     * variant and every candidate pattern is followed so the snapshot keeps a complete material set.</p>
     */
    private void collectSubstituteClosure(AEKey root, CraftingGraph graph) throws InterruptedException {
        var pending = new ArrayDeque<AEKey>();
        pending.add(root);
        while (!pending.isEmpty()) collectInputs(pending.remove(), graph, pending);
    }

    private void collectInputs(AEKey what, CraftingGraph graph, ArrayDeque<AEKey> pending) throws InterruptedException {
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
                for (var possible : InputMatching.declared(input)) {
                    if (InputMatching.dynamic(input, possible.what())) graph.addFuzzyKey(possible.what());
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
                candidates.add(new MaterialClosure.Candidate(candidateOutput, copyInputs(patternInputs)));
            }
        }
        boolean emittable = calc.canEmitFor(what);
        graph.addClosureNode(what, new MaterialClosure.Node(emittable, null, copyInputs(aggregated), candidates));
        if (emittable) {
            return;
        }
        if (patterns.isEmpty()) {
            if (graph.getFuzzyKeys().contains(what)) collectFuzzyVariants(what, pending);
            return;
        }
        for (int patternIndex = 0, patternCount = patterns.size(); patternIndex < patternCount; patternIndex++) {
            var pattern = patterns.get(patternIndex);
            for (var input : pattern.getInputs()) {
                if (input.getMultiplier() <= 0) {
                    continue;
                }
                for (var possible : InputMatching.declared(input)) {
                    if (InputMatching.dynamic(input, possible.what())) graph.addFuzzyKey(possible.what());
                    if (possible.amount() > 0) {
                        pending.add(possible.what());
                    }
                }
            }
        }
    }

    private void collectFuzzyVariants(AEKey what, ArrayDeque<AEKey> pending) throws InterruptedException {
        var collected = new ObjectOpenHashSet<AEKey>();
        while (true) {
            var variant = calc.getFuzzyCraftable(what, candidate -> !collected.contains(candidate));
            if (variant == null) {
                return;
            }
            collected.add(variant);
            pending.add(variant);
        }
    }

    @FunctionalInterface
    private interface Expansion {
        void expand() throws InterruptedException;
    }

    private CraftingGraphNode index(
        AEKey what,
        CraftingGraph graph,
        ArrayDeque<Expansion> pending,
        boolean root,
        boolean substitutable
    ) throws InterruptedException {
        // A build uses one captured provider selection per key, including shared dependencies.
        var indexed = graph.getNodeFor(what);
        if (indexed != null && !indexed.isExternalLeaf()) return indexed;
        long emitStart = this.trackPerformance ? System.nanoTime() : 0;
        boolean canEmit = calc.canEmitFor(what);
        if (this.trackPerformance) {
            this.emitLookupNanos += System.nanoTime() - emitStart;
        }
        if (canEmit) {
            graph.addClosureNode(what, MaterialClosure.Node.EMITTER);
            var emitter = new CraftingGraphNode(what, null, List.of(new GenericStack(what, 1)), 1);
            graph.putNode(emitter);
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
                var leaf = new CraftingGraphNode(what, null, List.of(), 1, false, true);
                graph.putNode(leaf);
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

        var outputs = primaryPattern.getOutputs();
        long outputAmount = getRequestedOutputAmount(what, outputs);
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
        var node = new CraftingGraphNode(what, primaryPattern, orderedPatterns, outputs, outputAmount,
            localUnit, false, localReason);
        graph.putNode(node);
        this.nodeCount++;

        calc.handlePausing();
        boolean exact = solePrimary && !localUnit && !PseudoPatternDetails.isPseudo(primaryPattern);
        boolean local = localUnit;
        pending.add(() -> expandInputs(what, graph, pending, node, patterns, primaryPattern, exact, local));
        return node;
    }

    private void expandInputs(AEKey what, CraftingGraph graph, ArrayDeque<Expansion> pending, CraftingGraphNode node,
                              List<IPatternDetails> patterns, IPatternDetails primaryPattern, boolean exact,
                              boolean localUnit) throws InterruptedException {
        // Native validation already proved exact, positive, remainder-free slots and a fixed assembler result.
        // Their sole candidate, material closure and graph have identical input amounts and ordering.
        if (exact) {
            buildExactInputs(node, graph, pending);
            return;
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
                if (inputEntry.getMultiplier() <= 0) continue;
                for (var possible : InputMatching.declared(inputEntry)) {
                    boolean inputSubstitutable = InputMatching.dynamic(inputEntry, possible.what());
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
            long candidateOutput = pattern == primaryPattern ? node.getOutputPerCraft() : candidateOutputAmount(what, pattern);
            if (candidateOutput > 0) {
                candidates.add(new MaterialClosure.Candidate(candidateOutput, copyInputs(patternInputs)));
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

            boolean inputSubstitutable = graph.getFuzzyKeys().contains(inputKey);
            var childNode = index(inputKey, graph, pending, false, inputSubstitutable);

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


    }

    private void buildExactInputs(CraftingGraphNode node, CraftingGraph graph, ArrayDeque<Expansion> pending)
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
            addExactEdge(node, graph, pending, stack.what(), amount, stack.amount(), returned);
            return;
        }

        // Keep first-slot order. Only duplicate keys need a new total or a smaller extraction unit.
        var positions = new Object2IntOpenHashMap<AEKey>(slots.length);
        positions.defaultReturnValue(-1);
        var inputs = new ObjectArrayList<MaterialClosure.Input>(slots.length);
        var units = new long[slots.length];
        for (var input : slots) {
            var stack = input.possibleInputs()[0];
            var key = stack.what();
            long amount = KeyAmounts.multiply(key, stack.amount(), input.getMultiplier());
            int previous = positions.putIfAbsent(key, inputs.size());
            if (previous < 0) {
                units[inputs.size()] = stack.amount();
                inputs.add(new MaterialClosure.Input(key, amount));
            } else {
                var first = inputs.get(previous);
                inputs.set(previous, new MaterialClosure.Input(first.key(), KeyAmounts.add(key, first.amount(), amount)));
                units[previous] = LongMath.gcd(units[previous], stack.amount());
            }
        }
        addExactClosure(node, graph, Collections.unmodifiableList(inputs));
        var outputs = node.getOutputs();
        long[] returned = null;
        if (outputs.size() > 1) {
            for (var output : outputs) {
                if (output.what().equals(node.getWhat())) continue;
                int i = positions.getInt(output.what());
                if (i < 0) continue;
                if (returned == null) returned = new long[inputs.size()];
                returned[i] = KeyAmounts.add(output.what(), returned[i], output.amount());
            }
        }
        for (int i = 0; i < inputs.size(); i++) {
            var input = inputs.get(i);
            addExactEdge(node, graph, pending, input.key(), input.amount(), units[i], returned == null ? 0 : returned[i]);
        }
    }

    private void addExactEdge(CraftingGraphNode node, CraftingGraph graph, ArrayDeque<Expansion> pending,
                              AEKey key, long amount, long extractionUnit, long returned)
        throws InterruptedException {
        var child = index(key, graph, pending, false, false);
        var edge = new CraftingGraphEdge(key, amount, child, false);
        edge.setExtractionUnit(extractionUnit);
        edge.setReturnedPerCraft(returned);
        node.addInput(edge);
        if (child != null) child.addParent(node);
    }
}
