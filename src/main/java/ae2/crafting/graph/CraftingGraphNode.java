package ae2.crafting.graph;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.planning.RecipeDefinitions;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public class CraftingGraphNode {
    private final AEKey what;
    private final @Nullable IPatternDetails pattern;
    private final List<GenericStack> outputs;
    private final List<IPatternDetails> patternCandidates;
    private final Kind kind;
    private final @Nullable String localReason;
    private final long outputPerCraft;
    private ObjectArrayList<CraftingGraphEdge> inputs;
    private ObjectArrayList<CraftingGraphNode> parents;
    private RecipeEdges table;
    private List<CraftingGraphEdge> readOnlyInputs = List.of();
    private List<CraftingGraphNode> readOnlyParents;

    private int ordinal = -1;
    int materialId = -1;
    private long demandAmount = 0;
    private long craftTimes = 0;
    private long productionDemand;
    private @Nullable KeyCounter plannedBoundaryDemands;
    private int localComponentId = -1;
    private boolean edgePlanning;

    /** Captured outputs and candidates already have a single canonical definition. */
    CraftingGraphNode(RecipeDefinitions definitions, int id) {
        materialId = id;
        what = definitions.key(id);
        pattern = definitions.pattern(id);
        outputPerCraft = definitions.outputAmount(id);
        kind = Kind.NATIVE_PATTERN;
        localReason = null;
        outputs = null;
        patternCandidates = null;
    }

    boolean hasMultipleCandidates() {
        return patternCandidates != null && patternCandidates.size() > 1;
    }

    boolean hasExactOutput() {
        return outputs == null || outputs.size() == 1 && outputs.getFirst().amount() == outputPerCraft
            && outputs.getFirst().what().equals(what);
    }

    public CraftingGraphNode(AEKey what, @Nullable IPatternDetails pattern, List<GenericStack> outputs,
                             long outputPerCraft) {
        this(what, pattern, outputs, outputPerCraft, false, false);
    }

    public CraftingGraphNode(AEKey what, @Nullable IPatternDetails pattern, List<GenericStack> outputs,
                             long outputPerCraft, boolean localUnit, boolean externalLeaf) {
        this(what, pattern, pattern == null ? List.of() : List.of(pattern), outputs, outputPerCraft, localUnit,
            externalLeaf);
    }

    public CraftingGraphNode(AEKey what, @Nullable IPatternDetails pattern,
                             List<IPatternDetails> patternCandidates, List<GenericStack> outputs,
                             long outputPerCraft, boolean localUnit, boolean externalLeaf) {
        this(what, pattern, patternCandidates, outputs, outputPerCraft, localUnit, externalLeaf,
            localUnit ? "legacy-compatible-pattern" : null);
    }

    public CraftingGraphNode(AEKey what, @Nullable IPatternDetails pattern,
                             List<IPatternDetails> patternCandidates, List<GenericStack> outputs,
                             long outputPerCraft, boolean localUnit, boolean externalLeaf,
                             @Nullable String localReason) {
        this.what = what;
        this.pattern = pattern;
        this.outputs = List.copyOf(outputs);
        this.patternCandidates = List.copyOf(patternCandidates);
        this.outputPerCraft = outputPerCraft;
        if (externalLeaf) {
            if (pattern != null || localUnit) {
                throw new IllegalArgumentException("External graph leaf cannot have a pattern");
            }
            this.kind = Kind.EXTERNAL_LEAF;
        } else if (pattern == null) {
            if (localUnit) {
                throw new IllegalArgumentException("Local graph node must have a pattern");
            }
            this.kind = Kind.EMITTER;
        } else {
            this.kind = localUnit ? Kind.LOCAL_PATTERN : Kind.NATIVE_PATTERN;
        }
        this.localReason = this.kind == Kind.LOCAL_PATTERN ? localReason : null;
    }

    public long getProductionDemand() {
        return productionDemand;
    }

    public void setProductionDemand(long amount) {
        productionDemand = amount;
    }

    void markEdgePlanning() {
        edgePlanning = true;
    }

    boolean hasEdgePlanning() {
        return edgePlanning;
    }

    public AEKey getWhat() {
        return what;
    }

    public int getOrdinal() {
        return ordinal;
    }

    void assignOrdinal(int ordinal) {
        if (this.ordinal != -1) {
            throw new IllegalStateException("Crafting graph node already has an ordinal");
        }
        this.ordinal = ordinal;
    }

    @Nullable
    public IPatternDetails getPattern() {
        return pattern;
    }

    public List<GenericStack> getOutputs() {
        return outputs == null ? List.of(new GenericStack(what, outputPerCraft)) : outputs;
    }

    public List<IPatternDetails> getPatternCandidates() {
        return patternCandidates == null ? List.of(pattern) : patternCandidates;
    }

    public Kind getKind() {
        return kind;
    }

    public @Nullable String getLocalReason() {
        return localReason;
    }

    public boolean isEmitter() {
        return kind == Kind.EMITTER;
    }

    public boolean isExternalLeaf() {
        return kind == Kind.EXTERNAL_LEAF;
    }

    public boolean isLocalUnit() {
        return kind == Kind.LOCAL_PATTERN;
    }

    public long getOutputPerCraft() {
        return outputPerCraft;
    }

    public List<CraftingGraphEdge> getInputs() {
        if (readOnlyInputs == null) createInputView(table);
        return readOnlyInputs;
    }

    void bindInputs(RecipeEdges table) {
        this.table = table;
        if (inputCount() > 0) readOnlyInputs = null;
    }

    int inputCount() {
        return table == null || inputs != null ? readOnlyInputs.size() : table.offsets[ordinal + 1] - table.offsets[ordinal];
    }

    private void createInputView(RecipeEdges table) {
        int start = table.offsets[ordinal];
        int length = table.offsets[ordinal + 1] - start;
        readOnlyInputs = new java.util.AbstractList<>() {
            private CraftingGraphEdge[] planning;

            @Override public int size() { return length; }

            @Override public CraftingGraphEdge get(int index) {
                java.util.Objects.checkIndex(index, length);
                if (planning == null) planning = new CraftingGraphEdge[length];
                if (planning[index] == null) planning[index] = table.planningEdge(CraftingGraphNode.this, start + index);
                return planning[index];
            }
        };
    }

    public void addInput(CraftingGraphEdge edge) {
        if (inputs == null) {
            inputs = new ObjectArrayList<>(getInputs());
            readOnlyInputs = ObjectLists.unmodifiable(inputs);
        }
        edge.attachTo(this);
        inputs.add(edge);
    }

    int parentCount() {
        return parents != null ? parents.size() : table == null ? 0 : table.degree[ordinal];
    }

    public List<CraftingGraphNode> getParents() {
        if (parents == null) {
            if (parentCount() == 0) return List.of();
            parents = table.parents(ordinal);
        }
        if (readOnlyParents == null) readOnlyParents = ObjectLists.unmodifiable(parents);
        return readOnlyParents;
    }

    public void addParent(CraftingGraphNode parent) {
        if (parents == null) parents = table == null ? new ObjectArrayList<>() : table.parents(ordinal);
        parents.add(parent);
    }

    public long getDemandAmount() {
        return demandAmount;
    }

    public void setDemandAmount(long demandAmount) {
        this.demandAmount = demandAmount;
    }

    public void addDemandAmount(long amount) {
        this.demandAmount = KeyAmounts.add(this.what, this.demandAmount, amount);
    }

    public long getCraftTimes() {
        return craftTimes;
    }

    public void setCraftTimes(long craftTimes) {
        this.craftTimes = craftTimes;
    }

    public void clearPlannedBoundaryDemands() {
        this.plannedBoundaryDemands = null;
    }

    public @Nullable KeyCounter getPlannedBoundaryDemands() {
        if (this.plannedBoundaryDemands == null) {
            return null;
        }
        var result = KeyCounter.checked();
        result.addAll(this.plannedBoundaryDemands);
        return result;
    }

    public void setPlannedBoundaryDemands(KeyCounter demands) {
        this.plannedBoundaryDemands = KeyCounter.checked();
        this.plannedBoundaryDemands.addAll(demands);
    }

    public void resetPlanningAmounts() {
        this.demandAmount = 0;
        this.craftTimes = 0;
        this.productionDemand = 0;
        if (this.edgePlanning) {
            for (var edge : getInputs()) edge.resetPlanning();
            this.edgePlanning = false;
        }
    }

    public int getLocalComponentId() {
        return localComponentId;
    }

    public void setLocalComponentId(int localComponentId) {
        this.localComponentId = localComponentId;
    }

    public enum Kind {
        NATIVE_PATTERN,
        LOCAL_PATTERN,
        EMITTER,
        EXTERNAL_LEAF
    }
}
