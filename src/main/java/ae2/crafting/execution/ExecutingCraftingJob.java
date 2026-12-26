/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2021, TeamAppliedEnergistics, All rights reserved.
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

package ae2.crafting.execution;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.networking.crafting.CraftingJobOptions;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftingAssemblerDispatch;
import ae2.crafting.CraftingDispatchOrder;
import ae2.crafting.CraftingLink;
import ae2.crafting.CraftingSeedReservations;
import ae2.crafting.TemporaryProviderCarrier;
import ae2.crafting.TemporaryPseudoCraftingProvider;
import ae2.crafting.inv.ICraftingInventory;
import ae2.crafting.inv.ListCraftingInventory;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.util.CollectionLoops;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraftforge.common.util.Constants;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.List;

public class ExecutingCraftingJob {
    private static final String NBT_LINK = "link";
    private static final String NBT_PLAYER_ID = "playerId";
    private static final String NBT_FINAL_OUTPUT = "finalOutput";
    private static final String NBT_WAITING_FOR = "waitingFor";
    private static final String NBT_PSEUDO_INVENTORY = "pseudoInventory";
    private static final String NBT_TIME_TRACKER = "timeTracker";
    private static final String NBT_REMAINING_AMOUNT = "remainingAmount";
    private static final String NBT_PENDING_REQUESTER_OUTPUT = "pendingRequesterOutput";
    private static final String NBT_REQUESTER_OUTPUT_UNKNOWN = "requesterOutputUnknown";
    private static final String NBT_REMAINING_INTERMEDIATE_FINAL_OUTPUT = "remainingIntermediateFinalOutput";
    private static final String NBT_PLAN_BYTES = "planBytes";
    private static final String NBT_TOTAL_FINAL_OUTPUT_AMOUNT = "totalFinalOutputAmount";
    private static final String NBT_TASKS = "tasks";
    private static final String NBT_DISPATCH_ORDER = "dispatchOrder";
    private static final String NBT_TASK_PSEUDO = "pseudo";
    private static final String NBT_TEMPORARY_PATTERNS = "temporaryPatterns";
    private static final String NBT_SUSPENDED = "suspended";
    private static final String NBT_PRIORITY = "priority";
    private static final String NBT_SUBSCRIBED = "subscribed";
    private static final String NBT_CRAFTING_PROGRESS = "#craftingProgress";

    final CraftingLink link;
    final ListCraftingInventory waitingFor;
    final ListCraftingInventory pseudoInventory;
    final Object2ObjectMap<IPatternDetails, TaskProgress> tasks = new Object2ObjectOpenHashMap<>();
    @Nullable
    final Integer playerId;
    final Object2ObjectMap<IPatternDetails, TemporaryPseudoCraftingProvider> temporaryProviders = new Object2ObjectOpenHashMap<>();
    final ElapsedTimeTracker timeTracker;
    // Owner-thread scheduling state only; a new or restored job starts at the beginning.
    int schedulingCursor;
    ObjectIterator<Object2ObjectMap.Entry<IPatternDetails, TaskProgress>> schedulingIterator;
    GenericStack finalOutput;
    int schedulingTaskCount;
    long totalFinalOutputAmount;
    long remainingAmount;
    long pendingRequesterOutput;
    boolean requesterOutputUnknown;
    long remainingIntermediateFinalOutput;
    long planBytes;
    boolean suspended;
    int priority;
    boolean subscribed;
    private CraftingSeedReservations seedReservations;
    private CraftingDispatchOrder dispatchOrder;
    long reservationRevision;

    ExecutingCraftingJob(ICraftingPlan plan, CraftingDifferenceListener postCraftingDifference, CraftingLink link,
                         @Nullable Integer playerId, KeyCounter remainingMissingItems, CraftingJobOptions options) {
        this(plan, postCraftingDifference, link, playerId, options);
        addMissingItems(remainingMissingItems);
    }

