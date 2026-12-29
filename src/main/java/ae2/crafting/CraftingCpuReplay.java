package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.inv.ICraftingInventory;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.util.CollectionLoops;

import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.ObjLongConsumer;

/**
 * Replays a plan the way a crafting CPU runs it. The CPU starts with the used, emitted and missing items of the plan
 * and visits its tasks in turn, in the order of {@link ae2.crafting.execution.ExecutingCraftingJob#tasks}, pushing one
 * craft per visit whose inputs it holds, see {@link ae2.crafting.execution.CraftingCpuLogic}. Like
 * {@link ae2.crafting.execution.CraftingCpuHelper#extractPatternInputs}, an input takes its possible stacks, and the keys
 * of their fuzzy groups the input accepts, in order until it has enough.
 */
final class CraftingCpuReplay {
    private static final int MAX_PASSES = 1_000_000;
    private static final int WINDOW_SIZE = 64;
    private static final int MAX_SHORTAGE_ATTEMPTS = 1024;

    private final World level;
    private final CraftingCalculation calculation;
    private final KeyCounter extra;
    private final AEKey2LongMap inventory = new AEKey2LongMap.CheckedOpenHashMap();
    // Capture the CPU map's final order once. Repeated passes only need the remaining tasks in that order.
    private final ObjectArrayList<Task> tasks;
    // Task storage only shrinks after construction, so its backing array remains stable.
    private final Object[] taskElements;
    private final Task[] indexedTasks;
    private final Reference2IntOpenHashMap<IPatternDetails> patternIds = new Reference2IntOpenHashMap<>();
    private final WindowGroup[] windowTaskGroups;
    private final WindowCounts.Builder countScratch;
    private final Reference2ObjectOpenHashMap<IPatternDetails.IInput, ObjectArrayList<GenericStack>> candidates =
        new Reference2ObjectOpenHashMap<>();
    private final CraftingSeedReservations seeds;
    private final Map<IPatternDetails, KeyCounter> remainderAllocations = new Object2ObjectOpenHashMap<>();
    // Every key the replay can hold, by fuzzy group, and the candidates of each input among them
    private final Object2ObjectOpenHashMap<Object, ObjectArrayList<AEKey>> keysByGroup = new Object2ObjectOpenHashMap<>();
    private int indexedKeys;
    private AEKey2LongMap gridCapacity;
    private AEKey2LongMap gridMinimum;
    private final KeyCounter required = KeyCounter.checked();
    private final KeyCounter passRequired = KeyCounter.checked();
    private final List<CraftingDispatchOrder.Batch> dispatchOrder = new ObjectArrayList<>();
    private final ObjectArrayList<ReplayPass> recentPasses = new ObjectArrayList<>();
    private int activeWindowTasks;
    private final ObjectArrayList<CraftingDispatchOrder.Step> groupSteps = new ObjectArrayList<>();
    private int nextPassId;
    private final CraftingFlow.Index flowIndex = new CraftingFlow.Index();
    private final CraftingFlow.Builder flowScratch = new CraftingFlow.Builder(flowIndex);
    private final Map<IPatternDetails, Task> allTasks;
    private AEKey2LongMap passDelta;
    private CraftingReplayWindow gridPass;
    private CraftingReplayWindow gridPeriod;
    private int periodLength, checkpoint = 1;
    private long skippedPasses;
    // A Taken value is consumed before the next takeOnce call. Reuse its maps across replay passes.
    private AEKey2LongMap takenKeys;
    private AEKey2LongMap takenContainers;
    private Taken taken;
    private AEKey2LongMap passReserve;
    private AEKey2LongMap batchDelta;
    private Object2ObjectOpenHashMap<IPatternDetails, KeyCounter> inputAllocations;
    private Object2ObjectOpenHashMap<IPatternDetails, CraftingGridPlan> gridPlans;
    private boolean independentCycleBatches;
    private AEKey2LongMap initialInventory;
    private boolean passLimitReached;
    private int maximumPasses = MAX_PASSES;
    private boolean staticComponent;
    private ObjectArrayList<CraftingDispatchOrder.Step> passOrder;
    private boolean recordDispatchOrder;
    private boolean completed;
    private boolean conservative;
    private boolean exactCertificate = true;
    private Object2ObjectMap<ObjectOpenHashSet<IPatternDetails>, WindowGroup> windowComponents = new Object2ObjectOpenHashMap<>();

