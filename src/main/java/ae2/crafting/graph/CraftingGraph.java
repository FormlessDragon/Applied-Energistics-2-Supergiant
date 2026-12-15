package ae2.crafting.graph;

import ae2.crafting.planning.RecipeDefinitions;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.crafting.CraftingCalculation;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectSets;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

public class CraftingGraph {
    private Object2ObjectMap<NodeKey, CraftingGraphNode> additionalProducers;
    private final ObjectArrayList<CraftingGraphNode> nodesInCreationOrder = new ObjectArrayList<>();
    private final List<CraftingGraphNode> allNodes = ObjectLists.unmodifiable(nodesInCreationOrder);
    private final ObjectOpenHashSet<AEKey> cyclicKeys = new ObjectOpenHashSet<>();
    private final Int2ObjectMap<LocalComponentPlan> localComponentPlans = new Int2ObjectOpenHashMap<>();
    private final Int2ObjectMap<SccPlan> sccPlans = new Int2ObjectOpenHashMap<>();
    private final Reference2ObjectMap<CraftingGraphNode, LocalPatternPlan> localUnitPlans =
        new Reference2ObjectOpenHashMap<>();
    private final ObjectOpenHashSet<AEKey> fuzzyKeys = new ObjectOpenHashSet<>();
    private final ObjectOpenHashSet<AEKey> extraSnapshotKeys = new ObjectOpenHashSet<>();
    private final ObjectSet<AEItemKey> patternDefinitions = new ObjectOpenHashSet<>();
    private Object2ObjectMap<AEKey, MaterialClosure.Node> closureNodes;
    private CraftingGraphNode rootNode;
    RecipeEdges recipeEdges;
    RecipeDefinitions definitions;

    void prepareCaptured(RecipeDefinitions materials) {
        definitions = materials;
        nodesInCreationOrder.ensureCapacity(materials.size());
        nodeByWhat.ensureCapacity(materials.size());
    }

    public RecipeDefinitions definitions() { return definitions; }
    private CraftingGraphTopology topology;
    private CompiledCraftingGraph compiled;
    private boolean compilationChecked;
    private final Object2ObjectOpenHashMap<AEKey, CraftingGraphNode> nodeByWhat = new Object2ObjectOpenHashMap<>();
    private boolean localUnits;
    private boolean requiresLegacyFallback;
    private boolean hasRecursion;
    private boolean hasAlternatives;
    private int patternNodeCount;
    private @Nullable ObjectArrayList<IAssemblerPattern> fixedAssemblers;
    private boolean multiplePaths;
    private Object verifiedDefinitionsOwner;
    private long verifiedDefinitionsRevision;
    private long cacheRevision = Long.MIN_VALUE;
    private ObjectSet<AEKey> snapshotKeys;

    @Nullable
    public CraftingGraphNode getNode(NodeKey key) {
        var first = nodeByWhat.get(key.what());
        if (first != null && Objects.equals(first.getPattern(), key.pattern())) return first;
        return additionalProducers == null ? null : additionalProducers.get(key);
    }

    public void putNode(CraftingGraphNode node) {
        var first = nodeByWhat.putIfAbsent(node.getWhat(), node);
        if (first != null) {
            if (Objects.equals(first.getPattern(), node.getPattern())) return;
            if (additionalProducers == null) additionalProducers = new Object2ObjectOpenHashMap<>();
            if (additionalProducers.putIfAbsent(new NodeKey(node.getWhat(), node.getPattern()), node) != null) return;
        }
        node.assignOrdinal(nodesInCreationOrder.size());
        localUnits |= node.isLocalUnit();
        nodesInCreationOrder.add(node);
        if (node.getPattern() != null) patternNodeCount++;
        if (!node.isLocalUnit() && node.getPattern() instanceof IAssemblerPattern assembler) {
            if (fixedAssemblers == null) fixedAssemblers = new ObjectArrayList<>();
            fixedAssemblers.add(assembler);
        }
        if (node.hasMultipleCandidates()) multiplePaths = true;
        ordering = null;
        topology = null;
        compiler = null;
        compiled = null;
        compilationChecked = false;
        if (!cyclicKeys.isEmpty()) cyclicKeys.clear();
    }

    public List<CraftingGraphNode> getAllNodes() {
        return allNodes;
    }

    boolean hasLocalUnits() { return localUnits; }

    public int getNodeCount() {
        return nodesInCreationOrder.size();
    }

    public int getPatternNodeCount() {
        return patternNodeCount;
    }