    ExecutingCraftingJob(ICraftingPlan plan, CraftingDifferenceListener postCraftingDifference, CraftingLink link,
                         @Nullable Integer playerId, CraftingJobOptions options) {
        this.finalOutput = plan.finalOutput();
        this.totalFinalOutputAmount = this.finalOutput.amount();
        this.remainingAmount = this.finalOutput.amount();
        this.remainingIntermediateFinalOutput = plan.intermediateFinalOutputAmount();
        this.planBytes = plan.bytes();
        this.waitingFor = new ListCraftingInventory(postCraftingDifference::onCraftingDifference);
        this.pseudoInventory = new ListCraftingInventory(postCraftingDifference::onCraftingDifference);
        addTemporaryProviders(plan);

        // Fill waiting for and tasks
        this.timeTracker = new ElapsedTimeTracker();
        addWaitingFor(plan.emittedItems());
        addTasks(plan);
        var order = CraftingDispatchOrder.forPlan(plan);
        if (!order.isEmpty()) this.dispatchOrder = new CraftingDispatchOrder(order);
        this.link = link;
        this.playerId = playerId;
        this.suspended = false;
        this.priority = options.priority();
        this.subscribed = options.subscribed();
    }

    ExecutingCraftingJob(NBTTagCompound data,
                         CraftingDifferenceListener postCraftingDifference, CraftingCpuLogic cpu) {
        this.link = new CraftingLink(data.getCompoundTag(NBT_LINK), cpu.cluster);
        this.finalOutput = GenericStack.readTag(data.getCompoundTag(NBT_FINAL_OUTPUT));
        if (this.finalOutput == null) {
            throw new IllegalArgumentException("Saved crafting job has no final output");
        }
        this.totalFinalOutputAmount = data.hasKey(NBT_TOTAL_FINAL_OUTPUT_AMOUNT, Constants.NBT.TAG_LONG)
            ? data.getLong(NBT_TOTAL_FINAL_OUTPUT_AMOUNT)
            : GenericStack.getStackSizeOrZero(this.finalOutput);
        this.remainingAmount = data.getLong(NBT_REMAINING_AMOUNT);
        this.pendingRequesterOutput = Math.max(0, data.getLong(NBT_PENDING_REQUESTER_OUTPUT));
        this.requesterOutputUnknown = data.getBoolean(NBT_REQUESTER_OUTPUT_UNKNOWN);
        this.remainingIntermediateFinalOutput = data.getLong(NBT_REMAINING_INTERMEDIATE_FINAL_OUTPUT);
        this.planBytes = data.hasKey(NBT_PLAN_BYTES, Constants.NBT.TAG_LONG)
            ? data.getLong(NBT_PLAN_BYTES)
            : 0;
        this.waitingFor = new ListCraftingInventory(postCraftingDifference::onCraftingDifference);
        this.waitingFor.list.moveFrom(CraftingCpuLogic.savedResources(data, NBT_WAITING_FOR));
        this.pseudoInventory = new ListCraftingInventory(postCraftingDifference::onCraftingDifference);
        this.pseudoInventory.list.moveFrom(CraftingCpuLogic.savedResources(data, NBT_PSEUDO_INVENTORY));
        this.timeTracker = new ElapsedTimeTracker(data.getCompoundTag(NBT_TIME_TRACKER));
        if (data.hasKey(NBT_PLAYER_ID, Constants.NBT.TAG_INT)) {
            this.playerId = data.getInteger(NBT_PLAYER_ID);
        } else {
            this.playerId = null;
        }

        NBTTagList tasksTag = CraftingCpuLogic.savedList(data, NBT_TASKS);
        int taskCount = tasksTag.tagCount();
        var savedPatterns = new ObjectArrayList<IPatternDetails>(taskCount);
        for (int i = 0; i < taskCount; ++i) {
            final NBTTagCompound item = tasksTag.getCompoundTagAt(i);
            var pattern = AEItemKey.fromTag(item);
            var details = pattern != null ? PatternDetailsHelper.decodePattern(pattern, cpu.cluster.getLevel()) : null;
            if (details == null) {
                throw new IllegalArgumentException("Unavailable saved crafting pattern at task " + i);
            }
            if (item.getBoolean(NBT_TASK_PSEUDO)) {
                details = PseudoPatternDetails.wrap(details);
            }
            final TaskProgress tp = new TaskProgress();
            tp.value = item.getLong(NBT_CRAFTING_PROGRESS);
            this.tasks.put(details, tp);
            savedPatterns.add(details);
        }
        if (data.hasKey(NBT_DISPATCH_ORDER)) {
            this.dispatchOrder = CraftingDispatchOrder.readFromNBT(CraftingCpuLogic.savedList(data, NBT_DISPATCH_ORDER), savedPatterns,
                p -> this.tasks.get(p).value);
        }
        NBTTagList temporaryPatternsTag = CraftingCpuLogic.savedList(data, NBT_TEMPORARY_PATTERNS);
        for (int i = 0, size = temporaryPatternsTag.tagCount(); i < size; i++) {
            var item = temporaryPatternsTag.getCompoundTagAt(i);
            var pattern = AEItemKey.fromTag(item);
            var details = pattern != null ? PatternDetailsHelper.decodePattern(pattern, cpu.cluster.getLevel()) : null;
            if (details == null) {
                throw new IllegalArgumentException("Unavailable saved temporary crafting pattern at " + i);
            }
            var provider = new TemporaryPseudoCraftingProvider(details);
            this.temporaryProviders.put(provider.pattern(), provider);
        }

        this.suspended = data.getBoolean(NBT_SUSPENDED);
        this.priority = data.getInteger(NBT_PRIORITY);
        // Older jobs were governed only by the client-wide notification preference, so preserve that behavior.
        this.subscribed = !data.hasKey(NBT_SUBSCRIBED, Constants.NBT.TAG_BYTE) || data.getBoolean(NBT_SUBSCRIBED);
    }