    private CraftingCpuReplay(CraftingCalculation calculation, ICraftingPlan plan, KeyCounter extra) {
        this.calculation = calculation;
        this.extra = extra;
        this.level = calculation.getLevel();
        ObjLongConsumer<AEKey> addToInventory = this.inventory::addTo;
        plan.usedItems().forEach(addToInventory);
        plan.emittedItems().forEach(addToInventory);
        plan.missingItems().forEach(addToInventory);
        extra.forEach(addToInventory);
        // Keep the same default capacity and insertion sequence as ExecutingCraftingJob.tasks.
        var taskMap = new Object2ObjectOpenHashMap<IPatternDetails, Task>();
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var entry = iterator.next();
            taskMap.put(entry.getKey(), new Task(entry.getKey(), entry.getLongValue()));
        }
        this.allTasks = taskMap;
        this.tasks = new ObjectArrayList<>(taskMap.values());
        this.taskElements = this.tasks.elements();
        this.indexedTasks = this.tasks.toArray(Task[]::new);
        this.patternIds.defaultReturnValue(-1);
        for (int i = 0; i < this.indexedTasks.length; i++) this.patternIds.put(this.indexedTasks[i].pattern, i);
        this.windowTaskGroups = new WindowGroup[this.indexedTasks.length];
        this.countScratch = new WindowCounts.Builder(this.indexedTasks.length);
        this.seeds = new CraftingSeedReservations(taskMap.keySet(), pattern -> taskMap.get(pattern).remaining);
        // Only supplied keys and task outputs can enter a remainder-free replay. Merely declaring an
        // alternative does not supply it. Actual containers join this index in applyContainer.
        this.inventory.forEachEntry((key, amount) -> index(key));
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            for (int outputIndex = 0, outputIndexLimit = task.outputCount; outputIndex < outputIndexLimit; outputIndex++) {
                var output = ((GenericStack) task.outputs[outputIndex]);
                index(output.what());
            }
        }
        this.recordDispatchOrder = needsDispatchOrder(plan.finalOutput().what());
    }

    /**
     * @return whether the CPU runs every craft of the plan and ends up with the requested output
     */
    static boolean runs(ICraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        calculation.handlePausing();
        var deficits = materialDeficits(plan);
        if (deficits != null && !deficits.isEmpty()) return false;
        var order = CraftingDispatchOrder.forPlan(plan);
        if (!order.isEmpty()) return CraftingOrderReplay.requiredStock(plan, order, calculation) != null;
        var cache = calculation.executionCache();
        if (cache != null && plan instanceof CraftingPlan concrete && cache.apply(concrete, calculation)) return true;
        var replay = new CraftingCpuReplay(calculation, plan, KeyCounter.checked());
        if (replay.orderFree()) {
            return replay.balances(plan);
        }
        replay = replay.execute(plan, false);
        boolean runs = replay.completed && replay.coversOutput(plan);
        if (runs) {
            replay.recordAllocations(plan);
            if (cache != null && plan instanceof CraftingPlan concrete) cache.remember(concrete, calculation);
        }
        return runs;
    }

    /** Stock that can be lent to an entire batch without reducing its net production. */
    static KeyCounter returnedStock(CraftingPlan plan, CraftingCalculation calculation, KeyCounter candidates)
        throws InterruptedException {
        var returned = KeyCounter.checked();
        if (!plan.dispatchOrder().isEmpty()) {
            var analysis = CraftingOrderReplay.analyze(plan, plan.dispatchOrder(), calculation);
            if (analysis == null) return returned;
            candidates.forEach((key, amount) -> {
                var remaining = analysis.delta().getOrDefault(key, BigInteger.ZERO)
                    .add(BigInteger.valueOf(plan.missingItems().get(key)))
                    .add(BigInteger.valueOf(plan.emittedItems().get(key)));
                if (remaining.signum() > 0) returned.add(key, remaining.min(BigInteger.valueOf(amount)).longValueExact());
            });
        } else {
            var replay = new CraftingCpuReplay(calculation, plan, KeyCounter.checked()).execute(plan, false);
            if (!replay.completed || !replay.coversOutput(plan)) return returned;
            candidates.forEach((key, amount) -> {
                long remaining = Math.min(amount, replay.inventory.getLong(key));
                if (remaining > 0) returned.add(key, remaining);
            });
            if (!returned.isEmpty()) replay.recordAllocations(plan);
        }
        return returned;
    }

    /**
     * Initial stock actually needed by the interleaved schedule, or null if the plan does not run.
     */
    static @Nullable KeyCounter requiredStock(ICraftingPlan plan, CraftingCalculation calculation)
        throws InterruptedException {
        calculation.handlePausing();
        var order = CraftingDispatchOrder.forPlan(plan);
        if (!order.isEmpty()) return CraftingOrderReplay.requiredStock(plan, order, calculation);
        var replay = new CraftingCpuReplay(calculation, plan, KeyCounter.checked()).execute(plan, true);
        if (!replay.completed || !replay.coversOutput(plan)) return null;
        replay.recordAllocations(plan);
        return replay.required;
    }

    /**
     * Native graph balance proves material feasibility, but fixed assembler recipes still need their callbacks.
     */
    static boolean validatesNativeRecipes(ICraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        for (var pattern : plan.patternTimes().keySet()) {
            // A secondary output can close a resource cycle absent from the primary-output graph.
            if (pattern.getOutputs().size() != 1) return false;
            if (pattern instanceof IAssemblerPattern) {
                calculation.handlePausing();
                if (!calculation.hasFixedAssemblerResult(pattern)) return false;
            }
        }
        return true;
    }

    /**
     * The items the CPU would have to be given on top of the plan to run it, found by running the plan and, whenever
     * no craft can run, adding everything the stuck crafts lack. Failure to validate reports the specific reason.
     */
    static KeyCounter lacking(ICraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        var extra = KeyCounter.checked();
        var deficits = materialDeficits(plan);
        if (deficits != null) extra.addAll(deficits);
        for (int attempt = 0; attempt < MAX_SHORTAGE_ATTEMPTS; attempt++) {
            calculation.handlePausing();
            var replay = new CraftingCpuReplay(calculation, plan, extra).execute(plan, false);
            if (replay.completed) {
                var output = plan.finalOutput();
                long shortOfOutput = output.amount() - replay.inventory.getLong(output.what());
                if (shortOfOutput <= 0) {
                    replay.recordAllocations(plan);
                    return extra;
                }
                // Crafts may take some of the output given to them as well, so check again
                extra.add(output.what(), shortOfOutput);
                continue;
            }
            if (replay.passLimitReached) {
                throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingReplayLimit,
                    plan.finalOutput().what().getDisplayName().createCopy(), Long.toString(plan.finalOutput().amount()),
                    Integer.toString(MAX_PASSES));
            }
            var shortages = replay.shortages(plan.finalOutput());
            if (shortages.isEmpty()) {
                var pending = CollectionLoops.findFirst(replay.tasks, task -> task.remaining > 0).orElseThrow();
                throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingRecipeStalled,
                    plan.finalOutput().what().getDisplayName().createCopy(), Long.toString(plan.finalOutput().amount()),
                    pending.pattern.getPrimaryOutput().what().getDisplayName().createCopy(), Long.toString(pending.remaining));
            }
            extra.addAll(shortages);
        }
        throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingShortageResolutionLimit,
            plan.finalOutput().what().getDisplayName().createCopy(), Long.toString(plan.finalOutput().amount()),
            Integer.toString(MAX_SHORTAGE_ATTEMPTS));
    }

    static @Nullable KeyCounter materialDeficits(ICraftingPlan plan) {
        return materialDeficits(plan, plan.missingItems());
    }

    /** Optimistic balance for a fixed task list, allowing at most the indicated missing supplies. */
    static @Nullable KeyCounter materialDeficits(ICraftingPlan plan, KeyCounter missing) {
        var balance = new MaterialBalance(plan.patternTimes().size() + plan.usedItems().size());
        plan.usedItems().forEach(balance::supply);
        missing.forEach(balance::supply);
        plan.emittedItems().forEach(balance::supply);
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var entry = iterator.next();
            var pattern = entry.getKey();
            if (pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)) return null;
            long times = entry.getLongValue();
            for (var input : pattern.getInputs()) {
                var options = input.possibleInputs();
                long multiplier = input.getMultiplier();
                if (options.length != 1) {
                    // Ignore its consumption for this optimistic bound. Fixed siblings still expose
                    // unavoidable deficits even when another slot accepts substitutes.
                    var possibleReturns = new ObjectOpenHashSet<AEKey>();
                    for (var option : options) {
                        var returned = input.getRemainingKey(option.what());
                        if (returned != null && possibleReturns.add(returned)) balance.add(returned, 1, multiplier, times);
                    }
                    continue;
                }
                var first = options[0];
                balance.add(first.what(), first.amount(), multiplier, -times);
                var remaining = input.getRemainingKey(first.what());
                if (remaining != null) balance.add(remaining, 1, multiplier, times);
            }
            CollectionLoops.forEach(pattern.getOutputs(), output -> balance.add(output.what(), output.amount(), 1, times));
        }
        balance.add(plan.finalOutput().what(), plan.finalOutput().amount(), 1, -1);
        return balance.deficits();
    }

    /** Intermediate products and sums may exceed long even when the final balance fits. */
    private static final class MaterialBalance {
        private final AEKey2LongMap balance;
        private Object2ObjectOpenHashMap<AEKey, BigInteger> overflow;

        MaterialBalance(int expected) {
            balance = new AEKey2LongMap.CheckedOpenHashMap(expected);
        }

        void supply(AEKey key, long amount) {
            add(key, amount, 1, 1);
        }

        void add(AEKey key, long amount, long multiplier, long times) {
            try {
                balance.addTo(key, Math.multiplyExact(Math.multiplyExact(amount, multiplier), times));
            } catch (ArithmeticException tooLarge) {
                // Checked addTo leaves the old sum intact. Accumulate only the term that did not fit.
                if (overflow == null) overflow = new Object2ObjectOpenHashMap<>();
                var term = BigInteger.valueOf(amount).multiply(BigInteger.valueOf(multiplier)).multiply(BigInteger.valueOf(times));
                overflow.merge(key, term, BigInteger::add);
            }
        }

        KeyCounter deficits() {
            var result = KeyCounter.checked();
            if (overflow != null) {
                for (var it = Object2ObjectMaps.fastIterator(overflow); it.hasNext(); ) {
                    var entry = it.next();
                    var key = entry.getKey();
                    var net = entry.getValue().add(BigInteger.valueOf(balance.removeLong(key)));
                    if (net.signum() < 0) {
                        if (net.negate().bitLength() > 63) throw new AmountOverflowException(key, net.negate());
                        result.add(key, net.negate().longValue());
                    }
                }
            }
            balance.forEachEntry((key, net) -> {
                if (net < 0) result.add(key, KeyAmounts.subtract(key, 0, net));
            });
            return result;
        }
    }

    private static void addEncodedInputs(Task task, KeyCounter consumed, long crafts) {
        if (crafts <= 0) return;
        for (var input : task.inputs) {
            var possible = input.possibleInputs();
            if (possible.length == 0) continue;
            consumed.add(possible[0].what(), KeyAmounts.multiply(possible[0].what(), crafts,
                KeyAmounts.multiply(possible[0].what(), input.getMultiplier(), possible[0].amount())));
        }
    }

    /*
     * Each pass visits every task once and pushes one craft of it if its inputs are there. A pass the CPU just ran the
     * same way twice runs the same way again as long as what it takes stays there and no idle task gets what it waits
     * for, so it is repeated at once that often: a catalyst or container passed between crafts costs a few passes, not
     * one per craft.
     */
    private CraftingCpuReplay execute(ICraftingPlan plan, boolean required) throws InterruptedException {
        var replay = this;
        if (!required && plan instanceof CraftingPlan concrete && staticProcessingPlan(plan)) {
            try {
                if (runComponents(concrete)) {
                    this.completed = true;
                    return this;
                }
            } catch (ArithmeticException unsuitableComponentOrder) {
                // Retry using the general replay when the component shortcut overflows.
            }
            replay = new CraftingCpuReplay(calculation, plan, extra);
        }
        replay.recordDispatchOrder = CollectionLoops.noneMatch(plan.patternTimes().keySet(), pattern -> pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern));
        replay.completed = replay.run(required);
        if (!replay.exactCertificate && replay.recordDispatchOrder) {
            var fair = new CraftingCpuReplay(calculation, plan, extra);
            fair.conservative = true;
            fair.recordDispatchOrder = false;
            fair.completed = fair.run(required);
            return fair;
        }
        return replay;
    }

    private static boolean staticProcessingPlan(ICraftingPlan plan) {
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var pattern = iterator.next().getKey();
            if (!pattern.supportsStaticExecution() || pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern))
                return false;
            for (var input : pattern.getInputs()) {
                var options = input.possibleInputs();
                if (options.length != 1 || options[0].amount() <= 0 || input.getMultiplier() <= 0
                    || input.getRemainingKey(options[0].what()) != null) return false;
            }
            if (CollectionLoops.anyMatch(pattern.getOutputs(), output -> output.amount() <= 0)) return false;
        }
        return true;
    }

    private static boolean conflicts(IPatternDetails pattern, ObjectOpenHashSet<AEKey> inputs, ObjectOpenHashSet<AEKey> outputs) {
        for (var input : pattern.getInputs()) if (outputs.contains(input.possibleInputs()[0].what())) return true;
        return CollectionLoops.anyMatch(pattern.getOutputs(), output -> inputs.contains(output.what()));
    }

    private CraftingFlow flow(IPatternDetails pattern) {
        return flow(this.allTasks.get(pattern));
    }

    private CraftingFlow flow(Task task) {
        if (task.flow != null) return task.flow;
        var p = task.pattern;
        var structure = this.calculation.patternStructure(p);
        if (structure != null) return task.flow = CraftingFlow.of(this.flowIndex, structure.delta, structure.inputs);
        var delta = new AEKey2LongMap.CheckedOpenHashMap();
        var peak = KeyCounter.checked();
        for (var input : p.getInputs()) {
            var first = input.possibleInputs()[0];
            long amount = KeyAmounts.multiply(first.what(), first.amount(), input.getMultiplier());
            peak.add(first.what(), amount);
            delta.addTo(first.what(), -amount);
            var returned = input.getRemainingKey(first.what());
            if (returned != null) delta.addTo(returned, input.getMultiplier());
        }
        CollectionLoops.forEach(p.getOutputs(), output -> delta.addTo(output.what(), output.amount()));
        return task.flow = CraftingFlow.of(this.flowIndex, delta, peak);
    }

    /**
     * A window of length 2^level is identified by its last pass and the exact task group.
     * The group owns the cache, so changing membership can never reuse a stale proof.
     */
    private WindowSummary summarizeWindow(int end, int level, WindowGroup group) {
        var pass = recentPasses.get(end);
        int slot = group.slot(pass.id, level);
        if (group.ends[slot] == pass) return group.cache[slot];
        WindowSummary summary;
        if (level == 0) {
            summary = summarizePass(pass, group);
        } else {
            var left = summarizeWindow(end - (1 << (level - 1)), level - 1, group);
            var right = summarizeWindow(end, level - 1, group);
            var previous = group.last[level];
            if (left == WindowSummary.EMPTY) summary = right;
            else if (right == WindowSummary.EMPTY) summary = left;
            else if (previous != null && previous.left == left && previous.right == right) summary = previous;
            else {
                CraftingFlow combined = null;
                if (left.flow != null && right.flow != null) {
                    try {
                        combined = CraftingFlow.append(flowIndex, left.flow, right.flow, 1);
                    } catch (AmountOverflowException unusableUnfilteredWindow) {
                        // A filtered sequence may still fit. Keep its steps for the exact retry.
                    }
                }
                summary = new WindowSummary(WindowCounts.merge(left.counts, right.counts), combined, left, right, null);
            }
        }
        group.ends[slot] = pass;
        group.cache[slot] = summary;
        if (summary != WindowSummary.EMPTY) group.last[level] = summary;
        return summary;
    }

    private WindowSummary summarizePass(ReplayPass pass, WindowGroup group) {
        groupSteps.clear();
        Object[] passElements = pass.steps.elements();
        for (int i = 0; i < pass.patterns.length; i++) {
            if (windowTaskGroups[pass.patterns[i]] == group) groupSteps.add((CraftingDispatchOrder.Step) passElements[i]);
        }
        int size = groupSteps.size();
        if (size == 0) return WindowSummary.EMPTY;
        var previous = group.last[0];
        Object[] elements = groupSteps.elements();
        // Task.step interns each (task, count). Identity checks include both count and order.
        if (previous != null && previous.steps.size() == size) {
            Object[] prior = previous.steps.elements();
            int i = 0;
            while (i < size && prior[i] == elements[i]) i++;
            if (i == size) return previous;
        }
        countScratch.clear();
        flowScratch.clear();
        boolean valid = true;
        for (int i = 0; i < size; i++) {
            var step = (CraftingDispatchOrder.Step) elements[i];
            int id = patternIds.getInt(step.pattern());
            countScratch.add(id, step.crafts());
            if (valid) {
                try {
                    flowScratch.append(flow(indexedTasks[id]), step.crafts());
                } catch (AmountOverflowException unusableUnfilteredWindow) {
                    valid = false;
                }
            }
        }
        var steps = size == pass.patterns.length ? pass.steps : new ObjectArrayList<>(groupSteps);
        return new WindowSummary(countScratch.freeze(), valid ? flowScratch.freeze() : null, null, null, steps);
    }

    /**
     * Repeat a feasible exact sequence; finished transient tasks must not disable unrelated cycles.
     */
    private void repeatWindow(long @Nullable [] indexedInventory) {
        Object[] passElements = recentPasses.elements();
        int passCount = recentPasses.size();
        countScratch.clear();
        boolean changed = false;
        for (int i = 0; i < passCount; i++) {
            for (int id : ((ReplayPass) passElements[i]).patterns) {
                if (indexedTasks[id].remaining > 0) {
                    countScratch.touch(id);
                    changed |= windowTaskGroups[id] == null;
                }
            }
        }
        // A newly active id or a smaller set invalidates the partition. Preserve first occurrence
        // order separately because it can change even when all group memberships stay the same.
        int[] activeIds = countScratch.touched;
        int activeCount = countScratch.size;
        if (changed || activeCount != activeWindowTasks) {
            activeWindowTasks = activeCount;
            Arrays.fill(windowTaskGroups, null);
            var active = new ObjectArrayList<IPatternDetails>(activeCount);
            for (int i = 0; i < activeCount; i++) active.add(indexedTasks[activeIds[i]].pattern);
            var windowSeeds = new CraftingSeedReservations(active, pattern -> allTasks.get(pattern).remaining);
            var members = new Object2ObjectOpenHashMap<Object, ObjectOpenHashSet<IPatternDetails>>();
            Object[] elements = active.elements();
            for (int i = 0; i < activeCount; i++) {
                var pattern = (IPatternDetails) elements[i];
                Object group = windowSeeds.isCyclicPattern(pattern) ? Integer.valueOf(windowSeeds.componentId(pattern)) : pattern;
                members.computeIfAbsent(group, ignored -> new ObjectOpenHashSet<>()).add(pattern);
            }
            var nextComponents = new Object2ObjectOpenHashMap<ObjectOpenHashSet<IPatternDetails>, WindowGroup>();
            for (var iterator = Object2ObjectMaps.fastIterator(members); iterator.hasNext(); ) {
                var groupMembers = iterator.next().getValue();
                var group = this.windowComponents.get(groupMembers);
                if (group == null) group = new WindowGroup();
                nextComponents.put(groupMembers, group);
                for (var pattern : groupMembers) {
                    this.windowTaskGroups[this.patternIds.getInt(pattern)] = group;
                }
            }
            this.windowComponents = nextComponents;
        }
        // SCC membership changes only with the active set. A shifted history can change first
        // appearances without changing that set; keep the summaries and reproduce the original
        // component visitation order separately.
        var orderedGroups = new Object2ObjectOpenHashMap<IPatternDetails, WindowGroup>();
        for (int i = 0; i < activeCount; i++) {
            int id = activeIds[i];
            orderedGroups.put(indexedTasks[id].pattern, windowTaskGroups[id]);
        }
        var components = new ObjectLinkedOpenHashSet<WindowGroup>();
        for (var iterator = Object2ObjectMaps.fastIterator(orderedGroups); iterator.hasNext(); )
            components.add(iterator.next().getValue());
        for (var component : components) {
            windowLength:
            for (int length = Integer.highestOneBit(passCount); length > 0; length /= 2) {
                var summary = summarizeWindow(passCount - 1, Integer.numberOfTrailingZeros(length), component);
                WindowCounts counts = summary.counts;
                boolean filtered = false;
                for (int i = 0; i < counts.ids.length; i++) {
                    if (this.indexedTasks[counts.ids[i]].remaining < counts.amounts[i]) {
                        filtered = true;
                        break;
                    }
                }
                if (filtered) {
                    this.countScratch.clear();
                    for (int i = 0; i < counts.ids.length; i++)
                        if (this.indexedTasks[counts.ids[i]].remaining >= counts.amounts[i])
                            this.countScratch.add(counts.ids[i], counts.amounts[i]);
                    counts = this.countScratch.freeze();
                }
                if (counts.ids.length == 0) continue;
                var combined = summary.flow;
                ObjectArrayList<CraftingDispatchOrder.Step> steps = null;
                if (filtered || combined == null) {
                    this.flowScratch.clear();
                    steps = new ObjectArrayList<>();
                    for (int i = passCount - length; i < passCount; i++) {
                        var pass = (ReplayPass) passElements[i];
                        Object[] stepElements = pass.steps.elements();
                        for (int stepIndex = 0, stepCount = pass.steps.size(); stepIndex < stepCount; stepIndex++) {
                            var step = (CraftingDispatchOrder.Step) stepElements[stepIndex];
                            int id = pass.patterns[stepIndex];
                            if (!counts.contains(id)) continue;
                            try {
                                this.flowScratch.append(flow(this.indexedTasks[id]), step.crafts());
                            } catch (AmountOverflowException unusableFilteredWindow) {
                                continue windowLength;
                            }
                            steps.add(step);
                        }
                    }
                    combined = this.flowScratch.freeze();
                }
                var delta = combined.delta;
                var peak = combined.peak;
                Object[] materials = this.flowIndex.keys.elements();
                long repeats = Long.MAX_VALUE;
                for (int i = 0; i < counts.ids.length; i++)
                    repeats = Math.min(repeats, this.indexedTasks[counts.ids[i]].remaining / counts.amounts[i]);
                for (int i = 0; i < combined.keys.length; i++) {
                    var key = (AEKey) materials[combined.keys[i]];
                    long held = indexedInventory == null ? this.inventory.getLong(key) : indexedInventory[combined.keys[i]];
                    if (held < peak[i]) {
                        repeats = 0;
                        break;
                    }
                    long change = delta[i];
                    long room = Long.MAX_VALUE - held;
                    if (combined.rise[i] > room) {
                        repeats = 0;
                        break;
                    }
                    if (change > 0) repeats = Math.min(repeats, (room - combined.rise[i]) / change + 1);
                    if (change < 0) {
                        long guarded = seeds.reservedOutside(this.patternIds, counts.ids, key);
                        repeats = Math.min(repeats, Math.max(0, held - peak[i] - guarded) / -change + 1);
                    }
                }
                if (repeats <= 1 || repeats == Long.MAX_VALUE) continue;
                if (this.recordDispatchOrder) {
                    if (steps == null) {
                        steps = new ObjectArrayList<>();
                        summary.appendSteps(steps);
                    }
                    addDispatchBatch(new CraftingDispatchOrder.Batch(steps, repeats, true));
                }
                if (this.initialInventory != null) for (int i = 0; i < combined.keys.length; i++) {
                    if (peak[i] <= 0) continue;
                    var key = (AEKey) materials[combined.keys[i]];
                    long loss = delta[i] < 0 ? KeyAmounts.subtract(key, 0, delta[i]) : 0;
                    require(key, KeyAmounts.add(key, peak[i], KeyAmounts.multiply(key, loss, repeats - 1)));
                }
                for (int i = 0; i < counts.ids.length; i++) {
                    var task = this.indexedTasks[counts.ids[i]];
                    long crafts = Math.multiplyExact(counts.amounts[i], repeats);
                    task.remaining -= crafts;
                    repeatRemainders(task, crafts);
                    if (task.consumed != null) addEncodedInputs(task, task.consumed, crafts);
                }
                for (int i = 0; i < combined.keys.length; i++) {
                    int id = combined.keys[i];
                    var key = (AEKey) materials[id];
                    long change = KeyAmounts.multiply(key, delta[i], repeats);
                    if (indexedInventory == null) this.inventory.addTo(key, change);
                    else indexedInventory[id] = KeyAmounts.add(key, indexedInventory[id], change);
                }
                break;
            }
        }
    }

    private void addDispatchBatch(CraftingDispatchOrder.Batch batch) {
        if (!this.dispatchOrder.isEmpty()) {
            var last = this.dispatchOrder.getLast();
            if (last.ordered() == batch.ordered() && last.steps().equals(batch.steps())) {
                this.dispatchOrder.set(this.dispatchOrder.size() - 1,
                    new CraftingDispatchOrder.Batch(last.steps(), Math.addExact(last.repetitions(), batch.repetitions()), last.ordered()));
                return;
            }
        }
        this.dispatchOrder.add(batch);
    }

    private long reserved(Task task, AEKey key) {
        return this.recordDispatchOrder ? this.seeds.reservedForPlanning(task.pattern, key)
            : this.seeds.reserved(task.pattern, key);
    }

    private boolean needsDispatchOrder(AEKey finalOutput) {
        if (!this.seeds.hasMultiPatternCycles()) return false;
        for (int i = 0, taskCount = this.tasks.size(); i < taskCount; i++) {
            var task = (Task) this.taskElements[i];
            if (task.pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(task.pattern)) return false;
            var consumed = BigInteger.ZERO;
            var produced = BigInteger.ZERO;
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length != 1 || candidates(input).size() != 1
                    || input.getRemainingKey(possible[0].what()) != null || possible[0].what().equals(finalOutput))
                    return false;
                consumed = consumed.add(BigInteger.valueOf(possible[0].amount()).multiply(BigInteger.valueOf(input.getMultiplier())));
            }
            for (int outputIndex = 0; outputIndex < task.outputCount; outputIndex++)
                produced = produced.add(BigInteger.valueOf(((GenericStack) task.outputs[outputIndex]).amount()));
            if (produced.compareTo(consumed) > 0) return false;
        }
        return true;
    }

    private boolean coversOutput(ICraftingPlan plan) {
        var output = plan.finalOutput();
        return this.inventory.getLong(output.what()) >= output.amount();
    }

    private void recordAllocations(ICraftingPlan plan) {
        if (plan instanceof CraftingPlan concrete) {
            concrete.recordDispatchOrder(this.exactCertificate ? this.dispatchOrder : List.of());
            concrete.recordInputAllocations(this.inputAllocations == null ? Map.of() : this.inputAllocations);
            concrete.recordRemainderAllocations(this.remainderAllocations);
            concrete.gridPlans = gridPlans == null ? Map.of() : gridPlans;
            if (this.initialInventory != null) concrete.recordRequiredItems(this.required);
        }
    }

    private void index(AEKey key) {
        var group = this.keysByGroup.computeIfAbsent(key.getPrimaryKey(), g -> new ObjectArrayList<>(1));
        if (!group.contains(key)) {
            group.add(key);
            indexedKeys++;
            this.candidates.clear();
        }
    }

    private boolean balances(ICraftingPlan plan) {
        // This is the terminal totals-only path; the replay is discarded after returning the result.
        var balance = this.inventory;
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            long times = task.remaining;
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length == 0) continue;
                balance.addTo(possible[0].what(), -KeyAmounts.multiply(possible[0].what(),
                    KeyAmounts.multiply(possible[0].what(), possible[0].amount(), input.getMultiplier()), times));
            }
            for (int outputIndex = 0, outputIndexLimit = task.outputCount; outputIndex < outputIndexLimit; outputIndex++) {
                var output = ((GenericStack) task.outputs[outputIndex]);
                balance.addTo(output.what(), KeyAmounts.multiply(output.what(), output.amount(), times));
            }
        }
        var values = balance.values().iterator();
        while (values.hasNext()) {
            if (values.nextLong() < 0) return false;
        }
        var output = plan.finalOutput();
        return balance.getLong(output.what()) >= output.amount();
    }

    /*
     * Without a cycle among the crafts, inputs with a choice of stacks, or containers, no craft can keep another from
     * ever running: every key is made by crafts that do not wait for its consumers, and what one consumer takes is not
     * what another needs instead. Whether the plan runs then only depends on its totals.
     */
    private boolean orderFree() {
        if (this.seeds.hasCycles()) return false;
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            var pattern = task.pattern;
            if (pattern.getClass() == AECraftingPattern.class) {
                if (!usesEncodedGrid(task, (AECraftingPattern) pattern)) return false;
                continue;
            }
            if (pattern instanceof IAssemblerPattern assembler
                && (assembler.canSubstitute() || assembler.canSubstituteFluids())) return false;
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length > 1 || candidates(input).size() > 1) return false;
                if (possible.length == 1 && input.getRemainingKey(possible[0].what()) != null) return false;
            }
        }
        // Fixed encoded inputs do not guarantee that the recipe still matches or has no recipe-specific
        // remainders. Only run the callbacks once the structural checks allow the totals-only path.
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            if (task.pattern instanceof IAssemblerPattern assembler) {
                var returned = this.calculation.assemblerSimulation(assembler).defaultRemainders();
                if (returned == null || !returned.isEmpty()) return false;
            }
        }
        return true;
    }

    // Amounts change on every push. The set of possible choices only changes when a new key enters
    // the replay (e.g. the first damaged tool). Never apply this proof to a third-party grid adapter.
    private boolean usesEncodedGrid(Task task, IAssemblerPattern pattern) {
        boolean nativeGrid = pattern.getClass() == AECraftingPattern.class;
        if (nativeGrid && !pattern.canSubstitute()) return true;
        if (task.checkedKeys == indexedKeys) return task.gridStock == null;
        task.checkedKeys = indexedKeys;
        if (task.assemblerSimulation == null) task.assemblerSimulation = calculation.assemblerSimulation(pattern);
        if (gridCapacity == null) {
            gridCapacity = new AEKey2LongMap.SaturatingOpenHashMap(task.inputs.length);
            gridMinimum = new AEKey2LongMap.SaturatingOpenHashMap(task.inputs.length);
        } else {
            gridCapacity.clear();
            gridMinimum.clear();
        }
        boolean fixed = nativeGrid;
        for (var input : task.inputs) {
            var choices = input.possibleInputs();
            AEKey only = null;
            boolean multiple = false;
            long minimum = Long.MAX_VALUE;
            for (int c = 0; c < choices.length; c++) {
                var choice = choices[c];
                if (c > 0 && choice.equals(choices[0])) continue;
                var group = this.keysByGroup.get(choice.what().getPrimaryKey());
                if (group == null) continue;
                long amount = LongMath.saturatedMultiply(choice.amount(), input.getMultiplier());
                Object[] keys = group.elements();
                for (int i = 0, size = group.size(); i < size; i++) {
                    var key = (AEKey) keys[i];
                    if (!task.assemblerSimulation.mayAccept(input, key)) continue;
                    fixed &= choice.amount() == choices[0].amount() && key.equals(choices[0].what());
                    gridCapacity.addTo(key, amount);
                    if (only == null) only = key;
                    else if (!only.equals(key)) multiple = true;
                    minimum = Math.min(minimum, amount);
                }
            }
            if (only != null && !multiple && minimum > 0) gridMinimum.addTo(only, minimum);
        }
        task.gridStock = fixed ? null : new GridStock(gridCapacity, gridMinimum);
        return fixed;
    }

    /** A replay's candidate order is stable until index() sees a new key. Reuse both successful and
     * unsuccessful selections while the stock usable by one grid, after seed reservations, is unchanged. */
    private static final class GridStock {
        private final AEKey[] keys;
        private final long[] limits;
        private final long[] mandatory;
        private final long[] held;
        private boolean initialized;
        private @Nullable CraftingAssemblerSimulation.Result choice;

        GridStock(AEKey2LongMap capacity, AEKey2LongMap required) {
            int size = capacity.size();
            keys = new AEKey[size];
            limits = new long[size];
            mandatory = new long[required.size()];
            held = new long[size];
            int i = 0, optional = mandatory.length;
            for (var it = Object2LongMaps.fastIterator(capacity); it.hasNext(); ) {
                var entry = it.next();
                long minimum = required.getLong(entry.getKey());
                int position = minimum == 0 ? optional++ : i++;
                keys[position] = entry.getKey();
                limits[position] = entry.getLongValue();
                if (minimum > 0) mandatory[position] = minimum;
            }
        }

        @Nullable CraftingAssemblerSimulation.Result select(CraftingAssemblerSimulation simulation,
                                                            ICraftingInventory view, CraftingReplayWindow pass) {
            // Three equal slots need three units at the same time. An idle grid need not observe
            // any other candidate until at least this mandatory amount becomes available.
            for (int i = 0; i < mandatory.length; i++) {
                long amount = view.extract(keys[i], mandatory[i], Actionable.SIMULATE);
                if (amount < mandatory[i]) {
                    pass.shortage(keys[i], amount, mandatory[i]);
                    return null;
                }
            }
            boolean changed = !initialized;
            for (int i = 0; i < keys.length; i++) {
                long available = view.extract(keys[i], Long.MAX_VALUE, Actionable.SIMULATE);
                pass.observe(keys[i], available, limits[i]);
                long amount = Math.min(available, limits[i]);
                changed |= amount != held[i];
                held[i] = amount;
            }
            if (changed) {
                choice = simulation.select(view, false);
                initialized = true;
            }
            return choice;
        }
    }

    /**
     * Transactional trial: failure discards this replay, without inventing supplies or changing recipe counts.
     */
    private boolean runComponents(CraftingPlan plan) throws InterruptedException {
        for (int i = 0, size = this.tasks.size(); i < size; i++) {
            var task = (Task) this.taskElements[i];
            for (var input : task.inputs) if (candidates(input).size() != 1) return false;
        }
        this.recordDispatchOrder = true;
        var groups = this.seeds.producerOrder();
        Object[] groupElements = groups.elements();
        var parallel = new ObjectArrayList<CraftingDispatchOrder.Step>();
        var parallelInputs = new ObjectOpenHashSet<AEKey>();
        var parallelOutputs = new ObjectOpenHashSet<AEKey>();
        for (int g = 0, size = groups.size(); g < size; g++) {
            calculation.handlePausing();
            @SuppressWarnings("unchecked") var group = (ObjectArrayList<IPatternDetails>) groupElements[g];
            int groupSize = group.size();
            Object[] patterns = group.elements();
            if (groupSize == 1) {
                var task = this.allTasks.get((IPatternDetails) patterns[0]);
                long crafts = task.remaining;
                if (crafts <= 0) continue;
                var unit = flow(task.pattern);
                var complete = CraftingFlow.append(this.flowIndex, CraftingFlow.EMPTY, unit, crafts);
                Object[] materials = this.flowIndex.keys.elements();
                boolean cyclic = this.seeds.isCyclicPattern(task.pattern);
                if (!parallel.isEmpty() && (cyclic || conflicts(task.pattern, parallelInputs, parallelOutputs))) {
                    this.dispatchOrder.add(new CraftingDispatchOrder.Batch(parallel, 1, false));
                    parallel.clear();
                    parallelInputs.clear();
                    parallelOutputs.clear();
                }
                for (int k = 0; k < complete.keys.length; k++) {
                    var key = (AEKey) materials[complete.keys[k]];
                    long held = this.inventory.getLong(key);
                    if (held < complete.peak[k] || complete.rise[k] > Long.MAX_VALUE - held) return false;
                }
                for (int k = 0; k < complete.keys.length; k++)
                    this.inventory.addTo((AEKey) materials[complete.keys[k]], complete.delta[k]);
                var step = new CraftingDispatchOrder.Step(task.pattern, crafts);
                if (cyclic) this.dispatchOrder.add(new CraftingDispatchOrder.Batch(List.of(step), 1, true));
                else {
                    parallel.add(step);
                    for (var input : task.inputs) parallelInputs.add(input.possibleInputs()[0].what());
                    CollectionLoops.forEach(task.pattern.getOutputs(), output -> parallelOutputs.add(output.what()));
                }
                task.remaining = 0;
            } else {
                if (!parallel.isEmpty()) {
                    this.dispatchOrder.add(new CraftingDispatchOrder.Batch(parallel, 1, false));
                    parallel.clear();
                    parallelInputs.clear();
                    parallelOutputs.clear();
                }
                var supplied = KeyCounter.checked();
                this.inventory.forEachEntry(supplied::add);
                var counts = new Object2LongOpenHashMap<IPatternDetails>();
                for (int i = 0; i < groupSize; i++) {
                    var pattern = (IPatternDetails) patterns[i];
                    counts.put(pattern, this.allTasks.get(pattern).remaining);
                }
                var subPlan = new CraftingPlan(new GenericStack(plan.finalOutput().what(), 0), 0, false, false,
                    supplied, KeyCounter.checked(), KeyCounter.checked(), 0, counts, null, List.of(), null,
                    new CraftingAttemptMetrics(), calculation);
                var replay = new CraftingCpuReplay(calculation, subPlan, KeyCounter.checked());
                replay.recordDispatchOrder = true;
                replay.maximumPasses = 16_384;
                replay.staticComponent = true;
                if (!replay.run(false) || !replay.exactCertificate) return false;
                this.inventory.clear();
                this.inventory.putAll(replay.inventory);
                this.dispatchOrder.addAll(replay.dispatchOrder);
                for (int i = 0; i < groupSize; i++) this.allTasks.get((IPatternDetails) patterns[i]).remaining = 0;
            }
        }
        if (!parallel.isEmpty()) this.dispatchOrder.add(new CraftingDispatchOrder.Batch(parallel, 1, false));
        return true;
    }

    /**
     * Exact fixed-input SCC replay. Hot visits use material ids, while the established window proof is reused.
     */
    private boolean runStaticComponent() throws InterruptedException {
        int component = -1;
        for (var task : this.indexedTasks) {
            int id = this.seeds.componentId(task.pattern);
            if (id < 0 || component >= 0 && id != component) return false;
            component = id;
            flow(task);
        }
        int materialCount = this.flowIndex.keys.size();
        Object[] materials = this.flowIndex.keys.elements();
        long[] held = new long[materialCount];
        for (int i = 0; i < materialCount; i++) held[i] = this.inventory.getLong(materials[i]);
        var wakeups = new StaticWakeups(materialCount);
        int remainingTasks = this.indexedTasks.length;
        for (int pass = 0; pass < this.maximumPasses; pass++) {
            if (remainingTasks == 0) {
                storeStaticInventory(materials, held);
                return true;
            }
            this.passOrder = new ObjectArrayList<>();
            for (int i = wakeups.takeAfter(-1); i >= 0; i = wakeups.takeAfter(i)) {
                this.calculation.handlePausing();
                var task = this.indexedTasks[i];
                if (task.remaining == 0) continue;
                var unit = task.flow;
                boolean runnable = true, nonConsuming = true;
                for (int k = 0; k < unit.keys.length; k++) {
                    int id = unit.keys[k];
                    if (held[id] < unit.peak[k] || unit.rise[k] > Long.MAX_VALUE - held[id]) {
                        runnable = false;
                        break;
                    }
                    nonConsuming &= unit.delta[k] >= 0;
                }
                if (!runnable) continue;
                long crafts = nonConsuming ? task.remaining : 1;
                if (crafts > 1) for (int k = 0; k < unit.keys.length; k++) {
                    if (unit.delta[k] <= 0) continue;
                    long room = Long.MAX_VALUE - held[unit.keys[k]] - unit.rise[k];
                    crafts = Math.min(crafts, room / unit.delta[k] + 1);
                }
                for (int k = 0; k < unit.keys.length; k++) {
                    var key = (AEKey) materials[unit.keys[k]];
                    held[unit.keys[k]] = KeyAmounts.add(key, held[unit.keys[k]], KeyAmounts.multiply(key, unit.delta[k], crafts));
                    if (unit.delta[k] != 0) wakeups.changed(unit.keys[k], i);
                }
                task.remaining -= crafts;
                if (task.remaining == 0) remainingTasks--;
                else wakeups.next(i);
                this.passOrder.add(task.step(crafts));
            }
            if (this.passOrder.isEmpty()) return false;
            addDispatchBatch(new CraftingDispatchOrder.Batch(this.passOrder, 1, true));
            this.recentPasses.add(new ReplayPass(nextPassId++, this.passOrder, this.patternIds));
            if (this.recentPasses.size() > WINDOW_SIZE) this.recentPasses.removeFirst();
            if ((pass & 7) == 7) {
                repeatWindow(held);
                // Re-anchor eligibility once after the compound event, retaining the numeric inventory.
                remainingTasks = wakeups.reset();
            } else {
                wakeups.advance();
            }
        }
        return false;
    }

    private void storeStaticInventory(Object[] materials, long[] held) {
        for (int i = 0; i < held.length; i++) this.inventory.put((AEKey) materials[i], held[i]);
    }

    private boolean run(boolean recordRequiredStock) throws InterruptedException {
        if (this.staticComponent && !recordRequiredStock) return runStaticComponent();
        boolean hasAssembler = CollectionLoops.anyMatch(this.tasks, task -> task.pattern instanceof IAssemblerPattern);
        if (recordRequiredStock || hasAssembler) {
            this.initialInventory = new AEKey2LongMap.CheckedOpenHashMap(this.inventory);
        }
        this.takenKeys = new AEKey2LongMap.CheckedOpenHashMap(4);
        this.takenContainers = new AEKey2LongMap.CheckedOpenHashMap(1);
        this.taken = new Taken(this.takenKeys, this.takenContainers);
        if (hasAssembler) return runGrids();

        this.independentCycleBatches = !this.conservative;
        this.passDelta = new AEKey2LongMap.CheckedOpenHashMap(this.tasks.size());
        this.passReserve = new AEKey2LongMap.CheckedOpenHashMap();
        this.batchDelta = new AEKey2LongMap.CheckedOpenHashMap();
        var crafted = new ObjectArrayList<Task>(this.tasks.size());
        var previousCrafted = new ObjectArrayList<Task>(this.tasks.size());
        var previousDelta = new AEKey2LongMap.CheckedOpenHashMap(this.tasks.size());
        var idle = new ObjectArrayList<Task>();
        for (int pass = 0; pass < this.maximumPasses; pass++) {
            if (this.recordDispatchOrder) this.passOrder = new ObjectArrayList<>();
            crafted.clear();
            idle.clear();
            this.passDelta.clear();
            this.passReserve.clear();
            this.passRequired.clear();
            boolean exact = true;
            for (int taskIndex = 0, taskCount = this.tasks.size(); taskIndex < taskCount; taskIndex++) {
                this.calculation.handlePausing();
                var task = ((Task) this.taskElements[taskIndex]);
                if (task.remaining <= 0) continue;
                var taken = takeOnce(task);
                if (taken == null) {
                    if (task.idlePrefix == null) task.idlePrefix = new AEKey2LongMap.CheckedOpenHashMap();
                    task.idlePrefix.clear();
                    for (var input : task.inputs) {
                        var options = candidates(input);
                        Object[] optionElements = options.elements();
                        for (int optionIndex = 0, optionCount = options.size(); optionIndex < optionCount; optionIndex++) {
                            var option = (GenericStack) optionElements[optionIndex];
                            task.idlePrefix.put(option.what(), this.passDelta.getLong(option.what()));
                        }
                    }
                    idle.add(task);
                    continue;
                }
                apply(task, taken);
                this.exactCertificate &= taken.exact;
                long before = task.remaining;
                task.remaining--;
                crafted.add(task);
                exact &= taken.exact && !repeatIndependentCycle(task, taken);
                if (this.recordDispatchOrder) this.passOrder.add(task.step(before - task.remaining));
            }
            if (crafted.isEmpty()) {
                reportPasses(pass + 1);
                return idle.isEmpty();
            }
            if (this.recordDispatchOrder) addDispatchBatch(new CraftingDispatchOrder.Batch(this.passOrder, 1, true));
            if (exact && crafted.equals(previousCrafted) && this.passDelta.equals(previousDelta)) {
                repeatPass(crafted, idle);
            }
            if (this.recordDispatchOrder && this.exactCertificate) {
                var cyclicSteps = new ObjectArrayList<CraftingDispatchOrder.Step>();
                Object[] stepElements = this.passOrder.elements();
                for (int stepIndex = 0, stepCount = this.passOrder.size(); stepIndex < stepCount; stepIndex++) {
                    var step = (CraftingDispatchOrder.Step) stepElements[stepIndex];
                    if (this.seeds.isCyclicPattern(step.pattern())) cyclicSteps.add(step);
                }
                this.recentPasses.add(new ReplayPass(nextPassId++, cyclicSteps, this.patternIds));
                if (this.recentPasses.size() > WINDOW_SIZE) this.recentPasses.removeFirst();
                if ((pass & 7) == 7) repeatWindow(null);
            } else this.recentPasses.clear();
            previousCrafted.clear();
            previousCrafted.addAll(crafted);
            previousDelta.clear();
            previousDelta.putAll(this.passDelta);
            int remaining = 0;
            for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
                var task = ((Task) this.taskElements[i]);
                if (task.remaining > 0) this.tasks.set(remaining++, task);
            }
            this.tasks.size(remaining);
        }
        reportPasses(this.maximumPasses);
        this.passLimitReached = true;
        return false;
    }

    private boolean runGrids() throws InterruptedException {
        int size = tasks.size();
        gridPass = new CraftingReplayWindow(size);
        gridPeriod = new CraftingReplayWindow(size);
        for (int pass = 1; pass <= maximumPasses; pass++) {
            int keysBefore = indexedKeys;
            gridPass.clear();
            gridPass.passes = 1;
            boolean progress = false;
            int remaining = 0;
            for (int i = 0; i < size; i++) {
                calculation.handlePausing();
                var task = (Task) taskElements[i];
                if (task.remaining <= 0) continue;
                var taken = takeOnce(task);
                if (taken != null) {
                    apply(task, taken);
                    task.remaining--;
                    gridPass.crafts[i] = 1;
                    progress = true;
                }
                if (task.remaining > 0) taskElements[remaining++] = task;
            }
            if (size != remaining) tasks.size(remaining);
            if (remaining == 0 || !progress) {
                reportPasses(pass);
                return remaining == 0;
            }
            if (keysBefore != indexedKeys || remaining != size) {
                // A new candidate or a released seed can change the very next visit.
                resetPeriod();
                size = remaining;
            } else {
                advanceGrids(size);
            }
        }
        reportPasses(maximumPasses);
        passLimitReached = true;
        return false;
    }

    private void reportPasses(int passes) {
        calculation.recordPerformanceCount("replayPasses", passes);
        if (skippedPasses > 0) calculation.recordPerformanceCount("replaySkippedPasses", skippedPasses);
    }

    /**
     * Unlike the processing-only dispatch proof, a grid may change the selected stacks and return
     * different containers. Keep CPU order, including idle visits, and test a growing prefix for
     * repetition. Doubling the checkpoint finds non-power-of-two periods without storing a trace.
     */
    private void advanceGrids(int size) {
        repeatGrids(gridPass, size);
        gridPeriod.append(gridPass, size);
        periodLength++;
        if (periodLength > 1) repeatGrids(gridPeriod, size);
        if (periodLength == checkpoint) {
            gridPeriod.clear();
            periodLength = 0;
            checkpoint *= 2;
        }
    }

    private void resetPeriod() {
        periodLength = 0;
        checkpoint = 1;
        gridPeriod.clear();
    }

    private void repeatGrids(CraftingReplayWindow window, int size) {
        long limit = window.repetitions(Long.MAX_VALUE);
        // Leave the last craft to the ordinary visit: later tasks in that pass may use its released seed.
        for (int i = 0; i < size && limit > 0; i++) {
            long count = window.crafts[i];
            if (count != 0) limit = Math.min(limit, (((Task) taskElements[i]).remaining - 1) / count);
        }
        if (limit == 0) return;
        skippedPasses = LongMath.saturatedAdd(skippedPasses, LongMath.saturatedMultiply(window.passes, limit));
        window.repeat(limit, inventory, initialInventory, required);
        for (int i = 0; i < size; i++) {
            long count = window.crafts[i] * limit;
            var task = (Task) taskElements[i];
            if (task.gridPlan != null) task.gridPlan.repeat(window.crafts[i], limit);
            task.remaining -= count;
            window.crafts[i] += count;
        }
    }

    /**
     * A component containing just this recipe cannot wait on another member to return its seed. The same holds for
     * a recipe that returns every input itself, even if other recipes share its catalyst. Finish its available
     * sequential crafts in one arithmetic step; consumers outside the component already preserve its seed. This
     * avoids billions of alternating grow/consume passes, without allocating a schedule or assuming instant CPU IO.
     */
    private boolean repeatIndependentCycle(Task task, Taken taken) {
        if (!this.independentCycleBatches || !taken.exact || task.remaining <= 0)
            return false;
        for (var input : task.inputs) {
            if (candidates(input).size() != 1) return false;
        }
        var delta = this.batchDelta;
        delta.clear();
        taken.keys.forEachEntry((key, amount) -> delta.addTo(key, -amount));
        taken.containers.forEachEntry(delta::addTo);
        for (int outputIndex = 0; outputIndex < task.outputCount; outputIndex++) {
            var output = (GenericStack) task.outputs[outputIndex];
            delta.addTo(output.what(), output.amount());
        }
        if (!this.seeds.isSinglePatternCycle(task.pattern)
            && (this.seeds.isCyclicPattern(task.pattern) || !this.recordDispatchOrder)) {
            // No net consumption means batching cannot deprive a sibling of any input. Recipes that consume
            // fuel or transform circulating materials still require the original interleaved validation.
            for (long change : delta.values()) if (change < 0) return false;
        }
        long repeats = task.remaining;
        for (var iterator = Object2LongMaps.fastIterator(taken.keys); iterator.hasNext(); ) {
            var entry = iterator.next();
            var key = entry.getKey();
            long available = this.inventory.getLong(key) - reserved(task, key);
            long required = entry.getLongValue();
            if (available < required) return false;
            long loss = -delta.getLong(key);
            if (loss > 0) repeats = Math.min(repeats, (available - required) / loss + 1);
        }
        if (repeats <= 0) return false;
        for (var iterator = Object2LongMaps.fastIterator(taken.keys); iterator.hasNext(); ) {
            var entry = iterator.next();
            long need = KeyAmounts.add(entry.getKey(), entry.getLongValue(),
                KeyAmounts.multiply(entry.getKey(), Math.max(0, -delta.getLong(entry.getKey())), repeats - 1));
            require(entry.getKey(), need);
        }
        for (var iterator = Object2LongMaps.fastIterator(delta); iterator.hasNext(); ) {
            var entry = iterator.next();
            long change = KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), repeats);
            this.inventory.addTo(entry.getKey(), change);
            this.passDelta.addTo(entry.getKey(), change);
        }
        task.remaining -= repeats;
        repeatRemainders(task, repeats);
        if (task.consumed != null) addEncodedInputs(task, task.consumed, repeats);
        return true;
    }

    private void repeatPass(ObjectArrayList<Task> crafted, ObjectArrayList<Task> idle) {
        Object[] craftedElements = crafted.elements();
        Object[] idleElements = idle.elements();
        int craftedCount = crafted.size();
        int idleCount = idle.size();
        // A task visited before the crafts that made its inputs waits for the next pass, which then runs differently
        for (int patternIndex = 0; patternIndex < idleCount; patternIndex++) {
            var task = ((Task) idleElements[patternIndex]);
            if (takeOnce(task) != null) {
                return;
            }
        }
        long repeats = Long.MAX_VALUE;
        for (int patternIndex = 0; patternIndex < craftedCount; patternIndex++) {
            repeats = Math.min(repeats, ((Task) craftedElements[patternIndex]).remaining);
        }
        for (var iterator = Object2LongMaps.fastIterator(this.passDelta); iterator.hasNext(); ) {
            var entry = iterator.next();
            long delta = entry.getLongValue();
            if (delta >= 0) continue;
            // Every repeat starts with at least what the pass took, so each of its crafts finds its inputs
            long spare = LongMath.saturatedSubtract(LongMath.saturatedSubtract(this.inventory.getLong(entry.getKey()),
                this.passRequired.get(entry.getKey())), this.passReserve.getLong(entry.getKey()));
            repeats = Math.min(repeats, spare < 0 ? 0 : spare / -delta);
        }
        // An idle task must stay idle: stop before any of its short inputs could be covered
        for (int patternIndex = 0; patternIndex < idleCount; patternIndex++) {
            var task = ((Task) idleElements[patternIndex]);
            long enabledAfter = 0;
            boolean canEnable = true;
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length == 0) continue;
                long held = 0;
                long gained = 0;
                boolean fractionalGain = false;
                var options = candidates(input);
                Object[] optionElements = options.elements();
                for (int candidateIndex = 0, candidateIndexLimit = options.size(); candidateIndex < candidateIndexLimit; candidateIndex++) {
                    var candidate = (GenericStack) optionElements[candidateIndex];
                    long atVisit = LongMath.saturatedAdd(this.inventory.getLong(candidate.what()),
                        task.idlePrefix == null ? 0 : task.idlePrefix.getLong(candidate.what()));
                    held = LongMath.saturatedAdd(held, Math.max(0, LongMath.saturatedSubtract(atVisit,
                        reserved(task, candidate.what()))) / candidate.amount());
                    long gain = Math.max(0, this.passDelta.getLong(candidate.what()));
                    fractionalGain |= gain % candidate.amount() != 0;
                    gained = LongMath.saturatedAdd(gained, gain / candidate.amount());
                }
                long need = input.getMultiplier();
                if (held < need) {
                    if (fractionalGain) {
                        enabledAfter = Math.max(enabledAfter, 1);
                        continue;
                    }
                    if (gained <= 0) {
                        canEnable = false;
                        break;
                    }
                    long deficit = need - held;
                    enabledAfter = Math.max(enabledAfter, deficit / gained + (deficit % gained == 0 ? 0 : 1));
                }
            }
            if (canEnable) repeats = Math.clamp(enabledAfter - 1, 0, repeats);
        }
        if (repeats <= 0 || repeats == Long.MAX_VALUE) {
            return;
        }
        if (this.recordDispatchOrder) addDispatchBatch(new CraftingDispatchOrder.Batch(this.passOrder, repeats, true));
        for (var entry : this.passRequired) {
            long need = KeyAmounts.add(entry.getKey(), entry.getLongValue(),
                KeyAmounts.multiply(entry.getKey(), Math.max(0, -this.passDelta.getLong(entry.getKey())), repeats - 1));
            require(entry.getKey(), need);
        }
        for (int patternIndex = 0; patternIndex < craftedCount; patternIndex++) {
            var task = ((Task) craftedElements[patternIndex]);
            task.remaining -= repeats;
            repeatRemainders(task, repeats);
            if (task.consumed != null) addEncodedInputs(task, task.consumed, repeats);
        }
        for (var iterator = Object2LongMaps.fastIterator(this.passDelta); iterator.hasNext(); ) {
            var entry = iterator.next();
            this.inventory.addTo(entry.getKey(), KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), repeats));
        }
    }

    private void apply(Task task, Taken taken) {
        if (!taken.containers.isEmpty()) {
            var returned = this.remainderAllocations.computeIfAbsent(task.pattern, p -> KeyCounter.checked());
            taken.containers.forEachEntry(returned::add);
            if (gridPass != null) {
                gridPass.allocated(returned, taken.containers);
            } else {
                if (task.lastReturns == null) task.lastReturns = KeyCounter.checked();
                task.lastReturns.clear();
                taken.containers.forEachEntry(task.lastReturns::add);
            }
        } else if (task.lastReturns != null) task.lastReturns.clear();
        // Store only deviations from encoded inputs, aggregated per recipe/key. Fixed-input plans need no trace,
        // and repeated passes add a count rather than one allocation record per craft.
        if (!taken.exact && task.consumed == null) {
            // The new allocation includes earlier encoded crafts. Start its repeatable portion
            // at this pass so a period cannot omit the encoded prefix preceding a switch.
            if (gridPass != null) resetPeriod();
            task.consumed = KeyCounter.checked();
            addEncodedInputs(task, task.consumed, task.total - task.remaining);
            if (this.inputAllocations == null) this.inputAllocations = new Object2ObjectOpenHashMap<>();
            this.inputAllocations.put(task.pattern, task.consumed);
        }
        if (gridPass != null && task.consumed != null) gridPass.allocated(task.consumed, taken.keys);
        taken.keys.forEachEntry((key, amount) -> {
            if (task.consumed != null) task.consumed.add(key, amount);
            long reserve = reserved(task, key);
            require(key, amount);
            long after = this.inventory.addTo(key, -amount) - amount;
            if (gridPass != null) {
                gridPass.consumed(key, amount, after, reserve);
            } else {
                this.passReserve.put(key, Math.max(this.passReserve.getLong(key), reserve));
                this.passRequired.set(key, Math.max(this.passRequired.get(key),
                    KeyAmounts.subtract(key, amount, this.passDelta.getLong(key))));
                this.passDelta.addTo(key, -amount);
            }
        });
        taken.containers.forEachEntry(this::applyContainer);
        for (int i = 0, iLimit = task.outputCount; i < iLimit; i++) {
            var output = ((GenericStack) task.outputs[i]);
            produce(output.what(), output.amount());
        }
    }

    private void repeatRemainders(Task task, long repeats) {
        if (task.lastReturns == null || task.lastReturns.isEmpty()) return;
        var returned = this.remainderAllocations.get(task.pattern);
        task.lastReturns.forEach((key, count) -> returned.add(key, KeyAmounts.multiply(key, count, repeats)));
    }

    private void require(AEKey key, long amount) {
        if (this.initialInventory == null) return;
        long fromInitial = KeyAmounts.add(key, amount,
            KeyAmounts.subtract(key, this.initialInventory.getLong(key), this.inventory.getLong(key)));
        this.required.set(key, Math.max(this.required.get(key), fromInitial));
    }

    private void applyContainer(AEKey key, long amount) {
        index(key);
        produce(key, amount);
    }

    private void produce(AEKey key, long amount) {
        long after = this.inventory.addTo(key, amount) + amount;
        if (gridPass != null) gridPass.produced(key, amount, after);
        else this.passDelta.addTo(key, amount);
    }

    // What one craft takes from the current inventory, or null when it cannot run
    private @Nullable Taken takeOnce(Task task) {
        var pattern = task.pattern;
        var keys = this.takenKeys;
        var containers = this.takenContainers;
        keys.clear();
        containers.clear();
        if (pattern instanceof IAssemblerPattern assembler) {
            if (task.assemblerSimulation == null)
                task.assemblerSimulation = this.calculation.assemblerSimulation(assembler);
            if (usesEncodedGrid(task, assembler)) {
                var fixed = task.assemblerSimulation.defaultResult();
                if (fixed == null || fixed.consumed().anyMatch((key, amount) -> {
                    long available = this.inventory.getLong(key) - reserved(task, key);
                    if (available >= amount) return false;
                    gridPass.shortage(key, available, amount);
                    return true;
                })) return null;
                fixed.consumed().forEach(keys::addTo);
                fixed.returned().forEach(containers::addTo);
                if (task.gridPlan != null) task.gridPlan.add(fixed, 1);
                this.taken.exact = true;
                return this.taken;
            }
            var result = task.gridStock.select(task.assemblerSimulation, view(task), gridPass);
            if (result == null) return null;
            if (CraftingAssemblerSimulation.singleSlots(assembler)) {
                if (task.gridPlan == null) {
                    if (gridPlans == null) gridPlans = new Object2ObjectOpenHashMap<>();
                    task.gridPlan = new CraftingGridPlan();
                    gridPlans.put(pattern, task.gridPlan);
                    // A new variant may have appeared after an encoded-only prefix.
                    long prefix = task.total - task.remaining;
                    if (prefix > 0) task.gridPlan.add(task.assemblerSimulation.defaultResult(), prefix);
                }
                task.gridPlan.add(result, 1);
            }
            result.consumed().forEach(keys::addTo);
            result.returned().forEach(containers::addTo);
            boolean exact = true;
            for (int i = 0, iLimit = result.inputs().size(); i < iLimit; i++) {
                for (var stack : result.inputs().get(i)) {
                    if (!stack.what().equals(task.inputs[i].possibleInputs()[0].what())) exact = false;
                }
            }
            this.taken.exact = exact;
            return this.taken;
        }
        var inputs = task.inputs;
        boolean exact = true;
        for (IPatternDetails.IInput input : inputs) {
            if (input.possibleInputs().length == 0) continue;
            // Counted in templates, each one stack of its candidate, see CraftingCpuHelper#extractPatternInputs
            long need = input.getMultiplier();
            var first = input.possibleInputs()[0].what();
            var options = candidates(input);
            Object[] optionElements = options.elements();
            for (int candidateIndex = 0, candidateIndexLimit = options.size(); candidateIndex < candidateIndexLimit; candidateIndex++) {
                var candidate = (GenericStack) optionElements[candidateIndex];
                long per = candidate.amount();
                long available = this.inventory.getLong(candidate.what()) - keys.getLong(candidate.what())
                    - reserved(task, candidate.what());
                long templates = Math.min(Math.max(0, available) / per, need);
                if (gridPass != null) {
                    long capacity = LongMath.saturatedMultiply(need, per);
                    if (candidateIndexLimit == 1 && templates < need) {
                        gridPass.shortage(candidate.what(), available, capacity);
                    } else {
                        // Preserve the greedy choice even when a later slot fails the whole visit.
                        gridPass.observe(candidate.what(), available, capacity);
                    }
                }
                if (templates <= 0) continue;
                if (!candidate.what().equals(first) || templates < need) {
                    exact = false;
                }
                keys.addTo(candidate.what(), templates * per);
                var container = input.getRemainingKey(candidate.what());
                if (container != null) {
                    containers.addTo(container, templates);
                }
                need -= templates;
                if (need <= 0) break;
            }
            if (need > 0) {
                return null;
            }
        }
        this.taken.exact = exact;
        return this.taken;
    }

    private ICraftingInventory view(Task task) {
        if (task.view == null) task.view = new ICraftingInventory() {
            private final ObjectArrayList<AEKey> available = new ObjectArrayList<>();

            public void insert(AEKey key, long amount, Actionable mode) {
                throw new UnsupportedOperationException();
            }

            public long extract(AEKey key, long amount, Actionable mode) {
                if (mode != Actionable.SIMULATE) throw new UnsupportedOperationException();
                return Math.clamp(inventory.getLong(key) - reserved(task, key), 0, amount);
            }

            public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                var group = keysByGroup.get(key.getPrimaryKey());
                if (group == null) return List.of();
                int size = group.size();
                if (size == 1) return group;
                // The replay index retains every tool state seen so far. The selector only needs
                // live candidates, in that same order, not a map full of spent durability variants.
                available.clear();
                Object[] keys = group.elements();
                for (int i = 0; i < size; i++) {
                    var variant = (AEKey) keys[i];
                    if (inventory.getLong(variant) > reserved(task, variant)) available.add(variant);
                }
                return available;
            }
        };
        return task.view;
    }

    // What each planned craft that cannot run lacks for one craft, on the first possible stack of each short input
    private KeyCounter shortages(GenericStack target) {
        var result = KeyCounter.checked();
        var reserved = this.takenKeys;
        Task rejected = null;
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            if (task.remaining <= 0) continue;
            if (task.assemblerSimulation != null) {
                var choice = task.assemblerSimulation.select(view(task), true);
                if (choice != null) {
                    choice.consumed().forEach((key, amount) -> {
                        long shortage = amount - view(task).extract(key, amount, Actionable.SIMULATE);
                        if (shortage > 0) result.add(key, shortage);
                    });
                    continue;
                }
                if (rejected == null) rejected = task;
            }
            reserved.clear();
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length == 0) continue;
                long need = input.getMultiplier();
                var options = candidates(input);
                Object[] optionElements = options.elements();
                for (int candidateIndex = 0, candidateIndexLimit = options.size(); candidateIndex < candidateIndexLimit; candidateIndex++) {
                    var candidate = (GenericStack) optionElements[candidateIndex];
                    long available = this.inventory.getLong(candidate.what()) - reserved.getLong(candidate.what());
                    long templates = Math.min(Math.max(0, available) / candidate.amount(), need);
                    if (templates > 0) {
                        reserved.addTo(candidate.what(), templates * candidate.amount());
                        need -= templates;
                    }
                    if (need <= 0) break;
                }
                if (need > 0) {
                    result.add(possible[0].what(), KeyAmounts.multiply(possible[0].what(), need, possible[0].amount()));
                }
            }
        }
        if (result.isEmpty() && rejected != null) {
            // Each task owns a distinct pattern simulation. Use the rejection captured above, without
            // executing another recipe callback or blaming an unrelated task waiting on this one.
            var output = rejected.pattern.getPrimaryOutput();
            var cause = rejected.assemblerSimulation.selectionFailure(output.what(),
                LongMath.saturatedMultiply(output.amount(), rejected.remaining), "cpu-replay-with-missing");
            var failure = CraftingCalculationFailure.withDetails(PlayerMessages.CraftingRecipeStalledWithReason,
                target.what().getDisplayName().createCopy(), Long.toString(target.amount()),
                output.what().getDisplayName().createCopy(), Long.toString(rejected.remaining),
                cause.getDiagnosticReason().text());
            failure.initCause(cause);
            throw failure;
        }
        return result;
    }

    // The possible stacks of an input in order, each followed by the other keys of its fuzzy group it accepts
    private ObjectArrayList<GenericStack> candidates(IPatternDetails.IInput input) {
        var result = this.candidates.get(input);
        if (result == null) {
            var list = new ObjectArrayList<GenericStack>(input.possibleInputs().length);
            for (var possible : input.possibleInputs()) {
                list.add(possible);
                var group = this.keysByGroup.get(possible.what().getPrimaryKey());
                if (group == null) continue;
                Object[] groupElements = group.elements();
                for (int keyIndex = 0, keyIndexLimit = group.size(); keyIndex < keyIndexLimit; keyIndex++) {
                    var key = (AEKey) groupElements[keyIndex];
                    if (!key.equals(possible.what()) && input.isValid(key, this.level)) {
                        list.add(new GenericStack(key, possible.amount()));
                    }
                }
            }
            result = list;
            this.candidates.put(input, result);
        }
        return result;
    }

    private static final class WindowGroup {
        // At most 64 leaf passes, 32 disjoint pairs, 16 groups of four, and so on.
        // A shifted window can evict a slot, but reuse always requires the identical end pass.
        final ReplayPass[] ends = new ReplayPass[2 * WINDOW_SIZE - 1];
        final WindowSummary[] cache = new WindowSummary[ends.length];
        final WindowSummary[] last = new WindowSummary[Integer.numberOfTrailingZeros(WINDOW_SIZE) + 1];

        int slot(int id, int level) {
            int mask = (WINDOW_SIZE >> level) - 1;
            return mask + ((id >>> level) & mask);
        }
    }

    private static final class ReplayPass {
        final ObjectArrayList<CraftingDispatchOrder.Step> steps;
        final int id;
        final int[] patterns;

        ReplayPass(int id, ObjectArrayList<CraftingDispatchOrder.Step> steps, Reference2IntMap<IPatternDetails> ids) {
            this.id = id;
            this.steps = steps;
            int size = steps.size();
            patterns = new int[size];
            Object[] elements = steps.elements();
            for (int i = 0; i < size; i++)
                patterns[i] = ids.getInt(((CraftingDispatchOrder.Step) elements[i]).pattern());
        }
    }

    private record WindowSummary(WindowCounts counts, @Nullable CraftingFlow flow,
                                 @Nullable WindowSummary left, @Nullable WindowSummary right,
                                 @Nullable ObjectArrayList<CraftingDispatchOrder.Step> steps) {
        private static final WindowSummary EMPTY = new WindowSummary(
            new WindowCounts(new int[0], new long[0]), CraftingFlow.EMPTY, null, null, null);

        void appendSteps(ObjectArrayList<CraftingDispatchOrder.Step> target) {
            if (steps != null) target.addAll(steps);
            else {
                left.appendSteps(target);
                right.appendSteps(target);
            }
        }
    }

    private record WindowCounts(int[] ids, long[] amounts) {
        static WindowCounts merge(WindowCounts a, WindowCounts b) {
            if (Arrays.equals(a.ids, b.ids)) {
                long[] counts = new long[a.ids.length];
                for (int i = 0; i < counts.length; i++) counts[i] = Math.addExact(a.amounts[i], b.amounts[i]);
                return new WindowCounts(a.ids, counts);
            }
            int x = 0, y = 0, size = 0;
            while (x < a.ids.length || y < b.ids.length) {
                if (y == b.ids.length || x < a.ids.length && a.ids[x] < b.ids[y]) x++;
                else if (x == a.ids.length || b.ids[y] < a.ids[x]) y++;
                else {
                    x++;
                    y++;
                }
                size++;
            }
            int[] ids = new int[size];
            long[] amounts = new long[size];
            x = y = 0;
            for (int i = 0; i < size; i++) {
                int id = y == b.ids.length ? a.ids[x] : x == a.ids.length ? b.ids[y] : Math.min(a.ids[x], b.ids[y]);
                long left = x < a.ids.length && a.ids[x] == id ? a.amounts[x++] : 0;
                long right = y < b.ids.length && b.ids[y] == id ? b.amounts[y++] : 0;
                ids[i] = id;
                amounts[i] = Math.addExact(left, right);
            }
            return new WindowCounts(ids, amounts);
        }

        boolean contains(int id) {
            return Arrays.binarySearch(ids, id) >= 0;
        }

        static final class Builder {
            final long[] values;
            final int[] stamps, touched;
            int epoch = 1, size;

            Builder(int size) {
                values = new long[size];
                stamps = new int[size];
                touched = new int[size];
            }

            void clear() {
                size = 0;
                if (++epoch == 0) {
                    Arrays.fill(stamps, 0);
                    epoch = 1;
                }
            }

            void touch(int id) {
                if (stamps[id] != epoch) {
                    stamps[id] = epoch;
                    touched[size++] = id;
                    values[id] = 0;
                }
            }

            void add(int id, long amount) {
                touch(id);
                values[id] = Math.addExact(values[id], amount);
            }

            WindowCounts freeze() {
                int[] ids = Arrays.copyOf(touched, size);
                Arrays.sort(ids);
                long[] amounts = new long[size];
                for (int i = 0; i < size; i++) amounts[i] = values[ids[i]];
                return new WindowCounts(ids, amounts);
            }
        }
    }

    /**
     * What one craft takes. Exact when every input took its first possible stack alone, so the next craft takes the
     * same as long as that stack lasts; otherwise an input that moved on to a later stack may come back to an earlier
     * one as soon as a craft makes it.
     */
    private static final class Taken {
        final AEKey2LongMap keys;
        final AEKey2LongMap containers;
        boolean exact;

        Taken(AEKey2LongMap keys, AEKey2LongMap containers) {
            this.keys = keys;
            this.containers = containers;
        }
    }

    private static final class Task {
        final IPatternDetails pattern;
        final IPatternDetails.IInput[] inputs;
        final Object[] outputs;
        final int outputCount;
        final long total;
        private final CraftingDispatchOrder.Step singleStep;
        CraftingFlow flow;
        long remaining;
        KeyCounter consumed;
        KeyCounter lastReturns;
        CraftingAssemblerSimulation assemblerSimulation;
        CraftingGridPlan gridPlan;
        int checkedKeys = -1;
        GridStock gridStock;
        ICraftingInventory view;
        AEKey2LongMap idlePrefix;
        private Long2ObjectOpenHashMap<CraftingDispatchOrder.Step> batchSteps;
        Task(IPatternDetails pattern, long remaining) {
            this.pattern = pattern;
            this.singleStep = new CraftingDispatchOrder.Step(pattern, 1);
            this.inputs = pattern.getInputs();
            var outputs = pattern.getOutputs();
            if (outputs instanceof ObjectArrayList<?> list) {
                this.outputs = list.elements();
                this.outputCount = list.size();
            } else {
                this.outputs = outputs.toArray();
                this.outputCount = this.outputs.length;
            }
            this.remaining = remaining;
            this.total = remaining;
        }

        CraftingDispatchOrder.Step step(long crafts) {
            if (crafts == 1) return singleStep;
            if (batchSteps == null) batchSteps = new Long2ObjectOpenHashMap<>();
            var step = batchSteps.get(crafts);
            if (step == null) {
                step = new CraftingDispatchOrder.Step(pattern, crafts);
                batchSteps.put(crafts, step);
            }
            return step;
        }
    }

    /**
     * Resource events preserve the original ascending task order and one visit per task in each pass.
     */
    private final class StaticWakeups {
        private final int[][] watchers;
        private long[] current, following;

        StaticWakeups(int materials) {
            var lists = new IntArrayList[materials];
            for (int i = 0; i < indexedTasks.length; i++) {
                for (int key : indexedTasks[i].flow.keys) {
                    if (lists[key] == null) lists[key] = new IntArrayList();
                    lists[key].add(i);
                }
            }
            watchers = new int[materials][];
            for (int i = 0; i < materials; i++) watchers[i] = lists[i] == null ? new int[0] : lists[i].toIntArray();
            current = new long[(indexedTasks.length + 63) >>> 6];
            following = new long[current.length];
            reset();
        }

        int reset() {
            Arrays.fill(current, 0);
            Arrays.fill(following, 0);
            int remaining = 0;
            for (int i = 0; i < indexedTasks.length; i++) {
                if (indexedTasks[i].remaining == 0) continue;
                current[i >>> 6] |= 1L << i;
                remaining++;
            }
            return remaining;
        }

        int takeAfter(int previous) {
            int first = previous + 1, word = first >>> 6;
            if (word >= current.length) return -1;
            long bits = current[word] & (-1L << first);
            while (bits == 0) {
                if (++word == current.length) return -1;
                bits = current[word];
            }
            int id = (word << 6) + Long.numberOfTrailingZeros(bits);
            current[word] &= ~(1L << id);
            return id;
        }

        void changed(int material, int cursor) {
            for (int task : watchers[material])
                if (indexedTasks[task].remaining > 0) {
                    if (task > cursor) current[task >>> 6] |= 1L << task;
                    else next(task);
                }
        }

        void next(int task) {
            following[task >>> 6] |= 1L << task;
        }

        void advance() {
            var old = current;
            current = following;
            following = old;
            Arrays.fill(following, 0);
        }
    }
}