    /** A recipe callback can change without a provider revision, invalidating a native node's fixed flow. */
    public boolean fixedAssemblersStillValid(CraftingCalculation calculation) throws InterruptedException {
        if (fixedAssemblers == null) return true;
        Object[] patterns = fixedAssemblers.elements();
        for (int i = 0, size = fixedAssemblers.size(); i < size; i++) {
            calculation.handlePausing();
            if (!calculation.hasFixedAssemblerResult((IAssemblerPattern) patterns[i])) return false;
        }
        return true;
    }

    public boolean hasMultiplePaths() {
        return multiplePaths;
    }

    public void invalidateTopology() {
        ordering = null;
        topology = null;
        compiler = null;
        compiled = null;
        compilationChecked = false;
        if (!cyclicKeys.isEmpty()) cyclicKeys.clear();
    }

    public int getEdgeCount() {
        if (topology != null) return topology.edgeCount();
        if (recipeEdges != null) return recipeEdges.size();
        int count = 0;
        Object[] elements = nodesInCreationOrder.elements();
        for (int i = 0, size = nodesInCreationOrder.size(); i < size; i++) {
            count += ((CraftingGraphNode) elements[i]).getInputs().size();
        }
        return count;
    }

    private CraftingGraphTopology.Cursor ordering;
    private CompiledCraftingGraph.Compiler compiler;

    public boolean advanceOrder() {
        if (topology != null) return true;
        if (ordering == null) {
            if (recipeEdges != null) {
                topology = CraftingGraphTopology.certified(recipeEdges, allNodes);
                if (topology != null) return true;
            }
            ordering = new CraftingGraphTopology.Cursor(this);
        }
        topology = ordering.advance();
        if (topology != null) ordering = null;
        return topology != null;
    }

    public boolean advanceCompilation() {
        if (!advanceOrder()) return false;
        if (compilationChecked) return true;
        if (rootNode != null && !hasAlternatives() && !topology.isCondensed()) {
            if (compiler == null) compiler = new CompiledCraftingGraph.Compiler(this);
            if (!compiler.advance()) return false;
            compiled = compiler.result;
            compiler = null;
        }
        compilationChecked = true;
        return true;
    }

    public boolean hasCompiledProgram() { return compiled != null; }

    public @Nullable CompiledCraftingGraph compiled() {
        while (!advanceCompilation()) { }
        return compiled;
    }

    @Nullable
    public CraftingGraphNode getRootNode() {
        return rootNode;
    }

    public void setRootNode(CraftingGraphNode rootNode) {
        compiler = null;
        compiled = null;
        compilationChecked = false;
        this.rootNode = rootNode;
    }

    public boolean requiresLegacyFallback() {
        return this.requiresLegacyFallback;
    }

    public void requireLegacyFallback() {
        this.requiresLegacyFallback = true;
    }

    public long cacheRevision() {
        return this.cacheRevision;
    }

    public void setCacheRevision(long cacheRevision) {
        this.cacheRevision = cacheRevision;
    }

    /**
     * Records a key the simulation can consume even though it has no node of its own, such as material reached only
     * through fuzzy ingredient substitution.
     */
    public void addExtraSnapshotKey(AEKey key) {
        if (this.extraSnapshotKeys.add(key)) {
            this.snapshotKeys = null;
        }
    }

    /**
     * Records the material structure of a key for {@link MaterialClosure}.
     */
    public void addClosureNode(AEKey what, MaterialClosure.Node node) {
        if (closureNodes == null) closureNodes = new Object2ObjectOpenHashMap<>();
        this.closureNodes.put(what, node);
    }

    public Object2ObjectMap<AEKey, MaterialClosure.Node> getClosureNodes() {
        return closureNodes == null ? it.unimi.dsi.fastutil.objects.Object2ObjectMaps.emptyMap() : closureNodes;
    }

    /**
     * Marks a key whose fuzzy variants the crafting tree can consume: an input of an assembler pattern that allows
     * ingredient substitution. Every other key is only ever extracted exactly.
     */
    public void addFuzzyKey(AEKey key) {
        this.fuzzyKeys.add(key);
    }

    /**
     * @return the keys whose whole fuzzy group has to be part of an inventory snapshot
     */
    public ObjectSet<AEKey> getFuzzyKeys() {
        return ObjectSets.unmodifiable(this.fuzzyKeys);
    }

    /**
     * Marks that the structure contains a crafting cycle, whose material can also be supplied by net-positive loops.
     */
    public void markRecursion() {
        this.hasRecursion = true;
    }

    public boolean hasRecursion() {
        return this.hasRecursion;
    }

    /**
     * Marks that a key has more patterns than the one the graph was built with.
     */
    public void markAlternatives() {
        compiler = null;
        compiled = null;
        compilationChecked = false;
        this.hasAlternatives = true;
    }

    public boolean hasAlternatives() {
        return this.hasAlternatives;
    }

