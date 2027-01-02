/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2014, AlgorithmX2, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.execution.CraftingSupplierLocation;
import ae2.crafting.execution.CraftingSupplierLocator;
import ae2.crafting.inv.ChildCraftingSimulationState;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.integration.data.CraftingTreeStackRegistry;
import ae2.me.service.CraftingService;
import ae2.util.CollectionLoops;

import it.unimi.dsi.fastutil.objects.AbstractObject2LongMap;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.Reference2LongMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.util.text.ITextComponent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.function.Function;

/**
 * A crafting tree process is what represents a pattern in the crafting process. It has a parent node (its output), and
 * a list of child nodes for its inputs.
 */
public class CraftingTreeProcess {

    private static final Comparator<PatternContainerGroup> MACHINE_GROUP_COMPARATOR =
        Comparator.comparing(group -> group.name().getFormattedText().toLowerCase(Locale.ROOT));
    final IPatternDetails details;
    private final CraftingTreeNode parent;
    private final CraftingCalculation job;
    private final ICraftingService craftingService;
    private final @Nullable CraftingAssemblerSimulation assemblerSimulation;
    private final IPatternDetails.IInput[] inputs;
    private final List<GenericStack> outputs;
    /*
     * Per input slot: how much of a catalyst one craft gives back, and the container a precise input leaves. Both only
     * have to be there for the first craft of a batch, the later ones take back what the earlier ones returned.
     */
    private final CraftingTreeNode[] slotNodes;
    private final @Nullable List<GenericStack> craftableInputs;
    boolean possible = true;
    private @Nullable MachineInfo machineInfo;
    // Planning uses slotNodes directly; only display consumers need a keyed, ordered view.
    private volatile @Nullable Object2LongMap<CraftingTreeNode> nodes;
    private @Nullable Object2LongOpenHashMap<CraftingTreeNode> treeInputDisplayAmounts;
    private boolean containerItems;
    private Preview reusablePreview;
    private long treeRequestTimes;
    private long activeRequestTimes;
    /**
     * If true, we perform this pattern by 1 at the time. This ensures that container items or outputs get reused when
     * possible.
     */
    private boolean limitQty;
    private long[] catalystReturns;
    private @Nullable AEKey[] slotContainers;
    private boolean batchedSlots;

    static int emptyInputSlot(IPatternDetails pattern) {
        var inputs = pattern.getInputs();
        for (int i = 0; i < inputs.length; i++)
            if (inputs[i].possibleInputs().length == 0) return i;
        return -1;
    }

    CraftingTreeProcess(ICraftingService cc, CraftingCalculation job,
                        IPatternDetails details,
                        CraftingTreeNode craftingTreeNode) {
        this.parent = craftingTreeNode;
        this.details = details;
        this.job = job;
        this.craftingService = cc;
        this.assemblerSimulation = details instanceof IAssemblerPattern assembler
            ? job.assemblerSimulation(assembler) : null;
        this.inputs = details.getInputs();
        var patternOutputs = details.getOutputs();
        this.outputs = patternOutputs instanceof RandomAccess ? patternOutputs : new ObjectArrayList<>(patternOutputs);
        this.slotNodes = new CraftingTreeNode[this.inputs.length];

        GenericStack[] replacements = null;
        for (int x = 0; x < this.inputs.length; ++x) {
            var input = this.inputs[x];
            var firstInput = input.possibleInputs()[0];
            var node = new CraftingTreeNode(cc, job, firstInput.what(), firstInput.amount(), this, x);
            this.slotNodes[x] = node;
            if (this.assemblerSimulation != null && !node.getWhat().equals(firstInput.what())) {
                if (replacements == null) replacements = new GenericStack[this.inputs.length];
                replacements[x] = new GenericStack(node.getWhat(), firstInput.amount());
            }
        }
        this.craftableInputs = replacements == null ? null : java.util.Arrays.asList(replacements);
        if (this.assemblerSimulation != null) this.limitQty = true;
        else updateLimitQty();
    }

    static MachineInfo collectMachineInfo(CraftingCalculation calculation, ICraftingService craftingService,
                                          IPatternDetails details) {
        if (!(craftingService instanceof CraftingService service)) {
            return new MachineInfo(List.of(), Map.of());
        }

        return groupMachines(service.getProvidersSnapshot(details), CraftingTreeProcess::getMachineGroup,
            provider -> calculation.resolveMachineLocation(service.getGrid(), provider));
    }

    /** Capture live provider data once on GUI open. Grouping and tree expansion can then run on the display worker. */
    static Function<IPatternDetails, MachineInfo> snapshotMachines(ICraftingService craftingService,
                                                                   Object2LongMap<IPatternDetails> times) {
        var empty = new MachineInfo(List.of(), Map.of());
        if (!(craftingService instanceof CraftingService service)) return pattern -> empty;
        var providers = new Reference2ObjectOpenHashMap<IPatternDetails, List<ICraftingProvider>>();
        var groups = new Reference2ObjectOpenHashMap<ICraftingProvider, PatternContainerGroup>();
        for (var it = Object2LongMaps.fastIterator(times); it.hasNext(); ) {
            var entry = it.next();
            if (entry.getLongValue() <= 0) continue;
            if (providers.size() >= CraftingTreeStackRegistry.MAX_TREE_PROCESSES) {
                throw new IllegalArgumentException("Crafting tree process limit exceeded");
            }
            var pattern = entry.getKey();
            var sources = service.getProvidersSnapshot(pattern);
            providers.put(pattern, sources);
            for (int i = 0, size = sources.size(); i < size; i++) {
                var provider = sources.get(i);
                if (!(provider instanceof TemporaryPseudoCraftingProvider)) {
                    groups.computeIfAbsent(provider, CraftingTreeProcess::getMachineGroup);
                }
            }
        }
        if (groups.isEmpty()) return pattern -> empty;
        var locations = new Reference2ObjectOpenHashMap<ICraftingProvider, CraftingSupplierLocation>();
        for (var node : service.getGrid().getNodes()) {
            var provider = node.getService(ICraftingProvider.class);
            if (provider != null && groups.containsKey(provider) && !locations.containsKey(provider)) {
                locations.put(provider, CraftingSupplierLocator.resolveLocation(node));
                if (locations.size() == groups.size()) break;
            }
        }
        return pattern -> groupMachines(providers.getOrDefault(pattern, List.of()), groups::get, locations::get);
    }