    CraftingSeedReservations seedReservations() {
        if (seedReservations == null) {
            seedReservations = new CraftingSeedReservations(tasks.keySet(), pattern -> tasks.get(pattern).value);
        }
        return seedReservations;
    }

    int dispatchLimit(IPatternDetails pattern, int maximum) {
        return this.dispatchOrder == null ? maximum : this.dispatchOrder.limit(pattern, maximum);
    }

    ICraftingInventory protectInputs(IPatternDetails pattern, ICraftingInventory inventory) {
        return this.dispatchOrder == null ? seedReservations().protect(pattern, inventory) : this.dispatchOrder.protect(pattern, inventory);
    }

    void acceptedDispatch(IPatternDetails pattern, int count) {
        if (this.dispatchOrder != null) this.dispatchOrder.accepted(pattern, count);
        reservationRevision++;
    }

    void addMissingItems(KeyCounter remainingMissingItems) {
        addWaitingFor(remainingMissingItems);
    }

    NBTTagCompound writeToNBT() {
        NBTTagCompound data = new NBTTagCompound();

        NBTTagCompound linkData = new NBTTagCompound();
        link.writeToNBT(linkData);
        data.setTag(NBT_LINK, linkData);

        data.setTag(NBT_FINAL_OUTPUT, GenericStack.writeTag(finalOutput));

        data.setTag(NBT_WAITING_FOR, waitingFor.writeToNBT());
        data.setTag(NBT_PSEUDO_INVENTORY, pseudoInventory.writeToNBT());
        data.setTag(NBT_TIME_TRACKER, timeTracker.writeToNBT());

        final NBTTagList list = new NBTTagList();
        var patternIndices = this.dispatchOrder == null ? null : new Object2IntOpenHashMap<IPatternDetails>(this.tasks.size());
        if (patternIndices != null) patternIndices.defaultReturnValue(-1);
        for (var it = Object2ObjectMaps.fastIterator(this.tasks); it.hasNext(); ) {
            var e = it.next();
            if (patternIndices != null) patternIndices.put(e.getKey(), list.tagCount());
            var item = e.getKey().getDefinition().toTag();
            item.setLong(NBT_CRAFTING_PROGRESS, e.getValue().value);
            item.setBoolean(NBT_TASK_PSEUDO, PseudoPatternDetails.isPseudo(e.getKey()));
            list.appendTag(item);
        }
        data.setTag(NBT_TASKS, list);
        if (patternIndices != null)
            data.setTag(NBT_DISPATCH_ORDER, this.dispatchOrder.writeToNBT(patternIndices::getInt));

        final NBTTagList temporaryPatterns = new NBTTagList();
        for (var it = Object2ObjectMaps.fastIterator(this.temporaryProviders); it.hasNext(); ) {
            var provider = it.next().getValue();
            temporaryPatterns.appendTag(PseudoPatternDetails.unwrap(provider.pattern()).getDefinition().toTag());
        }
        data.setTag(NBT_TEMPORARY_PATTERNS, temporaryPatterns);

        data.setLong(NBT_REMAINING_AMOUNT, remainingAmount);
        data.setLong(NBT_PENDING_REQUESTER_OUTPUT, pendingRequesterOutput);
        data.setBoolean(NBT_REQUESTER_OUTPUT_UNKNOWN, requesterOutputUnknown);
        data.setLong(NBT_REMAINING_INTERMEDIATE_FINAL_OUTPUT, remainingIntermediateFinalOutput);
        data.setLong(NBT_PLAN_BYTES, planBytes);
        data.setLong(NBT_TOTAL_FINAL_OUTPUT_AMOUNT, totalFinalOutputAmount);
        if (this.playerId != null) {
            data.setInteger(NBT_PLAYER_ID, this.playerId);
        }

        data.setBoolean(NBT_SUSPENDED, suspended);
        data.setInteger(NBT_PRIORITY, priority);
        data.setBoolean(NBT_SUBSCRIBED, subscribed);
        return data;
    }

