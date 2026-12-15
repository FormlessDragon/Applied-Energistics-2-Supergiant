package ae2.crafting.graph;

import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyAmounts;
import org.jetbrains.annotations.Nullable;

public final class CraftingGraphEdge {
    private final AEKey inputKey;
    private final long amountPerCraft;
    private final @Nullable CraftingGraphNode producer;
    private final boolean pseudoLane;
    private long returnedPerCraft;
    private long nativeAmountPerCraft;
    private long extractionUnit = 1;
    private int ordinal = -1;
    int materialId = -1;
    private boolean cycleCut;
    private long seedDemand;
    private long seedRequired;
    private long seedAllocated;
    private long seedMissing;
    private long reserveDemand;
    private CraftingGraphNode owner;

    public CraftingGraphEdge(AEKey inputKey, long amountPerCraft,
                             @Nullable CraftingGraphNode producer, boolean pseudoLane) {
        this.inputKey = inputKey;
        this.amountPerCraft = amountPerCraft;
        this.nativeAmountPerCraft = amountPerCraft;
        this.producer = producer;
        this.pseudoLane = pseudoLane;
    }

    void attachTo(CraftingGraphNode node) {
        owner = node;
        if (cycleCut || seedRequired != 0 || seedAllocated != 0 || seedMissing != 0 || reserveDemand != 0)
            owner.markEdgePlanning();
    }

    private void changedPlanning() {
        if (owner != null) owner.markEdgePlanning();
    }

    public AEKey inputKey() {
        return inputKey;
    }

    public long amountPerCraft() {
        return amountPerCraft;
    }

    public void setReturnedPerCraft(long amount) {
        this.returnedPerCraft = Math.clamp(amount, 0, nativeAmountPerCraft);
    }

    public void setNativeAmountPerCraft(long amount) {
        this.nativeAmountPerCraft = amount;
    }

    public void setExtractionUnit(long amount) {
        this.extractionUnit = amount;
    }

    public long reusedForCrafts(long crafts) {
        if (crafts <= 1 || returnedPerCraft == 0) return 0;
        long reusable = KeyAmounts.multiply(inputKey, returnedPerCraft, crafts - 1);
        return reusable - reusable % extractionUnit;
    }

    long minimumConsumptionPerCraft() {
        return nativeAmountPerCraft - returnedPerCraft;
    }

    public long requiredForCrafts(long crafts) {
        if (crafts <= 0) return 0;
        long needed = KeyAmounts.add(inputKey, nativeAmountPerCraft,
            KeyAmounts.multiply(inputKey, nativeAmountPerCraft - returnedPerCraft, crafts - 1));
        long remainder = needed % extractionUnit;
        return remainder == 0 ? needed : KeyAmounts.add(inputKey, needed, extractionUnit - remainder);
    }

    public @Nullable CraftingGraphNode producer() {
        return producer;
    }

    public boolean pseudoLane() {
        return pseudoLane;
    }

    int ordinal() {
        return ordinal;
    }

    void assignOrdinal(int ordinal) {
        this.ordinal = ordinal;
    }

    public boolean cycleCut() {
        return cycleCut;
    }

    public long seedDemand() {
        return seedDemand;
    }

    public void markCycleCut(long seedDemand) {
        changedPlanning();
        this.cycleCut = true;
        this.seedDemand = seedDemand;
        this.seedRequired = seedDemand;
    }

    public long seedRequired() {
        return seedRequired;
    }

    public long seedAllocated() {
        return seedAllocated;
    }

    public long seedMissing() {
        return seedMissing;
    }

    public long reserveDemand() {
        return reserveDemand;
    }

    public void recordSeedResult(long allocated, long missing) {
        if (allocated != 0 || missing != 0) changedPlanning();
        this.seedAllocated = allocated;
        this.seedMissing = missing;
    }

    public void setReserveDemand(long reserveDemand) {
        if (reserveDemand != 0) changedPlanning();
        this.reserveDemand = reserveDemand;
    }

    public void resetPlanning() {
        this.cycleCut = false;
        this.seedDemand = 0;
        this.seedRequired = 0;
        this.seedAllocated = 0;
        this.seedMissing = 0;
        this.reserveDemand = 0;
    }
}