    private static MachineInfo groupMachines(List<ICraftingProvider> providers,
                                             Function<ICraftingProvider, PatternContainerGroup> groupFor,
                                             Function<ICraftingProvider, CraftingSupplierLocation> locationFor) {
        if (providers.isEmpty()) return new MachineInfo(List.of(), Map.of());
        Map<PatternContainerGroup, ObjectLinkedOpenHashSet<CraftingSupplierLocation>> locationsByGroup =
            new Object2ObjectLinkedOpenHashMap<>(1);
        for (int i = 0, size = providers.size(); i < size; i++) {
            var provider = providers.get(i);
            PatternContainerGroup group = groupFor.apply(provider);
            if (group != null) {
                locationsByGroup.computeIfAbsent(group, ignored -> new ObjectLinkedOpenHashSet<>(1));
                CraftingSupplierLocation location = locationFor.apply(provider);
                if (location != null) {
                    locationsByGroup.get(group).add(location);
                }
            }
        }
        var sourceGroups = new ObjectArrayList<>(locationsByGroup.keySet());
        sourceGroups.sort(MACHINE_GROUP_COMPARATOR);
        var groups = new ObjectArrayList<PatternContainerGroup>(sourceGroups.size());
        Map<PatternContainerGroup, List<CraftingSupplierLocation>> locations =
            new Object2ObjectLinkedOpenHashMap<>(sourceGroups.size());
        for (int i = 0, size = sourceGroups.size(); i < size; i++) {
            var sourceGroup = sourceGroups.get(i);
            var tooltip = CollectionLoops.map(sourceGroup.tooltip(), ITextComponent::createCopy);
            var group = new PatternContainerGroup(sourceGroup.icon(), sourceGroup.name().createCopy(), tooltip);
            groups.add(group);
            locations.put(group,
                Collections.unmodifiableList(new ObjectArrayList<>(locationsByGroup.get(sourceGroup))));
        }
        return new MachineInfo(Collections.unmodifiableList(groups), Collections.unmodifiableMap(locations));
    }

    @Nullable
    private static PatternContainerGroup getMachineGroup(ICraftingProvider provider) {
        if (provider instanceof TemporaryPseudoCraftingProvider) {
            return null;
        }
        var g = provider.getTerminalGroup();
        if (g != null) {
            return g;
        }
        return PatternContainerGroup.nothing();
    }

    /**
     * @see CraftingTreeNode#notRecursive
     */
    boolean notRecursive(IPatternDetails details) {
        return this.parent == null || this.parent.notRecursive(details);
    }

    /**
     * Check if this pattern has one of its outputs as input. If that's the case, update {@code limitQty} to make sure
     * we simulate this pattern one by one. Also check for container items.
     *
     * <p>The catalyst of a precise input, which the pattern gives back, and the container a precise input leaves are
     * batched instead, see {@link #slotUnits}: one craft at a time, the calculation costs as much as the requested
     * amount. A precise growing input can also be the requested output: only the first craft needs its seed.
     * Inputs with several possible stacks, whose choice decides what comes back, are still crafted one at a time.</p>
     */
    private void updateLimitQty() {
        var requested = this.parent == null ? null : this.parent.getWhat();
        // With substitutions, the variant a craft takes decides what it leaves
        boolean substitutes = PseudoPatternDetails.unwrap(this.details) instanceof IAssemblerPattern assembler
            && (assembler.canSubstitute() || assembler.canSubstituteFluids());
        for (int x = 0; x < this.inputs.length; x++) {
            var input = this.inputs[x];
            var primaryInput = input.possibleInputs()[0];
            var key = primaryInput.what();
            boolean precise = input.possibleInputs().length == 1 && !substitutes;
            if (!precise) {
                // A later alternative may return a container even when the encoded/default input does not (for
                // example, fluid versus a filled bucket). Its actual choice determines the next craft's inventory.
                for (var possible : input.possibleInputs()) {
                    if (input.getRemainingKey(possible.what()) != null) {
                        this.containerItems = true;
                        this.limitQty = true;
                    }
                    if (getOutputCount(possible.what()) > 0) {
                        this.limitQty = true;
                    }
                }
            }
            long returned = getOutputCount(key);
            var container = input.getRemainingKey(key);
            if (container != null) {
                this.containerItems = true;
            }

            if (returned > 0) {
                boolean grows = returned > KeyAmounts.multiply(key, primaryInput.amount(), input.getMultiplier());
                if (precise && container == null && (!key.equals(requested) || grows) && countSlots(key) == 1) {
                    if (this.catalystReturns == null) this.catalystReturns = new long[this.inputs.length];
                    this.catalystReturns[x] = returned;
                    this.batchedSlots = true;
                } else {
                    this.limitQty = true;
                }
            } else if (container != null) {
                if (precise) {
                    if (this.slotContainers == null) this.slotContainers = new AEKey[this.inputs.length];
                    this.slotContainers[x] = container;
                    this.batchedSlots = true;
                } else {
                    this.limitQty = true;
                }
            }
        }
    }

    private int countSlots(AEKey key) {
        int count = 0;
        for (var input : this.inputs) {
            if (input.possibleInputs()[0].what().equals(key)) {
                count++;
            }
        }
        return count;
    }

    /**
     * How much of the input of a slot a batch of crafts requests, in units of its node.
     */
    private long slotUnits(int slot, long multiplier, long times) {
        if (this.catalystReturns == null || this.catalystReturns[slot] <= 0 || times <= 0) {
            return KeyAmounts.multiply(this.slotNodes[slot].getWhat(), multiplier, times);
        }
        long unit = this.inputs[slot].possibleInputs()[0].amount();
        long perCraft = KeyAmounts.multiply(this.slotNodes[slot].getWhat(), unit, multiplier);
        long lost = Math.max(0, perCraft - this.catalystReturns[slot]);
        long items = KeyAmounts.add(this.slotNodes[slot].getWhat(), perCraft, KeyAmounts.multiply(this.slotNodes[slot].getWhat(), lost, times - 1));
        return KeyAmounts.add(this.slotNodes[slot].getWhat(), items / unit, items % unit == 0 ? 0 : 1);
    }

    /**
     * The most crafts of a batch that the given units of the input of a slot allow.
     */
    private long slotTimes(int slot, long multiplier, long units) {
        if (this.catalystReturns == null || this.catalystReturns[slot] <= 0) {
            return units / multiplier;
        }
        long unit = this.inputs[slot].possibleInputs()[0].amount();
        long perCraft = KeyAmounts.multiply(this.slotNodes[slot].getWhat(), unit, multiplier);
        long items = KeyAmounts.multiply(this.slotNodes[slot].getWhat(), units, unit);
        if (items < perCraft) {
            return 0;
        }
        long lost = perCraft - this.catalystReturns[slot];
        return lost <= 0 ? Long.MAX_VALUE : KeyAmounts.add(this.slotNodes[slot].getWhat(), 1, (items - perCraft) / lost);
    }