    Iterable<ICraftingProvider> getProvidersForPattern(IPatternDetails details) {
        var provider = this.temporaryProviders.get(details);
        if (provider != null) {
            return List.of(provider);
        }
        return List.of();
    }

    boolean isTemporaryPattern(IPatternDetails details) {
        // The same encoded processing pattern can also be a real machine task of a merged order.
        return PseudoPatternDetails.isPseudo(details) && this.temporaryProviders.containsKey(details);
    }

    /**
     * A terminal order displays its primary result. Its other outputs stay with the player when crafting by hand.
     */
    List<GenericStack> scheduledOutputs(IPatternDetails pattern) {
        var outputs = pattern.getOutputs();
        return outputs.size() > 1 && isTemporaryPattern(pattern) ? List.of(outputs.getFirst()) : outputs;
    }

    /**
     * True when the final output of this job is only a placeholder that the player crafts by hand, as a batch order of
     * the crafting terminal submits it.
     */
    boolean hasPlaceholderFinalOutput() {
        return !this.temporaryProviders.isEmpty();
    }

    void merge(ICraftingPlan plan, KeyCounter remainingMissingItems, int priority) {
        var planFinalOutput = plan.finalOutput();
        if (!this.finalOutput.what().equals(planFinalOutput.what())) {
            throw new IllegalArgumentException("Cannot merge crafting jobs with different final outputs");
        }

        if (this.dispatchOrder == null && !CraftingDispatchOrder.forPlan(plan).isEmpty()) {
            this.dispatchOrder = new CraftingDispatchOrder(CraftingDispatchOrder.unordered(this.tasks.keySet(), p -> this.tasks.get(p).value));
        }
        if (this.dispatchOrder != null) this.dispatchOrder.append(plan);

        this.remainingAmount = LongMath.saturatedAdd(this.remainingAmount, planFinalOutput.amount());
        this.totalFinalOutputAmount = LongMath.saturatedAdd(this.totalFinalOutputAmount, planFinalOutput.amount());
        this.finalOutput = new GenericStack(this.finalOutput.what(), this.totalFinalOutputAmount);
        this.remainingIntermediateFinalOutput = LongMath.saturatedAdd(this.remainingIntermediateFinalOutput,
            plan.intermediateFinalOutputAmount());
        this.planBytes = LongMath.saturatedAdd(this.planBytes, plan.bytes());

        addTemporaryProviders(plan);

        addWaitingFor(plan.emittedItems());
        addWaitingFor(remainingMissingItems);
        addTasks(plan);
        this.priority = priority;
    }

