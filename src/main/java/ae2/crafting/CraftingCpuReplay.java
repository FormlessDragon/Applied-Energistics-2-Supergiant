package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.crafting.matching.InputMatching;
import ae2.crafting.matching.MatchingMetrics;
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
    private static final int COMPONENT_PASS_LIMIT = 16_384;
    private static final int MAX_PASSES = 1_000_000;
    private static final int MAX_SHORTAGE_ATTEMPTS = 1024;

    private final World level;
    private final CraftingCalculation calculation;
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
    private final Reference2ObjectOpenHashMap<IPatternDetails.IInput, ObjectArrayList<GenericStack>> idleCandidates =
        new Reference2ObjectOpenHashMap<>();
    private final CraftingSeedReservations seeds;
    private final Map<IPatternDetails, KeyCounter> remainderAllocations = new Object2ObjectOpenHashMap<>();
    // Every key the replay can hold, by fuzzy group, and the candidates of each input among them
    private final Object2ObjectOpenHashMap<Object, ObjectArrayList<AEKey>> keysByGroup = new Object2ObjectOpenHashMap<>();
    private final KeyCounter required = KeyCounter.checked();
    private final KeyCounter passRequired = KeyCounter.checked();
    private final List<CraftingDispatchOrder.Batch> dispatchOrder = new ObjectArrayList<>();
    private static final int HISTORY = 64;
    private final ObjectArrayList<ReplayPass> recentPasses = new ObjectArrayList<>();
    private final ObjectOpenHashSet<IPatternDetails> windowActive = new ObjectOpenHashSet<>();
    private final Object2ObjectMap<IPatternDetails, Object> windowGroups = new Object2ObjectOpenHashMap<>();
    private final CraftingFlow.Index flowIndex = new CraftingFlow.Index();
    private final CraftingFlow.Builder flowScratch = new CraftingFlow.Builder(flowIndex);
    private final Map<IPatternDetails, Task> allTasks;
    private AEKey2LongMap passDelta;
    @SuppressWarnings("MismatchedQueryAndUpdateOfCollection")
    private AEKey2LongMap passTaken;
    // A Taken value is consumed before the next takeOnce call. Reuse its maps across replay passes.
    private AEKey2LongMap takenKeys;
    private AEKey2LongMap takenContainers;
    private Taken taken;
    private AEKey2LongMap passReserve;
    private AEKey2LongMap batchDelta;
    private Object2ObjectOpenHashMap<IPatternDetails, KeyCounter> inputAllocations;
    private boolean independentCycleBatches;
    private AEKey2LongMap initialInventory;
    private boolean passLimitReached;
    private int maximumPasses = MAX_PASSES;
    private ObjectArrayList<CraftingDispatchOrder.Step> passOrder;
    private boolean recordDispatchOrder;
    private boolean completed;
    private boolean conservative;
    private boolean exactCertificate = true;
    private Object2ObjectMap<ObjectOpenHashSet<IPatternDetails>, WindowGroup> windowComponents = new Object2ObjectOpenHashMap<>();

    private CraftingCpuReplay(CraftingCalculation calculation, ICraftingPlan plan, KeyCounter extra) {
        this.calculation = calculation;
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
        for (var task : indexedTasks) {
            for (var input : task.inputs) {
                if (input.match() != IPatternDetails.IInput.Match.FUZZY) continue;
                for (var stack : InputMatching.declared(input)) {
                    if (InputMatching.dynamic(input, stack.what()))
                        keysByGroup.computeIfAbsent(stack.what().getPrimaryKey(), ignored -> new ObjectArrayList<>());
                }
            }
        }
        if (!keysByGroup.isEmpty()) {
            for (var key : inventory.keySet()) index(key);
            for (var task : indexedTasks) {
                for (int i = 0; i < task.outputCount; i++) index(((GenericStack) task.outputs[i]).what());
                for (var input : task.inputs) {
                    for (var possible : InputMatching.declared(input)) {
                        index(possible.what());
                        var returned = input.getRemainingKey(possible.what());
                        if (returned != null) index(returned);
                    }
                }
            }
        }
        this.recordDispatchOrder = needsDispatchOrder(plan.finalOutput().what());
    }

    private static CraftingFlow emptyFlow() {
        return CraftingFlow.EMPTY;
    }

    /**
     * @return whether the CPU runs every craft of the plan and ends up with the requested output
     */
    static boolean runs(ICraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        var proof = new Proof(plan, calculation);
        Boolean result;
        do {
            calculation.handlePausing();
            result = proof.advance();
        } while (result == null);
        return result;
    }

    static final class Proof {
        final ICraftingPlan plan;
        final CraftingCalculation calculation;
        Execution execution;
        CraftingOrderReplay.Cursor schedule;

        Proof(ICraftingPlan plan, CraftingCalculation calculation) {
            this.plan = plan;
            this.calculation = calculation;
        }

        Boolean advance() throws InterruptedException {
            var cache = calculation.executionCache();
            if (schedule != null) {
                if (!schedule.advance()) return null;
                return schedule.result != null;
            }
            if (execution == null) {
                var deficits = materialDeficits(plan);
                if (deficits != null && !deficits.isEmpty()) return false;
                var order = CraftingDispatchOrder.forPlan(plan);
                if (!order.isEmpty()) {
                    schedule = new CraftingOrderReplay.Cursor(plan, order);
                    return null;
                }
                if (cache != null && plan instanceof CraftingPlan concrete && cache.apply(concrete, calculation)) return true;
                var replay = new CraftingCpuReplay(calculation, plan, KeyCounter.checked());
                if (replay.orderFree()) return replay.balances(plan);
                execution = new Execution(plan, calculation, KeyCounter.checked(), false);
                execution.prepared = replay;
                return null;
            }
            var replay = execution.advance();
            if (replay == null) return null;
            boolean runs = replay.completed && replay.coversOutput(plan);
            if (runs) {
                replay.recordAllocations(plan);
                if (cache != null && plan instanceof CraftingPlan concrete) cache.remember(concrete, calculation);
            }
            return runs;
        }
    }

    /**
     * Initial stock actually needed by the interleaved schedule, or null if the plan does not run.
     */
    static final class Required {
        private final ICraftingPlan plan;
        private final CraftingOrderReplay.Cursor schedule;
        private final Execution execution;
        KeyCounter result;

        Required(ICraftingPlan plan, CraftingCalculation calculation) {
            this.plan = plan;
            var order = CraftingDispatchOrder.forPlan(plan);
            schedule = order.isEmpty() ? null : new CraftingOrderReplay.Cursor(plan, order);
            execution = schedule == null ? new Execution(plan, calculation, KeyCounter.checked(), true) : null;
        }

        boolean advance() throws InterruptedException {
            if (schedule != null) {
                if (!schedule.advance()) return false;
                if (schedule.result != null) result = schedule.result.required();
                return true;
            }
            var replay = execution.advance();
            if (replay == null) return false;
            if (replay.completed && replay.coversOutput(plan)) {
                replay.recordAllocations(plan);
                result = replay.required;
            }
            return true;
        }
    }

    /**
     * The items the CPU would have to be given on top of the plan to run it, found by running the plan and, whenever
     * no craft can run, adding everything the stuck crafts lack. Failure to validate reports the specific reason.
     */
    static final class Shortage {
        private final ICraftingPlan plan;
        private final CraftingCalculation calculation;
        private final KeyCounter extra = KeyCounter.checked();
        private Execution execution;
        private int attempts;

        Shortage(ICraftingPlan plan, CraftingCalculation calculation) {
            this.plan = plan;
            this.calculation = calculation;
            var deficits = materialDeficits(plan);
            if (deficits != null) extra.addAll(deficits);
        }

        KeyCounter advance() throws InterruptedException {
            if (execution == null) {
                if (++attempts > MAX_SHORTAGE_ATTEMPTS) {
                    throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingShortageResolutionLimit,
                        plan.finalOutput().what(), Long.toString(plan.finalOutput().amount()),
                        Integer.toString(MAX_SHORTAGE_ATTEMPTS));
                }
                execution = new Execution(plan, calculation, extra, false);
            }
            var replay = execution.advance();
            if (replay == null) return null;
            execution = null;
            if (replay.completed) {
                var output = plan.finalOutput();
                long shortOfOutput = output.amount() - replay.inventory.getLong(output.what());
                if (shortOfOutput <= 0) {
                    replay.recordAllocations(plan);
                    return extra;
                }
                // Crafts may take some of the output given to them as well, so check again
                extra.add(output.what(), shortOfOutput);
                return null;
            }
            if (replay.passLimitReached) {
                throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingReplayLimit,
                    plan.finalOutput().what(), Long.toString(plan.finalOutput().amount()),
                    Integer.toString(MAX_PASSES));
            }
            var shortages = replay.shortages();
            if (shortages.isEmpty()) {
                var pending = CollectionLoops.findFirst(replay.tasks, task -> task.remaining > 0).orElseThrow();
                throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingRecipeStalled,
                    plan.finalOutput().what(), Long.toString(plan.finalOutput().amount()),
                    pending.pattern.getPrimaryOutput().what(), Long.toString(pending.remaining));
            }
            extra.addAll(shortages);
            return null;
        }
    }

    static @Nullable KeyCounter materialDeficits(ICraftingPlan plan) {
        var balance = new Object2ObjectOpenHashMap<AEKey, BigInteger>();
        for (var counter : List.of(plan.usedItems(), plan.missingItems(), plan.emittedItems()))
            counter.forEach((key, amount) -> balance.merge(key, BigInteger.valueOf(amount), BigInteger::add));
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var entry = iterator.next();
            var pattern = entry.getKey();
            if (pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)) return null;
            var times = BigInteger.valueOf(entry.getLongValue());
            for (var input : pattern.getInputs()) {
                if (input.match() == IPatternDetails.IInput.Match.FUZZY) return null;
                if (input.possibleInputs().length != 1) {
                    // Ignore its consumption for this optimistic bound. Fixed siblings still expose
                    // unavoidable deficits; one substitutable slot must not disable their fast ledger check.
                    var possibleReturns = new ObjectOpenHashSet<AEKey>();
                    for (var option : input.possibleInputs()) {
                        var returned = input.getRemainingKey(option.what());
                        if (returned != null && possibleReturns.add(returned)) balance.merge(returned,
                            BigInteger.valueOf(input.getMultiplier()).multiply(times), BigInteger::add);
                    }
                    continue;
                }
                var first = input.possibleInputs()[0];
                var amount = BigInteger.valueOf(first.amount()).multiply(BigInteger.valueOf(input.getMultiplier())).multiply(times);
                balance.merge(first.what(), amount.negate(), BigInteger::add);
                var remaining = input.getRemainingKey(first.what());
                if (remaining != null) balance.merge(remaining,
                    BigInteger.valueOf(input.getMultiplier()).multiply(times), BigInteger::add);
            }
            for (var output : pattern.getOutputs())
                balance.merge(output.what(),
                    BigInteger.valueOf(output.amount()).multiply(times), BigInteger::add);
        }
        for (var output : CraftingPlan.deliveries(plan))
            balance.merge(output.what(), BigInteger.valueOf(output.amount()).negate(), BigInteger::add);
        var result = KeyCounter.checked();
        for (var iterator = Object2ObjectMaps.fastIterator(balance); iterator.hasNext(); ) {
            var entry = iterator.next();
            if (entry.getValue().signum() < 0) result.add(entry.getKey(), entry.getValue().negate().longValueExact());
        }
        return result;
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
    private static final class Execution {
        final ICraftingPlan plan;
        final CraftingCalculation calculation;
        final KeyCounter extra;
        final boolean required;
        CraftingCpuReplay replay, prepared;
        PassCursor cursor;
        ComponentCursor components;
        boolean checked;

        Execution(ICraftingPlan plan, CraftingCalculation calculation, KeyCounter extra, boolean required) {
            this.plan = plan;
            this.calculation = calculation;
            this.extra = extra;
            this.required = required;
        }

        /** The structural check only reads the initial inventory. A failed trial consumes its copy. */
        private CraftingCpuReplay takeReplay() {
            if (prepared == null) return new CraftingCpuReplay(calculation, plan, extra);
            var initial = prepared;
            prepared = null;
            return initial;
        }

        CraftingCpuReplay advance() throws InterruptedException {
            if (replay == null) {
                if (!checked) {
                    checked = true;
                    if (!required && plan instanceof CraftingPlan concrete && staticProcessingPlan(plan))
                        components = takeReplay().new ComponentCursor(concrete);
                }
                if (components != null) {
                    try {
                        var success = components.advance();
                        if (success == null) return null;
                        if (success) return components.result();
                    } catch (ArithmeticException unsuitableComponentOrder) {
                        // The general replay can interleave components.
                    }
                    components = null;
                    return null;
                }
                replay = takeReplay();
                replay.recordDispatchOrder = CollectionLoops.noneMatch(plan.patternTimes().keySet(),
                    pattern -> pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern));
                cursor = replay.new PassCursor(required);
                return null;
            }
            var ran = cursor.advance();
            if (ran == null) return null;
            replay.completed = ran;
            if (replay.exactCertificate || !replay.recordDispatchOrder) return replay;
            replay = new CraftingCpuReplay(calculation, plan, extra);
            replay.conservative = true;
            replay.recordDispatchOrder = false;
            cursor = replay.new PassCursor(required);
            return null;
        }
    }

    private static boolean staticProcessingPlan(ICraftingPlan plan) {
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var pattern = iterator.next().getKey();
            if (!pattern.supportsStaticExecution() || pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern))
                return false;
            for (var input : pattern.getInputs()) {
                var options = input.possibleInputs();
                if (input.match() != IPatternDetails.IInput.Match.EXACT || options.length != 1 || options[0].amount() <= 0 || input.getMultiplier() <= 0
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

    private CraftingFlow appendFlow(CraftingFlow target, CraftingFlow next, long times) {
        return CraftingFlow.append(this.flowIndex, target, next, times);
    }

    /**
     * Cached summaries contain only fixed steps; stock and remaining counts are checked afresh before each repeat.
     */
    private final class WindowCursor {
        enum Phase { ACTIVE, GROUP, NEXT, SUMMARY, FILTER, REBUILD, LIMIT, CHECK, ORDER, REQUIRE, TASK, APPLY }
        final ObjectLinkedOpenHashSet<IPatternDetails> active = new ObjectLinkedOpenHashSet<>();
        final int size = recentPasses.size();
        final java.util.ArrayDeque<Interval> stack = new java.util.ArrayDeque<>();
        java.util.Iterator<Object> groups;
        Object component;
        int pass, step, length, index;
        Phase phase = Phase.ACTIVE;
        WindowSummary summary;
        WindowCounts counts;
        CraftingFlow combined;
        ObjectArrayList<CraftingDispatchOrder.Step> recorded;
        long repeats;
        boolean filtered, applied;

        private java.util.Iterator<Object> groupOrder() {
            if (!active.equals(windowActive)) {
                windowActive.clear();
                windowActive.addAll(active);
                windowGroups.clear();
                Arrays.fill(windowTaskGroups, null);
                var windowSeeds = new CraftingSeedReservations(active, pattern -> allTasks.get(pattern).remaining);
                var members = new Object2ObjectOpenHashMap<Object, ObjectOpenHashSet<IPatternDetails>>();
                for (var pattern : active) {
                    Object group = windowSeeds.isCyclicPattern(pattern) ? Integer.valueOf(windowSeeds.componentId(pattern)) : pattern;
                    members.computeIfAbsent(group, ignored -> new ObjectOpenHashSet<>()).add(pattern);
                }
                var nextComponents = new Object2ObjectOpenHashMap<ObjectOpenHashSet<IPatternDetails>, WindowGroup>();
                for (var iterator = Object2ObjectMaps.fastIterator(members); iterator.hasNext(); ) {
                    var groupMembers = iterator.next().getValue();
                    var group = windowComponents.get(groupMembers);
                    if (group == null) group = new WindowGroup();
                    nextComponents.put(groupMembers, group);
                    for (var pattern : groupMembers) {
                        windowGroups.put(pattern, group);
                        windowTaskGroups[patternIds.getInt(pattern)] = group;
                    }
                }
                windowComponents = nextComponents;
            }
            // SCC membership changes only with the active set. A shifted history can change first
            // appearances without changing that set; keep the summaries and reproduce the original
            // component visitation order separately.
            var orderedGroups = new Object2ObjectOpenHashMap<IPatternDetails, Object>();
            for (var pattern : active) orderedGroups.put(pattern, windowGroups.get(pattern));
            var components = new ObjectLinkedOpenHashSet<>();
            for (var iterator = Object2ObjectMaps.fastIterator(orderedGroups); iterator.hasNext(); )
                components.add(iterator.next().getValue());
            return components.iterator();
        }

        private void start(Phase next) {
            phase = next;
            index = 0;
        }

        private void smaller() {
            length /= 2;
            start(Phase.NEXT);
        }

        boolean advance() {
            switch (phase) {
                case ACTIVE -> {
                    if (pass == size) start(Phase.GROUP);
                    else {
                        var current = recentPasses.get(pass);
                        if (step == current.steps.size()) {
                            step = 0;
                            pass++;
                        } else {
                            if (indexedTasks[current.patterns[step]].remaining > 0)
                                active.add(current.steps.get(step).pattern());
                            step++;
                        }
                    }
                }
                case GROUP -> {
                    groups = groupOrder();
                    start(Phase.NEXT);
                }
                case NEXT -> {
                    if (length == 0) {
                        if (!groups.hasNext()) return true;
                        component = groups.next();
                        length = Integer.highestOneBit(size);
                    }
                    stack.push(new Interval(size - 1, Integer.numberOfTrailingZeros(length)));
                    start(Phase.SUMMARY);
                }
                case SUMMARY -> {
                    var interval = stack.peek();
                    if (!interval.advance()) break;
                    stack.pop();
                    if (!stack.isEmpty()) break;
                    summary = interval.value();
                    counts = summary.counts();
                    combined = summary.flow();
                    countScratch.clear();
                    filtered = false;
                    start(Phase.FILTER);
                }
                case FILTER -> {
                    if (index < counts.ids.length) {
                        int id = counts.ids[index];
                        long amount = counts.amounts[index++];
                        if (indexedTasks[id].remaining >= amount) countScratch.add(id, amount);
                        else filtered = true;
                    } else {
                        if (filtered) counts = countScratch.freeze();
                        if (counts.ids.length == 0) {
                            smaller();
                            break;
                        }
                        repeats = Long.MAX_VALUE;
                        recorded = null;
                        if (filtered || combined == null) {
                            flowScratch.clear();
                            collect(Phase.REBUILD);
                        } else start(Phase.LIMIT);
                    }
                }
                case REBUILD, ORDER -> {
                    if (pass == size) {
                        if (phase == Phase.REBUILD) {
                            combined = flowScratch.freeze();
                            start(Phase.LIMIT);
                        } else dispatch();
                        break;
                    }
                    var current = recentPasses.get(pass);
                    if (step == current.steps.size()) {
                        step = 0;
                        pass++;
                        break;
                    }
                    int id = current.patterns[step];
                    var item = current.steps.get(step++);
                    if (windowTaskGroups[id] != component || !counts.contains(id)) break;
                    if (phase == Phase.REBUILD) {
                        try {
                            flowScratch.append(flow(indexedTasks[id]), item.crafts());
                        } catch (AmountOverflowException unusable) {
                            smaller();
                            break;
                        }
                    }
                    recorded.add(item);
                }
                case LIMIT -> {
                    if (index == counts.ids.length) start(Phase.CHECK);
                    else {
                        repeats = Math.min(repeats, indexedTasks[counts.ids[index]].remaining / counts.amounts[index]);
                        index++;
                    }
                }
                case CHECK -> {
                    if (repeats <= 1) smaller();
                    else if (index == combined.keys.length) {
                        if (repeats == Long.MAX_VALUE) smaller();
                        else if (recordDispatchOrder && recorded == null) collect(Phase.ORDER);
                        else dispatch();
                    } else {
                        int i = index++;
                        var key = flowIndex.keys.get(combined.keys[i]);
                        long held = inventory.getLong(key), room = Long.MAX_VALUE - held;
                        long change = combined.delta[i];
                        if (held < combined.peak[i] || combined.rise[i] > room) smaller();
                        else if (change > 0) repeats = Math.min(repeats, (room - combined.rise[i]) / change + 1);
                        else if (change < 0) {
                            long guarded = seeds.reservedOutside(patternIds, counts.ids, key);
                            repeats = Math.min(repeats, Math.max(0, held - combined.peak[i] - guarded) / -change + 1);
                        }
                    }
                }
                case REQUIRE -> {
                    if (index == combined.keys.length) start(Phase.TASK);
                    else {
                        int i = index++;
                        if (combined.peak[i] <= 0) break;
                        var key = flowIndex.keys.get(combined.keys[i]);
                        long loss = combined.delta[i] < 0 ? KeyAmounts.subtract(key, 0, combined.delta[i]) : 0;
                        require(key, KeyAmounts.add(key, combined.peak[i], KeyAmounts.multiply(key, loss, repeats - 1)));
                    }
                }
                case TASK -> {
                    if (index == counts.ids.length) start(Phase.APPLY);
                    else {
                        var task = indexedTasks[counts.ids[index]];
                        long crafts = Math.multiplyExact(counts.amounts[index++], repeats);
                        task.remaining -= crafts;
                        repeatRemainders(task, crafts);
                        if (task.consumed != null) addEncodedInputs(task, task.consumed, crafts);
                    }
                }
                case APPLY -> {
                    if (index == combined.keys.length) {
                        length = 0;
                        start(Phase.NEXT);
                    } else {
                        var key = flowIndex.keys.get(combined.keys[index]);
                        inventory.addTo(key, KeyAmounts.multiply(key, combined.delta[index++], repeats));
                    }
                }
            }
            return false;
        }

        void collect(Phase next) {
            recorded = new ObjectArrayList<>();
            pass = size - length;
            step = 0;
            start(next);
        }

        void dispatch() {
            applied = true;
            if (recordDispatchOrder) addDispatchBatch(new CraftingDispatchOrder.Batch(recorded, repeats, true));
            start(Phase.REQUIRE);
        }

        /** Intervals are evaluated in postorder, sharing complete summaries across overlapping histories. */
        private final class Interval {
            final int end, level;
            final ReplayPass source;
            final WindowSummary[] cache;
            Interval left, right;
            int position;
            boolean initialized, overflow;

            Interval(int end, int level) {
                this.end = end;
                this.level = level;
                source = recentPasses.get(end);
                cache = source.summaries.computeIfAbsent(component,
                    ignored -> new WindowSummary[Integer.SIZE - Integer.numberOfLeadingZeros(HISTORY)]);
            }

            WindowSummary value() { return cache[level]; }

            boolean advance() {
                if (value() != null) return true;
                if (level == 0) {
                    if (!initialized) {
                        initialized = true;
                        countScratch.clear();
                        flowScratch.clear();
                    }
                    if (position < source.steps.size()) {
                        int id = source.patterns[position];
                        var item = source.steps.get(position++);
                        if (windowTaskGroups[id] != component) return false;
                        countScratch.add(id, item.crafts());
                        if (!overflow) try {
                            flowScratch.append(flow(indexedTasks[id]), item.crafts());
                        } catch (AmountOverflowException unusable) {
                            overflow = true;
                        }
                        return false;
                    }
                    cache[level] = new WindowSummary(countScratch.freeze(), overflow ? null : flowScratch.freeze());
                } else if (left == null) {
                    stack.push(left = new Interval(end - (1 << (level - 1)), level - 1));
                    return false;
                } else if (right == null) {
                    stack.push(right = new Interval(end, level - 1));
                    return false;
                } else {
                    var a = left.value();
                    var b = right.value();
                    CraftingFlow merged = null;
                    if (a.flow != null && b.flow != null) try {
                        merged = appendFlow(appendFlow(emptyFlow(), a.flow, 1), b.flow, 1);
                    } catch (AmountOverflowException unusable) {
                        // A filtered subsequence may still fit.
                    }
                    cache[level] = new WindowSummary(WindowCounts.merge(a.counts, b.counts), merged);
                }
                return true;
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
                if (possible.length != 1 || input.match() == IPatternDetails.IInput.Match.FUZZY || candidates(input).size() != 1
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
        for (var output : CraftingPlan.deliveries(plan))
            if (this.inventory.getLong(output.what()) < output.amount()) return false;
        return true;
    }

    private void recordAllocations(ICraftingPlan plan) {
        if (plan instanceof CraftingPlan concrete) {
            concrete.recordDispatchOrder(this.exactCertificate ? this.dispatchOrder : List.of());
            concrete.recordInputAllocations(this.inputAllocations == null ? Map.of() : this.inputAllocations);
            concrete.recordRemainderAllocations(this.remainderAllocations);
            if (this.initialInventory != null) concrete.recordRequiredItems(this.required);
        }
    }

    private void index(AEKey key) {
        var group = keysByGroup.get(key.getPrimaryKey());
        if (group != null && !group.contains(key)) {
            group.add(key);
            idleCandidates.clear();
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
        for (var output : CraftingPlan.deliveries(plan))
            if (balance.getLong(output.what()) < output.amount()) return false;
        return true;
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
            if (pattern instanceof IAssemblerPattern assembler
                && (assembler.canSubstitute() || assembler.canSubstituteFluids())) return false;
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (input.match() == IPatternDetails.IInput.Match.FUZZY || possible.length > 1) return false;
                if (possible.length == 1 && input.getRemainingKey(possible[0].what()) != null) return false;
            }
        }
        // Fixed encoded inputs do not guarantee that the recipe still matches or has no recipe-specific
        // remainders. Only run the callbacks once the structural checks allow the totals-only path.
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            if (task.pattern instanceof IAssemblerPattern assembler
                && !this.calculation.assemblerSimulation(assembler).hasFixedResultWithoutRemainders()) return false;
        }
        return true;
    }

    /**
     * Transactional trial: failure discards this replay, without inventing supplies or changing recipe counts.
     */
    private final class ComponentCursor {
        final CraftingPlan plan;
        final ObjectArrayList<CraftingDispatchOrder.Step> parallel = new ObjectArrayList<>();
        final ObjectOpenHashSet<AEKey> parallelInputs = new ObjectOpenHashSet<>();
        final ObjectOpenHashSet<AEKey> parallelOutputs = new ObjectOpenHashSet<>();
        ObjectArrayList<ObjectArrayList<IPatternDetails>> groups;
        CraftingCpuReplay replay;
        StaticCursor child;
        int taskIndex, groupIndex;

        ComponentCursor(CraftingPlan plan) { this.plan = plan; }

        CraftingCpuReplay result() {
            completed = true;
            return CraftingCpuReplay.this;
        }

        Boolean advance() throws InterruptedException {
            if (taskIndex < tasks.size()) {
                var task = (Task) taskElements[taskIndex++];
                for (var input : task.inputs)
                    if (input.match() == IPatternDetails.IInput.Match.FUZZY || candidates(input).size() != 1) return false;
                return null;
            }
            if (groups == null) {
                recordDispatchOrder = true;
                groups = seeds.producerOrder();
                // A single component already owns the entire trial inventory and its task table.
                if (groups.size() == 1 && groups.getFirst().size() == indexedTasks.length && indexedTasks.length > 1) {
                    replay = CraftingCpuReplay.this;
                    maximumPasses = COMPONENT_PASS_LIMIT;
                    child = new StaticCursor();
                }
                return null;
            }
            if (child != null) {
                var success = child.advance();
                if (success == null) return null;
                if (!success || !replay.exactCertificate) return false;
                if (replay == CraftingCpuReplay.this) return true;
                inventory.clear();
                inventory.putAll(replay.inventory);
                dispatchOrder.addAll(replay.dispatchOrder);
                for (var pattern : groups.get(groupIndex - 1)) allTasks.get(pattern).remaining = 0;
                child = null;
                replay = null;
                return null;
            }
            if (groupIndex == groups.size()) {
                if (!parallel.isEmpty()) dispatchOrder.add(new CraftingDispatchOrder.Batch(parallel, 1, false));
                return true;
            }
            var group = groups.get(groupIndex++);
            int groupSize = group.size();
            Object[] patterns = group.elements();
            if (groupSize == 1) {
                var task = allTasks.get((IPatternDetails) patterns[0]);
                long crafts = task.remaining;
                if (crafts <= 0) return null;
                var unit = flow(task.pattern);
                var complete = CraftingFlow.append(flowIndex, CraftingFlow.EMPTY, unit, crafts);
                Object[] materials = flowIndex.keys.elements();
                boolean cyclic = seeds.isCyclicPattern(task.pattern);
                if (!parallel.isEmpty() && (cyclic || conflicts(task.pattern, parallelInputs, parallelOutputs))) {
                    dispatchOrder.add(new CraftingDispatchOrder.Batch(parallel, 1, false));
                    parallel.clear();
                    parallelInputs.clear();
                    parallelOutputs.clear();
                }
                for (int k = 0; k < complete.keys.length; k++) {
                    var key = (AEKey) materials[complete.keys[k]];
                    long held = inventory.getLong(key);
                    if (held < complete.peak[k] || complete.rise[k] > Long.MAX_VALUE - held) return false;
                }
                for (int k = 0; k < complete.keys.length; k++)
                    inventory.addTo((AEKey) materials[complete.keys[k]], complete.delta[k]);
                var step = new CraftingDispatchOrder.Step(task.pattern, crafts);
                if (cyclic) dispatchOrder.add(new CraftingDispatchOrder.Batch(List.of(step), 1, true));
                else {
                    parallel.add(step);
                    for (var input : task.inputs) parallelInputs.add(input.possibleInputs()[0].what());
                    CollectionLoops.forEach(task.pattern.getOutputs(), output -> parallelOutputs.add(output.what()));
                }
                task.remaining = 0;
            } else {
                if (!parallel.isEmpty()) {
                    dispatchOrder.add(new CraftingDispatchOrder.Batch(parallel, 1, false));
                    parallel.clear();
                    parallelInputs.clear();
                    parallelOutputs.clear();
                }
                var supplied = KeyCounter.checked();
                inventory.forEachEntry(supplied::add);
                var counts = new Object2LongOpenHashMap<IPatternDetails>();
                for (int i = 0; i < groupSize; i++) {
                    var pattern = (IPatternDetails) patterns[i];
                    counts.put(pattern, allTasks.get(pattern).remaining);
                }
                var subPlan = new CraftingPlan(new GenericStack(plan.finalOutput().what(), 0), 0, false, false,
                    supplied, KeyCounter.checked(), KeyCounter.checked(), 0, counts, List.of(), null,
                    new CraftingAttemptMetrics(), calculation);
                replay = new CraftingCpuReplay(calculation, subPlan, KeyCounter.checked());
                replay.recordDispatchOrder = true;
                replay.maximumPasses = COMPONENT_PASS_LIMIT;
                child = replay.new StaticCursor();
            }
            return null;
        }
    }

    /** Each wakeup consumes one instruction. Window proofs retain the pass number and live inventory. */
    private final class StaticCursor {
        int component = -1, taskIndex, materialCount, pass, previous = -1;
        int remainingTasks = indexedTasks.length;
        final int[] lastExecution = new int[indexedTasks.length];
        boolean repeated;
        private static final int INITIAL_INTERVAL = 8;
        int interval = INITIAL_INTERVAL, nextWindow = INITIAL_INTERVAL;

        Object[] materials;
        long[] held;
        StaticWakeups wakeups;
        WindowCursor window;

        Boolean advance() throws InterruptedException {
            if (window != null) {
                if (!window.advance()) return null;
                if (!window.applied) {
                    // An unsuccessful proof leaves both inventory and pending wakeups intact.
                    interval = Math.min(HISTORY, interval * 2);
                    nextWindow = ++pass + interval;
                    previous = -1;
                    window = null;
                    wakeups.advance();
                    return null;
                }
                interval = INITIAL_INTERVAL;
                nextWindow = pass + 1 + interval;
                window = null;
                for (int i = 0; i < materialCount; i++) held[i] = inventory.getLong(materials[i]);
                int remaining = 0;
                for (var task : indexedTasks) if (task.remaining > 0) tasks.set(remaining++, task);
                tasks.size(remaining);
                remainingTasks = remaining;
                // A window is a compound event. Re-anchor both eligibility and task membership exactly.
                wakeups.reset();
                pass++;
                previous = -1;
                return null;
            }
            if (taskIndex < indexedTasks.length) {
                var task = indexedTasks[taskIndex++];
                int id = seeds.componentId(task.pattern);
                if (id < 0 || component >= 0 && id != component) return false;
                component = id;
                flow(task);
                return null;
            }
            if (held == null) {
                materialCount = flowIndex.keys.size();
                materials = flowIndex.keys.elements();
                held = new long[materialCount];
                for (int i = 0; i < materialCount; i++) held[i] = inventory.getLong(materials[i]);
                wakeups = new StaticWakeups(materialCount);
            }
            if (pass >= maximumPasses) return false;
            if (previous < 0) {
                if (remainingTasks == 0) {
                    storeStaticInventory(materials, held);
                    return true;
                }
                passOrder = new ObjectArrayList<>();
            }
            int next = wakeups.takeAfter(previous);
            if (next >= 0) {
                int i = previous = next;
                var task = indexedTasks[i];
                if (task.remaining == 0) return null;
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
                if (!runnable) return null;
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
                // A long single sweep has no observed repeating schedule to accelerate.
                repeated |= task.remaining > 1 && lastExecution[i] > 0 && pass + 1 - lastExecution[i] < HISTORY;
                lastExecution[i] = pass + 1;
                passOrder.add(task.step(crafts));
                return null;
            }
            if (passOrder.isEmpty()) return false;
            addDispatchBatch(new CraftingDispatchOrder.Batch(passOrder, 1, true));
            recentPasses.add(new ReplayPass(passOrder, patternIds));
            if (recentPasses.size() > HISTORY) recentPasses.removeFirst();
            if (repeated && pass + 1 >= nextWindow) {
                repeated = false;
                storeStaticInventory(materials, held);
                window = new WindowCursor();
                return null;
            } else {
                wakeups.advance();
            }
            pass++;
            previous = -1;
            return null;
        }
    }

    private void storeStaticInventory(Object[] materials, long[] held) {
        for (int i = 0; i < held.length; i++) this.inventory.put((AEKey) materials[i], held[i]);
    }

    /** Task execution and removal of completed tasks use separate positions within each pass. */
    private final class PassCursor {
        final ObjectArrayList<Task> crafted = new ObjectArrayList<>(tasks.size());
        final ObjectArrayList<Task> previousCrafted = new ObjectArrayList<>(tasks.size());
        final AEKey2LongMap.CheckedOpenHashMap previousDelta = new AEKey2LongMap.CheckedOpenHashMap(tasks.size());
        final ObjectArrayList<Task> idle = new ObjectArrayList<>();
        boolean captureWindow, exact, filtering;
        WindowCursor window;
        int pass, taskIndex = -1, taskCount, remaining;

        PassCursor(boolean recordRequiredStock) {
            independentCycleBatches = !conservative;
            captureWindow = recordDispatchOrder;
            // Stock trimming is for assembler remainders. Ordinary processing plans do not need a second inventory
            // or a per-craft peak counter, including large legacy trees with processing cycles.
            if (recordRequiredStock || CollectionLoops.anyMatch(tasks, task -> task.pattern instanceof IAssemblerPattern)) {
                initialInventory = new AEKey2LongMap.CheckedOpenHashMap();
                initialInventory.putAll(inventory);
            }
            // Totals-only validation never needs replay scratch state.
            passDelta = new AEKey2LongMap.CheckedOpenHashMap(tasks.size());
            passTaken = new AEKey2LongMap.CheckedOpenHashMap(tasks.size());
            passReserve = new AEKey2LongMap.CheckedOpenHashMap();
            batchDelta = new AEKey2LongMap.CheckedOpenHashMap();
            takenKeys = new AEKey2LongMap.CheckedOpenHashMap(4);
            takenContainers = new AEKey2LongMap.CheckedOpenHashMap(1);
            taken = new Taken(takenKeys, takenContainers);
        }

        CraftingAssemblerBatch.Cursor assemblerBatch;
        Task assemblerTask;

        Boolean advance() throws InterruptedException {
            if (assemblerBatch != null) {
                var batch = assemblerBatch.advance();
                if (batch == null) return null;
                var task = assemblerTask;
                assemblerBatch = null;
                assemblerTask = null;
                if (task.consumed == null) {
                    task.consumed = KeyCounter.checked();
                    addEncodedInputs(task, task.consumed, task.total - task.remaining);
                    if (inputAllocations == null) inputAllocations = new Object2ObjectOpenHashMap<>();
                    inputAllocations.put(task.pattern, task.consumed);
                }
                task.consumed.addAll(batch.consumed);
                batch.peak.forEach(CraftingCpuReplay.this::require);
                batch.delta.forEach((key, amount) -> {
                    index(key);
                    inventory.addTo(key, amount);
                });
                if (!batch.returned.isEmpty())
                    remainderAllocations.computeIfAbsent(task.pattern, p -> KeyCounter.checked())
                                             .addAll(batch.returned);
                task.remaining -= batch.crafts;
                exact = false;
                return null;
            }
            if (window != null) {
                if (window.advance()) window = null;
                return null;
            }
            if (filtering) {
                if (taskIndex < taskCount) {
                    var task = (Task) taskElements[taskIndex++];
                    if (task.remaining > 0) tasks.set(remaining++, task);
                } else {
                    tasks.size(remaining);
                    taskIndex = -1;
                    filtering = false;
                    pass++;
                }
                return null;
            }
            if (pass == maximumPasses) {
                passLimitReached = true;
                return false;
            }
            if (taskIndex < 0) {
                if (recordDispatchOrder || captureWindow) passOrder = new ObjectArrayList<>();
                crafted.clear();
                idle.clear();
                passDelta.clear();
                passTaken.clear();
                passReserve.clear();
                passRequired.clear();
                exact = true;
                taskIndex = 0;
                taskCount = tasks.size();
                return null;
            }
            if (taskIndex < taskCount) {
                var task = ((Task) taskElements[taskIndex++]);
                if (task.remaining <= 0) return null;
                var taken = takeOnce(task);
                if (taken == null) {
                    if (task.idlePrefix == null) task.idlePrefix = new AEKey2LongMap.CheckedOpenHashMap();
                    task.idlePrefix.clear();
                    for (var input : task.inputs) {
                        var options = idleCandidates(input);
                        Object[] optionElements = options.elements();
                        for (int optionIndex = 0, optionCount = options.size(); optionIndex < optionCount; optionIndex++) {
                            var option = (GenericStack) optionElements[optionIndex];
                            task.idlePrefix.put(option.what(), passDelta.getLong(option.what()));
                        }
                    }
                    idle.add(task);
                    return null;
                }
                apply(task, taken);
                exactCertificate &= taken.exact && task.lastAssemblerResult == null;
                long before = task.remaining;
                task.remaining--;
                crafted.add(task);
                boolean sameGrid = task.lastAssemblerResult == null ? taken.exact
                    : task.previousAssemblerResult != null
                    && task.lastAssemblerResult.inputs().equals(task.previousAssemblerResult.inputs());
                task.previousAssemblerResult = task.lastAssemblerResult;
                exact &= sameGrid && !repeatIndependentCycle(task, taken);
                if (recordDispatchOrder || captureWindow) passOrder.add(task.step(before - task.remaining));
                if (taskCount == 1 && task.lastAssemblerResult != null) {
                    var next = task.remaining > 0 ? task.assemblerSimulation.select(view(task), false, task.remaining) : null;
                    if (next != null) {
                        assemblerBatch = new CraftingAssemblerBatch.Cursor(task.assemblerSimulation, next, view(task), task.remaining);
                        assemblerTask = task;
                    }
                }
                return null;
            }
            if (crafted.isEmpty()) {
                return idle.isEmpty();
            }
            if (recordDispatchOrder) addDispatchBatch(new CraftingDispatchOrder.Batch(passOrder, 1, true));
            if (exact && crafted.equals(previousCrafted) && passDelta.equals(previousDelta)) {
                repeatPass(crafted, idle);
            }
            if (captureWindow && exactCertificate) {
                var cyclicSteps = new ObjectArrayList<CraftingDispatchOrder.Step>();
                Object[] stepElements = passOrder.elements();
                for (int stepIndex = 0, stepCount = passOrder.size(); stepIndex < stepCount; stepIndex++) {
                    var step = (CraftingDispatchOrder.Step) stepElements[stepIndex];
                    if (seeds.isCyclicPattern(step.pattern())) cyclicSteps.add(step);
                }
                recentPasses.add(new ReplayPass(cyclicSteps, patternIds));
                if (recentPasses.size() > HISTORY) recentPasses.removeFirst();
                if ((pass & 7) == 7) window = new WindowCursor();
            } else recentPasses.clear();
            previousCrafted.clear();
            previousCrafted.addAll(crafted);
            previousDelta.clear();
            previousDelta.putAll(passDelta);
            filtering = true;
            taskIndex = remaining = 0;
            return null;
        }
    }

    /**
     * A component containing just this recipe cannot wait on another member to return its seed. The same holds for
     * a recipe that returns every input itself, even if other recipes share its catalyst. Finish its available
     * sequential crafts in one arithmetic step; consumers outside the component already preserve its seed. This
     * avoids billions of alternating grow/consume passes, without allocating a schedule or assuming instant CPU IO.
     */
    private boolean repeatIndependentCycle(Task task, Taken taken) {
        if (!this.independentCycleBatches || !taken.exact || task.remaining <= 0 || task.pattern instanceof IAssemblerPattern)
            return false;
        for (var input : task.inputs) {
            if (input.match() == IPatternDetails.IInput.Match.FUZZY || candidates(input).size() != 1) return false;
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
                var options = idleCandidates(input);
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
            if (task.consumed != null) {
                if (task.lastAssemblerResult != null) {
                    for (var input : task.lastAssemblerResult.consumed()) {
                        task.consumed.add(input.getKey(), KeyAmounts.multiply(input.getKey(), input.getLongValue(), repeats));
                    }
                } else {
                    addEncodedInputs(task, task.consumed, repeats);
                }
            }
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
            if (task.lastReturns == null) task.lastReturns = KeyCounter.checked();
            task.lastReturns.clear();
            taken.containers.forEachEntry(task.lastReturns::add);
        } else if (task.lastReturns != null) task.lastReturns.clear();
        // Store only deviations from encoded inputs, aggregated per recipe/key. Fixed-input plans need no trace,
        // and repeated passes add a count rather than one allocation record per craft.
        if (!taken.exact && task.consumed == null) {
            task.consumed = KeyCounter.checked();
            addEncodedInputs(task, task.consumed, task.total - task.remaining);
            if (this.inputAllocations == null) this.inputAllocations = new Object2ObjectOpenHashMap<>();
            this.inputAllocations.put(task.pattern, task.consumed);
        }
        taken.keys.forEachEntry((key, amount) -> {
            if (task.consumed != null) task.consumed.add(key, amount);
            this.passReserve.put(key, Math.max(this.passReserve.getLong(key), reserved(task, key)));
            applyTaken(key, amount);
        });
        taken.containers.forEachEntry(this::applyContainer);
        for (int i = 0, iLimit = task.outputCount; i < iLimit; i++) {
            var output = ((GenericStack) task.outputs[i]);
            this.inventory.addTo(output.what(), output.amount());
            this.passDelta.addTo(output.what(), output.amount());
        }
    }

    private void repeatRemainders(Task task, long repeats) {
        if (task.lastReturns == null || task.lastReturns.isEmpty()) return;
        var returned = this.remainderAllocations.get(task.pattern);
        task.lastReturns.forEach((key, count) -> returned.add(key, KeyAmounts.multiply(key, count, repeats)));
    }

    private void applyTaken(AEKey key, long amount) {
        require(key, amount);
        this.passRequired.set(key, Math.max(this.passRequired.get(key),
            KeyAmounts.subtract(key, amount, this.passDelta.getLong(key))));
        this.inventory.addTo(key, -amount);
        this.passDelta.addTo(key, -amount);
        this.passTaken.addTo(key, amount);
    }

    private void require(AEKey key, long amount) {
        if (this.initialInventory == null) return;
        long fromInitial = KeyAmounts.add(key, amount,
            KeyAmounts.subtract(key, this.initialInventory.getLong(key), this.inventory.getLong(key)));
        this.required.set(key, Math.max(this.required.get(key), fromInitial));
    }

    private void applyContainer(AEKey key, long amount) {
        index(key);
        this.inventory.addTo(key, amount);
        this.passDelta.addTo(key, amount);
    }

    // What one craft takes from the current inventory, or null when it cannot run
    private @Nullable Taken takeOnce(Task task) {
        var pattern = task.pattern;
        if (pattern instanceof IAssemblerPattern && CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> takeOnce(task));
        }
        var keys = this.takenKeys;
        var containers = this.takenContainers;
        keys.clear();
        containers.clear();
        if (pattern instanceof IAssemblerPattern assembler) {
            if (task.assemblerSimulation == null)
                task.assemblerSimulation = this.calculation.assemblerSimulation(assembler);
            var result = task.assemblerSimulation.select(view(task), false, task.remaining);
            if (result == null) return null;
            task.lastAssemblerResult = result;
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
                keys.clear();
                containers.clear();
                boolean feasible = CraftingCalculation.runOnMainThread(() ->
                    ae2.crafting.execution.CraftingCpuHelper.simulateInputs(inputs, view(task),
                        calculation.getLevel(), keys, containers));
                if (!feasible) return null;
                exact = false;
                break;
            }
        }
        this.taken.exact = exact;
        return this.taken;
    }

    private ICraftingInventory view(Task task) {
        if (task.view == null) task.view = new ICraftingInventory() {
            public void insert(AEKey key, long amount, Actionable mode) {
                throw new UnsupportedOperationException();
            }

            public long extract(AEKey key, long amount, Actionable mode) {
                if (mode != Actionable.SIMULATE) throw new UnsupportedOperationException();
                return Math.clamp(inventory.getLong(key) - reserved(task, key), 0, amount);
            }

            public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                MatchingMetrics.group();
                var group = keysByGroup.get(key.getPrimaryKey());
                return group == null ? List.of() : group;
            }
        };
        return task.view;
    }

    // What each planned craft that cannot run lacks for one craft, on the first possible stack of each short input
    private KeyCounter shortages() {
        var result = KeyCounter.checked();
        var reserved = this.takenKeys;
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            if (task.remaining <= 0) continue;
            if (task.assemblerSimulation != null) {
                var choice = task.assemblerSimulation.select(view(task), true, task.remaining);
                if (choice != null) {
                    choice.consumed().forEach((key, amount) -> {
                        long shortage = amount - view(task).extract(key, amount, Actionable.SIMULATE);
                        if (shortage > 0) result.add(key, shortage);
                    });
                    continue;
                }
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
        return result;
    }

    /** Only a failed allocation needs the full set of keys that could wake the task on a later pass. */
    private ObjectArrayList<GenericStack> idleCandidates(IPatternDetails.IInput input) {
        if (input.match() != IPatternDetails.IInput.Match.FUZZY) return candidates(input);
        var cached = idleCandidates.get(input);
        if (cached != null) return cached;
        var options = new ObjectArrayList<GenericStack>();
        for (var stack : InputMatching.candidates(input, key -> {
            MatchingMetrics.group();
            var group = keysByGroup.get(key.getPrimaryKey());
            return group == null ? List.of() : group;
        })) {
            MatchingMetrics.check();
            if (CraftingCalculation.runOnMainThread(() -> input.isValid(stack.what(), level))) options.add(stack);
        }
        idleCandidates.put(input, options);
        return options;
    }

    /** Replay bounds and diagnostics use the same declared order as actual extraction. */
    private ObjectArrayList<GenericStack> candidates(IPatternDetails.IInput input) {
        return candidates.computeIfAbsent(input, slot -> new ObjectArrayList<>(InputMatching.declared(input)));
    }

    private static final class WindowGroup {
    }

    private static final class ReplayPass {
        final ObjectArrayList<CraftingDispatchOrder.Step> steps;
        final Object2ObjectMap<Object, WindowSummary[]> summaries = new Object2ObjectOpenHashMap<>();
        final int[] patterns;

        ReplayPass(ObjectArrayList<CraftingDispatchOrder.Step> steps, Reference2IntMap<IPatternDetails> ids) {
            this.steps = steps;
            int size = steps.size();
            patterns = new int[size];
            Object[] elements = steps.elements();
            for (int i = 0; i < size; i++)
                patterns[i] = ids.getInt(((CraftingDispatchOrder.Step) elements[i]).pattern());
        }
    }

    private record WindowSummary(WindowCounts counts, @Nullable CraftingFlow flow) {}

    private record WindowCounts(int[] ids, long[] amounts) {
        static WindowCounts merge(WindowCounts a, WindowCounts b) {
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

            void add(int id, long amount) {
                if (stamps[id] != epoch) {
                    stamps[id] = epoch;
                    touched[size++] = id;
                    values[id] = 0;
                }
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
        CraftingAssemblerSimulation.Result lastAssemblerResult;
        CraftingAssemblerSimulation.Result previousAssemblerResult;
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

        void reset() {
            Arrays.fill(current, 0);
            Arrays.fill(following, 0);
            for (int i = 0; i < indexedTasks.length; i++)
                if (indexedTasks[i].remaining > 0) current[i >>> 6] |= 1L << i;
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