    /**
     * The catalyst of a slot left after a batch, from what the batch requested and what its crafts gave back.
     */
    private long catalystReturned(int slot, long times) {
        long unit = this.inputs[slot].possibleInputs()[0].amount();
        long multiplier = this.inputs[slot].getMultiplier();
        long perCraft = KeyAmounts.multiply(this.slotNodes[slot].getWhat(), unit, multiplier);
        long requested = KeyAmounts.multiply(this.slotNodes[slot].getWhat(), slotUnits(slot, multiplier, times), unit);
        long net = KeyAmounts.multiply(this.slotNodes[slot].getWhat(), this.catalystReturns[slot] - perCraft, times);
        return Math.max(0, KeyAmounts.add(this.slotNodes[slot].getWhat(), requested, net));
    }

    private boolean isCatalyst(AEKey key) {
        if (this.catalystReturns == null) return false;
        for (int x = 0; x < this.inputs.length; x++) {
            if (this.catalystReturns[x] > 0 && this.slotNodes[x].getWhat().equals(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Puts the containers the earlier crafts of a batch leave for the later ones into the inventory.
     */
    private @Nullable KeyCounter creditContainers(CraftingSimulationState inv, long times) {
        if (times <= 1 || this.slotContainers == null) {
            return null;
        }
        KeyCounter credited = null;
        for (int x = 0; x < this.inputs.length; x++) {
            var container = this.slotContainers[x];
            if (container == null) continue;
            long amount = KeyAmounts.multiply(container, this.inputs[x].getMultiplier(), times - 1);
            inv.insert(container, amount, Actionable.MODULATE);
            if (credited == null) credited = KeyCounter.checked();
            credited.add(container, amount);
        }
        return credited;
    }

    boolean limitsQuantity() {
        return this.limitQty;
    }

    boolean batchesAssemblerStates() {
        return this.assemblerSimulation != null;
    }

    boolean hasReturnedPrimaryOutput(AEKey key) {
        if (this.assemblerSimulation == null || this.assemblerSimulation.defaultRemainderAmount(key) <= 0) return false;
        for (int i = 0, iLimit = this.outputs.size(); i < iLimit; i++) {
            if (this.outputs.get(i).what().equals(key)) return true;
        }
        return false;
    }

    boolean canReusePreview() {
        return !this.job.isLocalUnitMode() && !this.limitQty && !this.containerItems && !this.batchedSlots;
    }

    long getMaximumCraftableTimes(CraftingSimulationState inv, long maxTimes)
        throws InterruptedException {
        this.job.handlePausing();

        long previousRequestTimes = this.activeRequestTimes;
        this.activeRequestTimes = maxTimes;
        boolean trackPerformance = this.job.isPerformanceTrackingEnabled();
        long start = trackPerformance ? System.nanoTime() : 0;
        long intermediateFinalOutputMarker = this.job.getIntermediateFinalOutputMarker();
        var recursiveMissingSeedsMarker = this.job.getRecursiveMissingSeedsMarker();
        var realSeededRecursiveRequestsMarker = this.job.getRealSeededRecursiveRequestsMarker();
        var realRecursiveSeedsMarker = this.job.getRealRecursiveSeedsMarker();
        var realSeededRecursiveKeysMarker = this.job.getRealSeededRecursiveKeysMarker();
        var recursiveDisplayRequestsMarker = this.job.getRecursiveDisplayRequestsMarker();
        var sharedInputs = new ChildCraftingSimulationState(inv);
        this.job.pushProcess(this);
        try {
            this.reusablePreview = null;
            if (this.assemblerSimulation != null) {
                var marker = this.job.createCalculationMarker();
                this.job.pushMissingSuppression();
                try {
                    return requestAssembler(sharedInputs, maxTimes, true);
                } catch (CraftBranchFailure impossible) {
                    return 0;
                } finally {
                    this.job.popMissingSuppression();
                    this.job.restoreCalculationMarker(marker);
                }
            }
            long craftableTimes = maxTimes;
            if (canReusePreview() && this.slotNodes.length == 1) {
                long requiredPerPattern = this.inputs[0].getMultiplier();
                long availableInputs = this.slotNodes[0].extractAvailableForCrafting(sharedInputs,
                    KeyAmounts.multiply(this.slotNodes[0].getWhat(), requiredPerPattern, craftableTimes));
                craftableTimes = availableInputs / requiredPerPattern;
                // Availability may include an incomplete final craft. Reusing its diff would consume that
                // remainder as well, hiding usable stock from subsequent crafts and overstating missing inputs.
                if (craftableTimes > 0 && availableInputs % requiredPerPattern == 0) {
                    cacheReusablePreview(inv, sharedInputs, craftableTimes, intermediateFinalOutputMarker,
                        recursiveMissingSeedsMarker, realSeededRecursiveRequestsMarker, realRecursiveSeedsMarker,
                        realSeededRecursiveKeysMarker, recursiveDisplayRequestsMarker);
                }
                return craftableTimes;
            }

            if (this.batchedSlots) {
                return getBatchCraftableTimes(inv, maxTimes, () -> {
                    this.job.restoreIntermediateFinalOutputMarker(intermediateFinalOutputMarker);
                    this.job.restoreRecursiveMissingSeedsMarker(recursiveMissingSeedsMarker);
                    this.job.restoreRealSeededRecursiveRequestsMarker(realSeededRecursiveRequestsMarker);
                    this.job.restoreRealRecursiveSeedsMarker(realRecursiveSeedsMarker);
                    this.job.restoreRealSeededRecursiveKeysMarker(realSeededRecursiveKeysMarker);
                    this.job.restoreRecursiveDisplayRequestsMarker(recursiveDisplayRequestsMarker);
                });
            }
            for (int slot = 0; slot < this.slotNodes.length; slot++) {
                long requiredPerPattern = this.inputs[slot].getMultiplier();
                long availableInputs = this.slotNodes[slot].extractAvailableForCrafting(sharedInputs,
                    KeyAmounts.multiply(this.slotNodes[slot].getWhat(), requiredPerPattern, craftableTimes));
                craftableTimes = Math.min(craftableTimes, availableInputs / requiredPerPattern);
                if (craftableTimes == 0) {
                    return 0;
                }
            }
            // A later input may have reduced the batch after earlier inputs were already taken for maxTimes.
            // That preview would consume too much; request the smaller batch afresh instead of applying its diff.
            if (canReusePreview() && craftableTimes > 0 && craftableTimes == maxTimes) {
                cacheReusablePreview(inv, sharedInputs, craftableTimes, intermediateFinalOutputMarker,
                    recursiveMissingSeedsMarker, realSeededRecursiveRequestsMarker, realRecursiveSeedsMarker,
                    realSeededRecursiveKeysMarker, recursiveDisplayRequestsMarker);
            }
            return craftableTimes;
        } finally {
            this.activeRequestTimes = previousRequestTimes;
            this.job.popProcess();
            this.job.restoreIntermediateFinalOutputMarker(intermediateFinalOutputMarker);
            this.job.restoreRecursiveMissingSeedsMarker(recursiveMissingSeedsMarker);
            this.job.restoreRealSeededRecursiveRequestsMarker(realSeededRecursiveRequestsMarker);
            this.job.restoreRealRecursiveSeedsMarker(realRecursiveSeedsMarker);
            this.job.restoreRealSeededRecursiveKeysMarker(realSeededRecursiveKeysMarker);
            this.job.restoreRecursiveDisplayRequestsMarker(recursiveDisplayRequestsMarker);
            if (trackPerformance) {
                this.job.recordPerformanceStage("process-max-craftable inputs=" + this.slotNodes.length,
                    System.nanoTime() - start);
            }
        }
    }

    /**
     * The credited containers depend on the batch size, so a smaller batch is checked again until it holds.
     */
    private long getBatchCraftableTimes(CraftingSimulationState inv, long maxTimes, Runnable restoreMarkers)
        throws InterruptedException {
        long times = maxTimes;
        for (int attempt = 0; attempt < 8; attempt++) {
            long craftable = batchCraftableTimes(inv, times);
            if (craftable >= times || craftable == 0) {
                return Math.min(craftable, times);
            }
            restoreMarkers.run();
            times = craftable;
        }
        return Math.min(1, batchCraftableTimes(inv, 1));
    }

    private long batchCraftableTimes(CraftingSimulationState inv, long times) throws InterruptedException {
        var sharedInputs = new ChildCraftingSimulationState(inv);
        creditContainers(sharedInputs, times);
        long craftable = times;
        for (int x = 0; x < this.slotNodes.length; x++) {
            long multiplier = this.inputs[x].getMultiplier();
            long available = this.slotNodes[x].extractAvailableForCrafting(sharedInputs,
                slotUnits(x, multiplier, craftable));
            craftable = Math.min(craftable, slotTimes(x, multiplier, available));
            if (craftable == 0) {
                return 0;
            }
        }
        return craftable;
    }

    private void cacheReusablePreview(CraftingSimulationState parent, ChildCraftingSimulationState state, long times,
                                      long intermediateFinalOutputMarker, KeyCounter recursiveMissingSeedsMarker,
                                      Set<AEKey> realSeededRecursiveRequestsMarker, Set<AEKey> realRecursiveSeedsMarker,
                                      Set<AEKey> realSeededRecursiveKeysMarker,
                                      Reference2LongMap<CraftingTreeNode> recursiveDisplayRequestsMarker) {
        var recursiveMissingSeeds = this.job.getAddedRecursiveMissingSeeds(recursiveMissingSeedsMarker);
        var clearedRecursiveMissingSeeds = this.job.getClearedRecursiveMissingSeeds(recursiveMissingSeedsMarker);
        var realSeededRecursiveRequests = this.job.getRealSeededRecursiveRequestsDelta(realSeededRecursiveRequestsMarker);
        var realRecursiveSeeds = this.job.getRealRecursiveSeedsDelta(realRecursiveSeedsMarker);
        var realSeededRecursiveKeys = this.job.getRealSeededRecursiveKeysDelta(realSeededRecursiveKeysMarker);
        this.reusablePreview = new Preview(parent, state, times,
            this.job.getIntermediateFinalOutputMarker() - intermediateFinalOutputMarker,
            recursiveMissingSeeds, clearedRecursiveMissingSeeds, realSeededRecursiveRequests,
            realRecursiveSeeds, realSeededRecursiveKeys,
            this.job.getRecursiveDisplayRequestsDelta(recursiveDisplayRequestsMarker));
    }

    boolean applyReusablePreview(CraftingSimulationState inv, long times) {
        var preview = this.reusablePreview;
        if (preview == null || preview.parent() != inv || preview.times() != times) {
            return false;
        }

        for (int i = 0, size = this.outputs.size(); i < size; i++) {
            var out = this.outputs.get(i);
            long outputAmount = KeyAmounts.multiply(out.what(), out.amount(), times);
            if (isFinalOutputPseudoPattern()) {
                preview.state().insertPseudo(out.what(), outputAmount, Actionable.MODULATE);
            } else {
                preview.state().insert(out.what(), outputAmount, Actionable.MODULATE);
            }
        }

        preview.state().addCrafting(details, times);
        preview.state().addBytes(times);
        preview.state().applyDiff(inv);
        if (preview.intermediateFinalOutputAmount() > 0) {
            this.job.addIntermediateFinalOutput(preview.intermediateFinalOutputAmount());
        }
        this.job.applyRecursiveMissingSeedPreview(preview.clearedRecursiveMissingSeeds(),
            preview.recursiveMissingSeeds());
        this.job.addRealSeededRecursiveRequests(preview.realSeededRecursiveRequests());
        this.job.addRealRecursiveSeeds(preview.realRecursiveSeeds());
        this.job.addRealSeededRecursiveKeys(preview.realSeededRecursiveKeys());
        this.job.addRecursiveDisplayRequests(preview.recursiveDisplayRequestsDelta());
        this.reusablePreview = null;
        return true;
    }

    long getReusablePreviewRecursiveMissingSeedAmount(AEKey what) {
        return this.reusablePreview == null ? 0 : this.reusablePreview.recursiveMissingSeeds().get(what);
    }

    void applyReusablePreviewRecursiveMissingSeedsOnly() {
        var preview = this.reusablePreview;
        if (preview == null) {
            return;
        }

        this.job.applyRecursiveMissingSeedPreview(preview.clearedRecursiveMissingSeeds(),
            preview.recursiveMissingSeeds());
        this.reusablePreview = null;
    }

    void request(CraftingSimulationState inv, long times)
        throws CraftBranchFailure, InterruptedException {
        this.job.handlePausing();

        long previousRequestTimes = this.activeRequestTimes;
        this.activeRequestTimes = times;
        this.job.pushProcess(this);
        try {
            if (this.assemblerSimulation != null) {
                requestAssembler(inv, times, false);
                return;
            }
            var containerItems = this.containerItems ? KeyCounter.checked() : null;
            long intermediateFinalOutputMarker = this.job.getIntermediateFinalOutputMarker();
            var credited = creditContainers(inv, times);

            // request and remove inputs...
            requestInputs(inv, times, containerItems, null);

            // by now we must have succeeded, otherwise an exception would have been thrown by request() above

            // add container items, except those already credited to the batch
            if (containerItems != null) {
                containerItems.forEach((entryKey, entryAmount) -> {
                    long amount = entryAmount;
                    if (credited != null) {
                        amount -= credited.get(entryKey);
                    }
                    if (amount > 0) {
                        inv.insert(entryKey, amount, Actionable.MODULATE);
                    }
                    inv.addStackBytes(entryKey, entryAmount, 1);
                });
            }
            if (credited != null) {
                withdrawUnreturnedCredit(inv, credited, containerItems);
            }

            // add crafting results.
            for (int outputIndex = 0, outputIndexLimit = this.outputs.size(); outputIndex < outputIndexLimit; outputIndex++) {
                var out = this.outputs.get(outputIndex);
                if (!isCatalyst(out.what())) {
                    insertOutput(inv, out.what(), KeyAmounts.multiply(out.what(), out.amount(), times));
                }
            }
            for (int x = 0; x < this.inputs.length; x++) {
                if (this.catalystReturns != null && this.catalystReturns[x] > 0) {
                    insertOutput(inv, this.slotNodes[x].getWhat(), catalystReturned(x, times));
                }
            }

            inv.addCrafting(details, times);
            inv.addBytes(times);
            requestIntermediateFinalOutputReplacements(inv,
                this.job.getIntermediateFinalOutputMarker() - intermediateFinalOutputMarker);
        } finally {
            this.job.popProcess();
            this.activeRequestTimes = previousRequestTimes;
        }
    }

    long getTimesRequiredForSiblingRemainders(CraftingTreeNode outputNode, CraftingSimulationState inventory,
                                              long requestedItems, long times) {
        if (this.assemblerSimulation == null || times <= 0) return times;
        var remainders = this.assemblerSimulation.defaultRemainders();
        if (remainders == null || remainders.isEmpty()) return times;

        var requestingProcess = outputNode.getParentProcess();
        if (requestingProcess == null || requestingProcess.activeRequestTimes <= 0) return times;

        long requestingTimes = requestingProcess.activeRequestTimes;
        int requestedSlot = outputNode.getParentSlot();
        for (int slot = 0; slot < requestingProcess.slotNodes.length; slot++) {
            var sibling = requestingProcess.slotNodes[slot];
            if (slot == requestedSlot) continue;

            var key = sibling.getWhat();
            boolean seen = false;
            for (int previous = 0; previous < slot; previous++) {
                var previousSibling = requestingProcess.slotNodes[previous];
                if (previous != requestedSlot && previousSibling.getWhat().equals(key)) {
                    seen = true;
                    break;
                }
            }
            if (seen) continue;
            if (remainders.get(key) <= 0) continue;
            long netOutput = getEffectiveOutputCount(key);
            if (netOutput <= 0) continue;

            long required = 0;
            for (int matchingSlot = slot; matchingSlot < requestingProcess.slotNodes.length; matchingSlot++) {
                var matchingSibling = requestingProcess.slotNodes[matchingSlot];
                if (matchingSlot == requestedSlot || !matchingSibling.getWhat().equals(key)) continue;
                long units = requestingProcess.slotUnits(matchingSlot,
                    requestingProcess.inputs[matchingSlot].getMultiplier(), requestingTimes);
                required = KeyAmounts.add(key, required,
                    KeyAmounts.multiply(key, matchingSibling.getTemplateAmount(), units));
            }
            long missing = Math.max(0, required - inventory.getAvailableAmount(key));
            if (missing == 0) continue;
            if (key.equals(outputNode.getWhat())) {
                if (outputNode.remainderRequestIncludesSiblingInputs()) continue;
                missing = KeyAmounts.add(key, missing, requestedItems);
            }

            long requiredTimes = missing / netOutput;
            if (missing % netOutput != 0) requiredTimes++;
            times = Math.max(times, requiredTimes);
        }
        return times;
    }

    /**
     * Plan transitions between complete grids, batching every repeated grid up to its actual resource boundary.
     */
    private long requestAssembler(CraftingSimulationState inventory, long requested, boolean partial)
        throws InterruptedException, CraftBranchFailure {
        long done = 0;
        while (done < requested) {
            this.job.handlePausing();
            var marker = this.job.createCalculationMarker();
            var step = new ChildCraftingSimulationState(inventory);
            try {
                var selected = Objects.requireNonNull(this.assemblerSimulation).select(step, true, this.craftableInputs);
                if (selected == null) throw this.assemblerSimulation.selectionFailure(this.parent.getWhat(),
                    requested - done, "select-with-missing");
                selected = supplySubstitutes(step, selected, requested - done);
                var keys = acquisitionOrder(selected.consumed());
                acquireInputs(step, keys, selected, null, requested - done, false);
                var result = this.assemblerSimulation.select(step, false);
                if (result == null && acquireInputs(step, keys, selected, null, requested - done, true))
                    result = this.assemblerSimulation.select(step, false);
                if (result == null) throw this.assemblerSimulation.selectionFailure(this.parent.getWhat(),
                    requested - done, "select-after-acquiring-inputs");
                var batch = CraftingAssemblerBatch.plan(this.assemblerSimulation, result, step, requested - done);
                batch = extendAssemblerLifetime(step, batch, result, requested - done);
                long times = batch.crafts;
                if (times <= 0) {
                    var stock = new StringBuilder();
                    result.consumed().forEach((key, amount) -> stock.append(key.toTag()).append(" required=").append(amount)
                        .append(" available=").append(step.getAvailableAmount(key)).append(';'));
                    throw CraftBranchFailure.diagnosed(this.parent.getWhat(), requested - done,
                        PlayerMessages.CraftingZeroAssemblerBatch,
                        "stage=assembler-batch, crafts=" + times + ", remaining=" + (requested - done)
                            + ", " + this.assemblerSimulation.describePattern() + ", stock=[" + stock + "]");
                }
                batch.apply(step);
                batch.consumed.forEach((key, amount) -> step.addStackBytes(key, amount, 1));
                step.addCrafting(this.details, times);
                step.addBytes(times);
                step.applyDiff(inventory);
                done += times;
            } catch (CraftBranchFailure failure) {
                this.job.restoreCalculationMarker(marker);
                if (partial) return done;
                throw failure;
            }
        }
        return done;
    }

    /**
     * The grid allocator has already assigned real stock. A pattern being registered for the
     * preferred material does not imply its ingredients are available. Let other legal producers
     * cover just the shortfall, then validate the resulting grid before publishing their work.
     */
    private CraftingAssemblerSimulation.Result supplySubstitutes(ChildCraftingSimulationState inventory,
                                                                CraftingAssemblerSimulation.Result selected, long count)
        throws InterruptedException {
        var simulation = Objects.requireNonNull(this.assemblerSimulation);
        if (!(this.details instanceof AECraftingPattern pattern) || !pattern.canSubstitute()) return selected;
        for (var entry : selected.consumed()) {
            var key = entry.getKey();
            if (!(key instanceof AEItemKey) || selected.output().get(key) > 0) continue;
            long stock = inventory.getAvailableAmount(key);
            if (stock >= selected.consumed().get(key)) continue;
            var alternatives = new Object2LongLinkedOpenHashMap<AEKey>();
            alternatives.put(key, 0);
            for (int slot = 0; slot < selected.inputs().size(); slot++) {
                var bag = selected.inputs().get(slot);
                if (bag.size() != 1 || !key.matches(bag.getFirst())) continue;
                for (var option : simulation.producers(slot, this.job, this.craftingService)) {
                    if (option.equals(key) || this.job.isRequesting(option)) continue;
                    alternatives.addTo(option, 1);
                }
            }
            if (alternatives.size() == 1) continue;
            long shortage = simulation.required(selected, key, count) - stock;
            var marker = this.job.createCalculationMarker();
            var trial = new ChildCraftingSimulationState(inventory);
            boolean changed = false;
            int slot = findSelectedInputSlot(selected, key);
            for (var route : alternatives.object2LongEntrySet()) {
                // Once the preferred producer can run the current grid, batch it to its real
                // stock boundary. The next grid can then use a different combination of inputs.
                if (shortage == 0 || trial.getAvailableAmount(key) >= selected.consumed().get(key)) break;
                var option = route.getKey();
                long limit = option.equals(key) ? shortage
                    : Math.min(shortage, KeyAmounts.multiply(option, route.getLongValue(), count));
                long made = supplyUpTo(trial, option, limit, slot);
                shortage -= made;
                if (made > 0 && !option.equals(key)) changed = true;
            }
            var filled = changed ? simulation.select(trial, true, this.craftableInputs) : selected;
            if (filled != null && (!changed || filled.consumed().get(key) < selected.consumed().get(key))) {
                trial.applyDiff(inventory);
                selected = filled;
            } else {
                this.job.restoreCalculationMarker(marker);
            }
        }
        return selected;
    }

    // Probe whole batches first. Split only a genuinely partial route, never once per item.
    private long supplyUpTo(CraftingSimulationState inventory, AEKey key, long limit, int slot)
        throws InterruptedException {
        if (trySupply(inventory, key, limit, slot, true)) return limit;
        if (limit == 1 || !trySupply(inventory, key, 1, slot, false)) return 0;
        long low = 1, high = limit - 1;
        while (low < high) {
            long mid = low + (high - low + 1) / 2;
            if (trySupply(inventory, key, mid, slot, false)) low = mid;
            else high = mid - 1;
        }
        return trySupply(inventory, key, low, slot, true) ? low : 0;
    }

    private boolean trySupply(CraftingSimulationState inventory, AEKey key, long additional, int slot, boolean commit)
        throws InterruptedException {
        var marker = this.job.createCalculationMarker();
        var trial = new ChildCraftingSimulationState(inventory);
        boolean accepted = false;
        this.job.pushMissingSuppression();
        try {
            // Stock for this key may already be assigned to other slots of the same grid.
            long amount = KeyAmounts.add(key, inventory.getAvailableAmount(key), additional);
            var node = new CraftingTreeNode(this.craftingService, this.job, key, 1, null, -1);
            node.setRemainderRequestContext(this, slot, true);
            node.request(trial, amount, null);
            if (!this.job.canSupplyBoundaries(trial)) return false;
            if (commit) {
                trial.insert(key, amount, Actionable.MODULATE);
                trial.applyDiff(inventory);
                accepted = true;
            }
            return true;
        } catch (CraftBranchFailure unavailable) {
            return false;
        } finally {
            this.job.popMissingSuppression();
            if (!accepted) this.job.restoreCalculationMarker(marker);
        }
    }

    private ObjectArrayList<AEKey> acquisitionOrder(KeyCounter inputs) {
        var keys = new ObjectArrayList<AEKey>(inputs.size());
        inputs.forEach((key, amount) -> keys.add(key));
        keys.sort(Comparator.comparingInt(key -> this.job.getCraftingFor(key).isEmpty() ? 1 : 0));
        return keys;
    }

    /**
     * First let siblings use and return each other's tools. If a later craft consumed a prepared input
     * and no complete grid remains, keep each replacement outside the inventory until they are all ready.
     * A replacement can itself consume an earlier input, but each distinct key is set aside at most once.
     * Both callers discard the child inventory and restore the calculation marker on failure.
     */
    private boolean acquireInputs(ChildCraftingSimulationState inventory, ObjectArrayList<AEKey> keys,
                                  CraftingAssemblerSimulation.Result selected, @Nullable CraftingAssemblerBatch batch,
                                  long count, boolean replaceConsumed) throws InterruptedException, CraftBranchFailure {
        Object[] elements = keys.elements();
        int size = keys.size();
        int limit = size;
        long[] held = null;
        while (limit > 0) {
            int recheck = 0;
            for (int i = 0; i < limit; i++) {
                if (held != null && held[i] != 0) continue;
                var key = (AEKey) elements[i];
                long needed = batch == null ? selected.consumed().get(key) : batch.required(key, count);
                if (inventory.getAvailableAmount(key) >= needed) continue;
                long amount = batch == null ? Objects.requireNonNull(assemblerSimulation).required(selected, key, count) : needed;
                var node = new CraftingTreeNode(craftingService, job, key, 1, null, -1);
                if (batch == null) {
                    int slot = findSelectedInputSlot(selected, key);
                    if (slot >= 0) node.setRemainderRequestContext(this, slot, true);
                }
                node.request(inventory, amount, null);
                if (replaceConsumed) {
                    if (held == null) held = new long[size];
                    held[i] = amount;
                    recheck = i;
                } else {
                    inventory.insert(key, amount, Actionable.MODULATE);
                }
            }
            limit = recheck;
        }
        if (held == null) return false;
        for (int i = 0; i < held.length; i++)
            if (held[i] > 0) inventory.insert((AEKey) elements[i], held[i], Actionable.MODULATE);
        return true;
    }

    private int findSelectedInputSlot(CraftingAssemblerSimulation.Result result, AEKey key) {
        for (int slot = 0, slotLimit = result.inputs().size(); slot < slotLimit; slot++) {
            for (var input : result.inputs().get(slot)) {
                if (input.what().equals(key)) return slot;
            }
        }
        return -1;
    }

    /**
     * Repeat a fully observed tool lifetime, acquiring replacements in bulk instead of rediscovering it per tool.
     */
    private CraftingAssemblerBatch extendAssemblerLifetime(CraftingSimulationState inventory, CraftingAssemblerBatch batch,
                                                           CraftingAssemblerSimulation.Result first, long limit)
        throws InterruptedException {
        if (batch.crafts <= 0 || limit / batch.crafts < 2 || batch.returned.isEmpty()) return batch;
        boolean wearsOut = false;
        for (var peak : batch.peak) {
            if (peak.getLongValue() <= 0) continue;
            var key = peak.getKey();
            if (first.consumed().get(key) == 0) return batch; // The observed run mixed different initial states.
            if (batch.delta.get(key) >= 0) continue;
            boolean encoded = false;
            for (var input : this.inputs) if (input.possibleInputs()[0].what().equals(key)) encoded = true;
            if (!encoded) return batch;
            for (var returned : batch.returned) {
                if (returned.getKey().getPrimaryKey() == key.getPrimaryKey()
                    || Objects.requireNonNull(this.assemblerSimulation).acceptsReplacement(key, returned.getKey())) {
                    // A still-usable (or rechargeable) remainder means this is only a lifetime prefix.
                    if (batch.delta.get(returned.getKey()) > 0) return batch;
                    wearsOut = true;
                }
            }
        }
        if (!wearsOut) return batch;
        long repeats = limit / batch.crafts;
        var marker = this.job.createCalculationMarker();
        var expanded = new ChildCraftingSimulationState(inventory);
        try {
            var keys = acquisitionOrder(batch.peak);
            acquireInputs(expanded, keys, first, batch, repeats, false);
            boolean ready = batch.repeats(expanded, repeats) == repeats;
            if (!ready && acquireInputs(expanded, keys, first, batch, repeats, true))
                ready = batch.repeats(expanded, repeats) == repeats;
            if (ready) {
                expanded.applyDiff(inventory);
                return batch.repeated(repeats);
            }
        } catch (CraftBranchFailure failure) {
            // The original batch is still feasible, including when CRAFT_LESS reaches a real resource limit.
        }
        this.job.restoreCalculationMarker(marker);
        return batch;
    }

    /**
     * The crafts may have taken other variants than the credited containers were left for. What they did not leave is
     * taken back, and what the crafts below already used of it is missing.
     */
    private void withdrawUnreturnedCredit(CraftingSimulationState inv, KeyCounter credited,
                                          @Nullable KeyCounter containerItems) {
        credited.forEach((entryKey, entryAmount) -> {
            long returned = containerItems == null ? 0 : containerItems.get(entryKey);
            long excess = entryAmount - returned;
            if (excess <= 0) return;
            long withdrawn = inv.extract(entryKey, excess, Actionable.MODULATE);
            if (withdrawn < excess) {
                this.job.addMissing(entryKey, excess - withdrawn);
            }
        });
    }

    private void insertOutput(CraftingSimulationState inv, AEKey what, long amount) {
        if (isFinalOutputPseudoPattern()) {
            inv.insertPseudo(what, amount, Actionable.MODULATE);
        } else {
            inv.insert(what, amount, Actionable.MODULATE);
        }
    }

    private void requestInputs(CraftingSimulationState inv, long times, @Nullable KeyCounter containerItems,
                               @Nullable AEKey skippedInput)
        throws CraftBranchFailure, InterruptedException {
        for (int x = 0; x < this.slotNodes.length; x++) {
            var node = this.slotNodes[x];
            if (node.getWhat().equals(skippedInput)) {
                continue;
            }
            var key = node.getWhat();
            long multiplier = this.inputs[x].getMultiplier();
            long units = skippedInput == null ? slotUnits(x, multiplier, times)
                : KeyAmounts.multiply(key, multiplier, times);
            long requiredExtractBefore = inv.getRequiredExtractAmount(key);
            long missingBefore = this.job.getMissingItems().get(key);
            node.request(inv, units, containerItems);
            recordTreeInputDisplayAmount(inv, node, requiredExtractBefore, missingBefore);
        }
    }

    private void requestIntermediateFinalOutputReplacements(CraftingSimulationState inv, long intermediateAmount)
        throws CraftBranchFailure, InterruptedException {
        // A batched growing output already accounts for its returned seed and delivers the net gain.
        // Charging another craft for that seed can exceed the very fuel bound established by the preview.
        if (isCatalyst(this.job.getOutput())) return;
        long outputCount = getOutputCount(this.job.getOutput());
        if (intermediateAmount <= 0 || outputCount <= 0 || !this.parent.getWhat().equals(this.job.getOutput())) {
            return;
        }
        var skippedInput = getSkippedRecursiveFinalOutputInput();
        if (skippedInput == null || this.slotNodes.length <= 1) {
            return;
        }

        long extraTimes = (intermediateAmount + outputCount - 1) / outputCount;
        long marker = this.job.getIntermediateFinalOutputMarker();
        requestInputs(inv, extraTimes, null, skippedInput);
        this.job.restoreIntermediateFinalOutputMarker(marker);
        inv.addCrafting(details, extraTimes);
        inv.addBytes(extraTimes);
    }

    @Nullable
    private AEKey getSkippedRecursiveFinalOutputInput() {
        for (CraftingTreeNode node : this.slotNodes) {
            if (this.job.isRecursiveFinalOutputInput(node.getWhat())) {
                return node.getWhat();
            }
        }
        return null;
    }

    void addTreeRequestTimes(long times) {
        this.treeRequestTimes = KeyAmounts.add(this.details.getPrimaryOutput().what(), this.treeRequestTimes, times);
    }

    private void recordTreeInputDisplayAmount(CraftingSimulationState inv, CraftingTreeNode node,
                                              long requiredExtractBefore, long missingBefore) {
        if (!node.hasSelfReturningRemainderInput()) {
            return;
        }

        var key = node.getWhat();
        long extractedDelta = inv.getRequiredExtractAmount(key) - requiredExtractBefore;
        long missingDelta = this.job.getMissingItems().get(key) - missingBefore;
        long delta = Math.max(0, extractedDelta) + Math.max(0, missingDelta);
        if (this.treeInputDisplayAmounts == null) {
            this.treeInputDisplayAmounts = new Object2LongOpenHashMap<>(this.inputs.length);
        }
        this.treeInputDisplayAmounts.put(node, KeyAmounts.add(node.getWhat(), this.treeInputDisplayAmounts.getLong(node), delta));
    }

    public boolean hasTreeInputDisplayAmount(CraftingTreeNode node) {
        return this.treeInputDisplayAmounts != null && this.treeInputDisplayAmounts.containsKey(node);
    }

    public long getTreeInputDisplayAmount(CraftingTreeNode node) {
        return this.treeInputDisplayAmounts == null ? 0 : this.treeInputDisplayAmounts.getLong(node);
    }

    public long getTreeDisplayTimes() {
        return treeRequestTimes;
    }

    public long getTreeRequestTimes() {
        return treeRequestTimes;
    }

    private boolean isFinalOutputPseudoPattern() {
        return PseudoPatternDetails.isPseudo(this.details)
            && PseudoPatternDetails.unwrap(this.details) instanceof AEProcessingPattern
            && getOutputCount(this.job.getOutput()) > 0;
    }

    long getNodeCount() {
        long tot = 0;

        for (CraftingTreeNode node : this.slotNodes) {
            tot += node.getNodeCount();
        }

        return tot;
    }

    int getDepth() {
        int depth = 1;
        for (CraftingTreeNode node : this.slotNodes) {
            depth = Math.max(depth, 1 + node.getDepth());
        }
        return depth;
    }

    long getPatternNodeCount() {
        long total = 0;
        for (CraftingTreeNode node : this.slotNodes) {
            total += node.getPatternNodeCount();
        }
        return total;
    }

    long getOutputCount(AEKey what) {
        long tot = 0;

        for (int i = 0, size = this.outputs.size(); i < size; i++) {
            var output = this.outputs.get(i);
            if (what.matches(output)) {
                tot = KeyAmounts.add(what, tot, output.amount());
            }
        }
        if (this.assemblerSimulation != null) {
            tot = KeyAmounts.add(what, tot, this.assemblerSimulation.defaultRemainderAmount(what));
        }

        return tot;
    }

    long getEffectiveOutputCount(AEKey what) {
        long output = getOutputCount(what);
        long input = getInputCount(what);
        if (input <= 0 || output <= input) {
            return output;
        }
        return output - input;
    }

    long getInputCount(AEKey what) {
        long total = 0;

        for (var input : this.inputs) {
            for (var possibleInput : input.possibleInputs()) {
                if (what.matches(possibleInput)) {
                    total = KeyAmounts.add(what, total,
                        KeyAmounts.multiply(what, possibleInput.amount(), input.getMultiplier()));
                    break;
                }
            }
        }

        return total;
    }

    void accumulateNet(KeyCounter netByKey) {
        accumulateNet(netByKey, 1);
    }

    void accumulateNet(KeyCounter netByKey, long times) {
        for (int i = 0, size = this.outputs.size(); i < size; i++) {
            var output = this.outputs.get(i);
            netByKey.add(output.what(), KeyAmounts.multiply(output.what(), output.amount(), times));
        }
        for (int slot = 0; slot < this.slotNodes.length; slot++) {
            var node = this.slotNodes[slot];
            netByKey.add(node.getWhat(),
                KeyAmounts.subtract(node.getWhat(), 0, KeyAmounts.multiply(node.getWhat(), node.getTemplateAmount(),
                    KeyAmounts.multiply(node.getWhat(), this.inputs[slot].getMultiplier(), times))));
        }
    }

    void accumulateInputKeys(Set<AEKey> inputKeys) {
        for (CraftingTreeNode node : this.slotNodes) {
            inputKeys.add(node.getWhat());
        }
    }

    boolean hasMultiplePaths() {
        for (var node : this.slotNodes) {
            if (node.hasMultiplePaths()) {
                return true;
            }
        }
        return false;
    }

    void resetPossible() {
        this.possible = true;
        this.reusablePreview = null;
        this.treeRequestTimes = 0;
        if (this.treeInputDisplayAmounts != null) this.treeInputDisplayAmounts.clear();
        for (CraftingTreeNode node : this.slotNodes) {
            node.resetPossible();
        }
    }

    public IPatternDetails getDetails() {
        return this.details;
    }

    /**
     * The key of the node this process crafts for, or null if it has none.
     */
    @Nullable
    AEKey getRequestedKey() {
        return this.parent == null ? null : this.parent.getWhat();
    }

    public List<PatternContainerGroup> getMachineGroups() {
        return getMachineInfo().groups();
    }

    public Map<PatternContainerGroup, List<CraftingSupplierLocation>> getMachineLocations() {
        return getMachineInfo().locations();
    }

    private MachineInfo getMachineInfo() {
        var result = this.machineInfo;
        if (result == null) {
            result = this.job.getMachineInfo(this.details);
            this.machineInfo = result;
        }
        return result;
    }

    public Object2LongMap<CraftingTreeNode> getNodes() {
        var result = this.nodes;
        if (result == null) {
            synchronized (this) {
                result = this.nodes;
                if (result == null) {
                    var amounts = new long[this.slotNodes.length];
                    for (int slot = 0; slot < this.slotNodes.length; slot++) {
                        amounts[slot] = this.inputs[slot].getMultiplier();
                    }
                    // Slot nodes are distinct and never replaced. Share the array and publish immutable entries;
                    // fastutil's unmodifiable set wrapper alone does not protect mutable map entries.
                    var ordered = new NodeMap(this.slotNodes, amounts);
                    this.nodes = result = Object2LongMaps.unmodifiable(ordered);
                }
            }
        }
        return result;
    }

    public record MachineInfo(List<PatternContainerGroup> groups,
                              Map<PatternContainerGroup, List<CraftingSupplierLocation>> locations) {
    }

    private static final class NodeMap extends AbstractObject2LongMap<CraftingTreeNode> {
        private final CraftingTreeNode[] nodes;
        private final long[] amounts;

        NodeMap(CraftingTreeNode[] nodes, long[] amounts) {
            this.nodes = nodes;
            this.amounts = amounts;
        }

        @Override
        public int size() {
            return nodes.length;
        }

        @Override
        public long getLong(Object key) {
            for (int i = 0; i < nodes.length; i++) {
                if (nodes[i] == key) return amounts[i];
            }
            return 0;
        }

        @Override
        public ObjectSet<Entry<CraftingTreeNode>> object2LongEntrySet() {
            return new AbstractObjectSet<>() {
                @Override
                public int size() {
                    return nodes.length;
                }

                @Override
                public @NotNull ObjectIterator<Entry<CraftingTreeNode>> iterator() {
                    return new ObjectIterator<>() {
                        private int next;

                        @Override
                        public boolean hasNext() {
                            return next < nodes.length;
                        }

                        @Override
                        public Entry<CraftingTreeNode> next() {
                            if (!hasNext()) throw new NoSuchElementException();
                            int index = next++;
                            return new BasicEntry<>(nodes[index], amounts[index]);
                        }
                    };
                }
            };
        }
    }

    private record Preview(CraftingSimulationState parent, ChildCraftingSimulationState state, long times,
                           long intermediateFinalOutputAmount, KeyCounter recursiveMissingSeeds,
                           KeyCounter clearedRecursiveMissingSeeds,
                           Set<AEKey> realSeededRecursiveRequests,
                           Set<AEKey> realRecursiveSeeds,
                           Set<AEKey> realSeededRecursiveKeys,
                           Reference2LongMap<CraftingTreeNode> recursiveDisplayRequestsDelta) {
    }
}