    private void addTemporaryProviders(ICraftingPlan plan) {
        if (plan instanceof TemporaryProviderCarrier carrier) {
            for (var provider : carrier.temporaryProviders()) {
                for (var pattern : provider.getAvailablePatterns()) {
                    var temporaryProvider = provider instanceof TemporaryPseudoCraftingProvider temporary
                        ? temporary
                        : new TemporaryPseudoCraftingProvider(pattern);
                    this.temporaryProviders.put(temporaryProvider.pattern(), temporaryProvider);
                }
            }
        }
    }

    private void addWaitingFor(KeyCounter entries) {
        entries.forEach((key, amount) -> {
            waitingFor.insert(key, amount, Actionable.MODULATE);
            timeTracker.addMaxItems(amount, key.getType());
        });
    }

    private void addTasks(ICraftingPlan plan) {
        seedReservations = null;
        reservationRevision++;
        for (var it = Object2LongMaps.fastIterator(plan.patternTimes()); it.hasNext(); ) {
            var entry = it.next();
            var pattern = entry.getKey();
            long crafts = entry.getLongValue();
            var progress = tasks.computeIfAbsent(pattern, ignored -> new TaskProgress());
            if (pattern instanceof IAssemblerPattern assembler) {
                if (progress.value == 0) {
                    progress.assembly = new CraftingAssemblerDispatch(assembler, plan);
                } else {
                    if (progress.assembly == null) progress.assembly = new CraftingAssemblerDispatch(assembler, null);
                    progress.assembly.append(plan, progress.value, crafts);
                }
            }
            progress.value = LongMath.saturatedAdd(progress.value, crafts);
            // Deliveries and the tracker both use raw key amounts. Unit conversion belongs to the display.
            CollectionLoops.forEach(scheduledOutputs(pattern), output ->
                timeTracker.addMaxItems(LongMath.saturatedMultiply(output.amount(), crafts), output.what().getType()));
        }
    }

    long estimateRemainingPlanBytes() {
        if (this.planBytes <= 0) {
            return 0;
        }
        if (this.totalFinalOutputAmount <= 0) {
            return this.planBytes;
        }

        long remaining = Math.clamp(this.remainingAmount, 0, this.totalFinalOutputAmount);
        if (remaining == this.totalFinalOutputAmount) {
            return this.planBytes;
        }
        long remainingFinalOutputBytes;
        if (remaining <= Long.MAX_VALUE / this.planBytes) {
            remainingFinalOutputBytes = this.planBytes * remaining / this.totalFinalOutputAmount;
        } else {
            remainingFinalOutputBytes = BigInteger.valueOf(this.planBytes).multiply(BigInteger.valueOf(remaining))
                                                  .divide(BigInteger.valueOf(this.totalFinalOutputAmount)).longValueExact();
        }
        return Math.max(remainingFinalOutputBytes, 1);
    }

    @FunctionalInterface
    interface CraftingDifferenceListener {
        void onCraftingDifference(AEKey what);
    }

    public static class TaskProgress {
        long value = 0;
        CraftingAssemblerDispatch assembly;
    }
}