    /**
     * Records a pattern definition the structure was built from. Definitions of transient patterns, such as the
     * pseudo patterns injected for a single HEI transfer, are not part of the network's pattern registry, so the
     * structure must not be cached for reuse by a later calculation that does not supply them.
     */
    public void recordPatternDefinition(AEItemKey definition) {
        if (this.patternDefinitions.add(definition)) this.verifiedDefinitionsOwner = null;
    }

    /**
     * Registration is reusable only in the same service, at the same provider revision and definition set.
     */
    public boolean hasVerifiedPatternDefinitions(Object owner, long revision) {
        return verifiedDefinitionsOwner == owner && verifiedDefinitionsRevision == revision;
    }

    public void recordVerifiedPatternDefinitions(Object owner, long revision) {
        verifiedDefinitionsOwner = owner;
        verifiedDefinitionsRevision = revision;
    }

    /**
     * @return every pattern definition this structure was built from
     */
    public ObjectSet<AEItemKey> getPatternDefinitions() {
        return ObjectSets.unmodifiable(this.patternDefinitions);
    }

    public synchronized ObjectSet<AEKey> getSnapshotKeys() {
        if (this.snapshotKeys == null) {
            var keys = new ObjectOpenHashSet<AEKey>();
            if (recipeEdges != null) {
                for (int id = 0; id < definitions.size(); id++) keys.add(definitions.key(id));
            } else {
                for (var node : this.nodesInCreationOrder) {
                    keys.add(node.getWhat());
                    for (var edge : node.getInputs()) keys.add(edge.inputKey());
                }
            }
            keys.addAll(this.extraSnapshotKeys);
            this.snapshotKeys = ObjectSets.unmodifiable(keys);
        }
        return this.snapshotKeys;
    }

    /**
     * Lazily computes and caches the graph order. Tarjan decomposition is only performed if the graph is not a DAG.
     * The graph must be fully built before this method is first called.
     */
    public CraftingGraphTopology getTopology() {
        while (!advanceOrder()) { }
        return topology;
    }

    /**
     * Returns the cached parent-before-dependency order used by demand propagation and, in reverse, execution.
     */
    public List<CraftingGraphNode> getTopologicalOrder() {
        return getTopology().getTopologicalOrder();
    }

    public boolean isCyclicNode(NodeKey key) {
        if (topology == null || !topology.isCondensed()) {
            return false;
        }
        if (key.pattern() != null) {
            var node = getNode(key);
            return node != null && topology.isCyclic(node);
        }
        if (cyclicKeys.isEmpty()) {
            for (var node : nodesInCreationOrder) {
                if (topology.isCyclic(node)) {
                    cyclicKeys.add(node.getWhat());
                }
            }
        }
        return cyclicKeys.contains(key.what());
    }

    public void setLocalComponentPlan(int componentId, LocalComponentPlan plan) {
        localComponentPlans.put(componentId, plan);
    }

    @Nullable
    public LocalComponentPlan getLocalComponentPlan(int componentId) {
        return localComponentPlans.get(componentId);
    }

    public void setSccPlan(int componentId, SccPlan plan) {
        if (plan.componentId() != componentId) {
            throw new IllegalArgumentException("SCC plan component id mismatch");
        }
        sccPlans.put(componentId, plan);
    }

    @Nullable
    public SccPlan getSccPlan(int componentId) {
        return sccPlans.get(componentId);
    }

    public void setLocalUnitPlan(CraftingGraphNode node, LocalPatternPlan plan) {
        localUnitPlans.put(node, plan);
    }

    @Nullable
    public LocalPatternPlan getLocalUnitPlan(CraftingGraphNode node) {
        return localUnitPlans.get(node);
    }

    @Nullable
    public CraftingGraphNode getNodeFor(AEKey what) {
        return nodeByWhat.get(what);
    }

    /**
     * Resets all per-attempt planning state so the graph structure can be reused by the next calculation. The topology
     * and creation order are structural and kept; every mutable demand/seed/component marker is cleared.
     */
    public void resetForReuse() {
        Object[] elements = nodesInCreationOrder.elements();
        for (int i = 0, size = nodesInCreationOrder.size(); i < size; i++) {
            var node = (CraftingGraphNode) elements[i];
            node.resetPlanningAmounts();
            node.setLocalComponentId(-1);
            node.clearPlannedBoundaryDemands();
        }
        localComponentPlans.clear();
        sccPlans.clear();
        localUnitPlans.clear();
    }

    public record NodeKey(AEKey what, @Nullable IPatternDetails pattern) {
        @Override
        public int hashCode() {
            return what.hashCode() * 31 + Objects.hashCode(pattern);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof NodeKey(AEKey what1, IPatternDetails pattern1))) return false;
            return what.equals(what1) && Objects.equals(pattern, pattern1);
        }
    }
}
