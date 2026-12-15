package ae2.crafting.planning;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Iterator;
import java.util.function.Supplier;
import java.util.Map;
import java.util.Set;

/** A single writer advances the stack. Only immutable recipes and counters cross the worker boundary. */
public final class PlanningSession<K, P> {
    public enum State { YIELDED, READY, MISSING, SATISFIED, BUDGET_EXHAUSTED, CANCELLED }
    public enum Mode { PRODUCE, FILL_TO }
    public record Demand<K>(K key, long amount, Mode mode) {
        public Demand {
            if (amount <= 0) throw new IllegalArgumentException("Non-positive demand");
        }
        public long required(long stock) {
            return mode == Mode.PRODUCE ? amount : Math.max(0, amount - Math.max(0, stock));
        }
    }
    public record Choice<K>(K key, long amount, K remainder) {
        public Choice {
            if (amount <= 0) throw new IllegalArgumentException("Non-positive quantity");
        }
    }
    public record StockChoice<K>(Choice<K> choice, long stock) {}
    public record Ingredient<K>(List<Choice<K>> options, long count, Supplier<Iterator<StockChoice<K>>> variants) {
        public Ingredient(List<Choice<K>> options, long count) {
            this(options, count, null);
        }
        public boolean fixed() { return variants == null && options.size() == 1; }

        public Ingredient {
            options = List.copyOf(options);
            if (options.isEmpty() || count <= 0) throw new IllegalArgumentException("Invalid ingredient");
        }
    }
    public record Recipe<K, P>(P pattern, List<Ingredient<K>> inputs, List<Choice<K>> outputs, long runs) {
        public Recipe(P pattern, List<Ingredient<K>> inputs, List<Choice<K>> outputs) {
            this(pattern, inputs, outputs, 1);
        }
        public Recipe {
            if (runs <= 0) throw new IllegalArgumentException("Empty batch");
            inputs = List.copyOf(inputs);
            outputs = List.copyOf(outputs);
        }
    }
    public record Step<P>(P pattern, long times) {}
    public record Result<K, P>(Map<K, Long> used, Map<K, Long> emitted, Map<K, Long> missing,
                               Map<K, Long> remaining, List<Step<P>> steps, Map<K, Long> delivered,
                               Map<K, Long> protectedStock, boolean alternatives) {}
    public interface Candidates<K, P> {
        List<Recipe<K, P>> select(K key, long remaining, P parent, int slot);
    }

    private final class Branch {
        final Map<K, Branch> children = new HashMap<>();
        P source;
    }

    private final Branch rootBranch = new Branch();
    private boolean locked;
    private java.util.function.UnaryOperator<P> sourceOf;
    private boolean followsRoute = true;

    void bind(Map<List<K>, P> paths, boolean locked, java.util.function.UnaryOperator<P> sourceOf) {
        this.locked = locked;
        this.sourceOf = sourceOf;
        paths.forEach((path, source) -> {
            var node = rootBranch;
            for (var key : path) node = node.children.computeIfAbsent(key, ignored -> new Branch());
            node.source = source;
        });
    }

    public boolean followsRoute() { return followsRoute; }

    /** An isolated component can settle a demand in one transaction, including its seed reservations. */
    public record Component<K, P>(Map<K, Long> used, Map<K, Long> emitted, Map<K, Long> missing,
                                   List<Step<P>> steps, long delivered, boolean alternatives) {}
    @FunctionalInterface
    interface GraphProgram<K, P> {
        /** Returns the settlement only when the current graph has completed. */
        Component<K, P> advance();
    }

    private GraphProgram<K, P> component;
    private GraphFrame activeGraph;
    private java.util.function.ToLongFunction<K> balance;

    void compile(GraphProgram<K, P> component, java.util.function.ToLongFunction<K> balance) {
        this.balance = balance;
        this.component = component;
    }

    private final class GraphFrame extends Frame {
        final DemandFrame demand;

        GraphFrame(DemandFrame demand) { this.demand = demand; }

        Component<K, P> result;
        Iterator<Map.Entry<K, Long>> withdrawals, supplies, shortages;
        Iterator<Step<P>> dispatch;

        @Override void advance() {
            if (result == null) {
                result = component.advance();
                if (result != null) {
                    withdrawals = result.used.entrySet().iterator();
                    supplies = result.emitted.entrySet().iterator();
                    shortages = result.missing.entrySet().iterator();
                    dispatch = result.steps.iterator();
                }
                return;
            }
            if (withdrawals.hasNext()) {
                var entry = withdrawals.next();
                var key = entry.getKey();
                initial.computeIfAbsent(key, balance::applyAsLong);
                change(initial, key, -entry.getValue());
                change(used, key, entry.getValue());
                return;
            }
            if (supplies.hasNext()) {
                var entry = supplies.next();
                emitted.put(entry.getKey(), entry.getValue());
                return;
            }
            if (shortages.hasNext()) {
                var entry = shortages.next();
                missing.put(entry.getKey(), entry.getValue());
                return;
            }
            if (dispatch.hasNext()) {
                steps.add(dispatch.next());
                return;
            }
            activeGraph = null;
            alternatives = result.alternatives;
            demand.left -= result.delivered;
            finish(true);
            demand.complete(true);
        }
    }

    private final Candidates<K, P> candidates;
    private final Set<K> emitters;
    private final Map<K, Long> initial;
    private final Map<K, Long> protectedStock = new HashMap<>();
    private final Map<K, Long> used = new HashMap<>();
    private final Map<K, Long> emitted = new HashMap<>();
    private final Map<K, Long> missing = new HashMap<>();
    private final Map<K, Long> delivered = new LinkedHashMap<>();
    private final Map<K, Long> surplus = new HashMap<>();
    private final Set<K> active = new HashSet<>();
    private final List<Step<P>> steps = new ArrayList<>();
    private final List<Runnable> undo = new ArrayList<>();
    private final Deque<Frame> stack = new ArrayDeque<>();
    private final boolean craftLess;
    private boolean local;
    private Map<K, Long> capacity = Map.of();
    public void constrainInternalShortages(Map<K, Long> capacity) {
        this.capacity = Map.copyOf(capacity);
        local = true;
    }
    private long budget;
    private volatile boolean cancelled;
    private State state = State.YIELDED;
    private boolean cycles = true;
    public void limitCycles(boolean enabled) { cycles = enabled; }

    private boolean success;
    private boolean alternatives;
    private long operations;
    private int peakDepth;
    private long attempts;
    private long rollbacks;

    public PlanningSession(Map<K, Long> inventory, List<Demand<K>> targets, Candidates<K, P> candidates,
                           Set<K> emitters, boolean craftLess, long budget) {
        this.candidates = candidates;
        this.emitters = Set.copyOf(emitters);
        this.initial = new HashMap<>(inventory);
        this.craftLess = craftLess;
        this.budget = budget;
        var production = new LinkedHashMap<K, Long>();
        var fill = new LinkedHashMap<K, Long>();
        for (var target : targets) {
            production.putIfAbsent(target.key, 0L);
            if (target.mode == Mode.PRODUCE) production.merge(target.key, target.amount, Math::addExact);
            else fill.merge(target.key, target.amount, Math::max);
        }
        fill.forEach((key, quantity) -> {
            long held = Math.min(quantity, initial.getOrDefault(key, 0L));
            protectedStock.put(key, held);
            initial.merge(key, -held, Math::addExact);
            production.merge(key, quantity - held, Math::addExact);
        });
        production.forEach((key, quantity) -> {
            if (quantity > 0) stack.addLast(new DemandFrame(key, quantity, true, null, -1, false));
        });
        if (stack.isEmpty()) state = State.SATISFIED;
    }

    public void cancel() { cancelled = true; }
    public long operations() { return operations; }

    long remainingOperations() { return budget; }

    void chargeComponent(long count) {
        if (count < 0 || count > budget) throw new IllegalArgumentException("Invalid component charge");
        budget -= count;
        operations += count;
    }
    public int peakDepth() { return peakDepth; }
    public long attempts() { return attempts; }
    public long rollbacks() { return rollbacks; }

    public synchronized State step(int slice) {
        long start = operations;
        while (state == State.YIELDED && operations - start < slice) {
            if (cancelled || budget <= 0) {
                // All speculative data is private, so abandoning a session never writes through to the snapshot.
                state = cancelled ? State.CANCELLED : State.BUDGET_EXHAUSTED;
                break;
            }
            budget--;
            operations++;
            // The graph frame owns the top of the stack until settlement. Keep the same per-step budget.
            var graph = activeGraph;
            if (graph != null) {
                graph.advance();
                while (activeGraph != null && operations - start < slice && budget > 0 && !cancelled) {
                    budget--;
                    operations++;
                    graph.advance();
                }
            } else {
                peakDepth = Math.max(peakDepth, stack.size());
                stack.element().advance();
            }
            if (stack.isEmpty()) state = missing.isEmpty() ? State.READY : State.MISSING;
        }
        return state;
    }

    /** Terminal ledgers cannot be mutated by later steps. Publication only needs the dispatch view. */
    public record Dispatch<K, P>(Map<K, Long> used, Map<K, Long> emitted, Map<K, Long> missing,
                                 List<Step<P>> steps, Map<K, Long> delivered, boolean alternatives) {}

    public Dispatch<K, P> dispatch() {
        if (state != State.READY && state != State.MISSING) throw new IllegalStateException(state.name());
        return new Dispatch<>(java.util.Collections.unmodifiableMap(used), java.util.Collections.unmodifiableMap(emitted),
            java.util.Collections.unmodifiableMap(missing), java.util.Collections.unmodifiableList(steps),
            java.util.Collections.unmodifiableMap(delivered), alternatives);
    }

    public long publicationBudget() {
        if (state != State.READY && state != State.MISSING) throw new IllegalStateException(state.name());
        return budget;
    }

    public void chargePublication(long count) {
        if (count <= 0 || count > publicationBudget()) throw new IllegalArgumentException("Invalid publication charge");
        chargeComponent(count);
    }

    public Result<K, P> result() {
        if (state != State.READY && state != State.MISSING && state != State.SATISFIED)
            throw new IllegalStateException(state.name());
        var remaining = new HashMap<>(initial);
        surplus.forEach((k, n) -> remaining.merge(k, n, Math::addExact));
        protectedStock.forEach((k, n) -> remaining.merge(k, n, Math::addExact));
        return new Result<>(Map.copyOf(used), Map.copyOf(emitted), Map.copyOf(missing), Map.copyOf(remaining),
            List.copyOf(steps), java.util.Collections.unmodifiableMap(new LinkedHashMap<>(delivered)), Map.copyOf(protectedStock), alternatives);
    }

    private void change(Map<K, Long> map, K key, long delta) {
        if (delta == 0) return;
        Long old = map.get(key);
        long next = Math.addExact(old == null ? 0 : old, delta);
        if (next < 0) throw new IllegalStateException("Negative balance");
        undo.add(() -> {
            if (old == null) map.remove(key);
            else map.put(key, old);
        });
        map.put(key, next);
    }

    private long reserve(K key, long quantity) {
        long produced = Math.min(quantity, surplus.getOrDefault(key, 0L));
        change(surplus, key, -produced);
        long stock = Math.min(quantity - produced, initial.getOrDefault(key, 0L));
        change(initial, key, -stock);
        change(used, key, stock);
        return quantity - produced - stock;
    }

    private abstract class Frame {
        abstract void advance();
        void finish(boolean accepted) {
            stack.pop();
            success = accepted;
        }
        boolean rollback(int mark) {
            if (undo.size() == mark) return false;
            undo.removeLast().run();
            return undo.size() > mark;
        }
    }

    private enum DemandPhase { TAKE, SELECT, FILTER, TRY, WAIT, REVERT }
    private final class DemandFrame extends Frame {
        final K key;
        final long requested;
        final boolean root;
        Branch branch;
        final P parent;
        PatternFrame parentFrame;
        final int slot;
        boolean diagnostic;
        boolean entered;
        boolean deferSupply;
        long left;
        long batch;
        long reservedSeed;
        int index;
        int mark;
        List<Recipe<K, P>> routes;
        DemandPhase phase = DemandPhase.TAKE;
        List<Recipe<K, P>> filtered;
        int inputIndex, optionIndex;

        private void filterNext() {
            var recipe = routes.get(index);
            boolean accept = true;
            if (!entered && inputIndex < recipe.inputs.size()) {
                var input = recipe.inputs.get(inputIndex);
                accept = !active.contains(input.options.get(optionIndex++).key);
                if (accept) {
                    if (optionIndex < input.options.size()) return;
                    optionIndex = 0;
                    if (++inputIndex < recipe.inputs.size()) return;
                }
            }
            if (accept) filtered.add(recipe);
            inputIndex = optionIndex = 0;
            if (++index == routes.size()) {
                routes = filtered;
                filtered = null;
                beginAttempts();
            }
        }

        private void beginAttempts() {
            alternatives |= routes.size() > 1;
            index = 0;
            batch = 0;
            phase = DemandPhase.TRY;
        }

        DemandFrame(K key, long quantity, boolean root, P parent, int slot, boolean diagnostic) {
            this.key = key;
            this.requested = left = quantity;
            this.root = root;
            this.parent = parent;
            this.slot = slot;
            this.diagnostic = diagnostic;
        }

        void complete(boolean accepted) {
            if (entered) active.remove(key);
            if (root && accepted) change(delivered, key, requested - left);
            finish(accepted);
        }

        @Override void advance() {
            switch (phase) {
                case TAKE -> {
                    if (root && component != null) {
                        activeGraph = new GraphFrame(this);
                        stack.push(activeGraph);
                        peakDepth = Math.max(peakDepth, stack.size());
                        return;
                    }
                    if (!root) {
                        left = reserve(key, left);
                    }
                    if (left == 0) complete(true);
                    else if (emitters.contains(key)) {
                        if (deferSupply) {
                            parentFrame.deferred = true;
                            complete(false);
                            return;
                        }
                        change(emitted, key, left);
                        left = 0;
                        complete(true);
                    } else {
                        entered = active.add(key);
                        phase = DemandPhase.SELECT;
                    }
                }
                case SELECT -> {
                    if (root) branch = rootBranch.children.get(key);
                    routes = candidates.select(key, left, parent, slot);
                    if (branch != null && branch.source != null) {
                        var selected = new ArrayList<Recipe<K, P>>();
                        for (var route : routes) {
                            if (sourceOf.apply(route.pattern) == branch.source) selected.addFirst(route);
                            else if (!locked) selected.add(route);
                        }
                        if (locked && selected.isEmpty()) throw new IllegalStateException("Locked source unavailable");
                        routes = selected;
                    }
                    if (!entered && !routes.isEmpty()) {
                        index = 0;
                        filtered = new ArrayList<>();
                        phase = DemandPhase.FILTER;
                        filterNext();
                    } else beginAttempts();
                }
                case FILTER -> filterNext();
                case TRY -> {
                    if (local && routes.size() > 1 && index >= routes.size() && !diagnostic) {
                        diagnostic = true;
                        index = 0;
                    }
                    if (index >= routes.size()) {
                        if (root && craftLess && left < requested) complete(true);
                        else if (root && local) {
                            change(missing, key, left);
                            complete(true);
                        } else if (root && !diagnostic) {
                            diagnostic = true;
                            phase = DemandPhase.SELECT;
                        } else if (diagnostic && !local) {
                            change(missing, key, left);
                            left = 0;
                            complete(true);
                        } else complete(false);
                        return;
                    }
                    mark = undo.size();
                    attempts++;
                    phase = DemandPhase.WAIT;
                    stack.push(new PatternFrame(this, routes.get(index), key, left, batch, diagnostic));
                }
                case WAIT -> {
                    if (!success) {
                        rollbacks++;
                        phase = DemandPhase.REVERT;
                        return;
                    }
                    long count = Math.min(left, surplus.getOrDefault(key, 0L) - reservedSeed);
                    if (count == 0) throw new IllegalStateException("Pattern made no progress");
                    change(surplus, key, -count);
                    left -= count;
                    if (root) undo.clear();
                    if (left == 0) complete(true);
                    else phase = DemandPhase.SELECT;
                }
                case REVERT -> {
                    if (rollback(mark)) return;
                    if (batch == 1 || diagnostic) {
                        index++;
                        batch = 0;
                    } else batch = 1;
                    phase = DemandPhase.TRY;
                }
            }
        }
    }

    /** A direct production cycle borrows one real seed and reuses it in every subsequent run. */
    private final class ComponentFrame extends Frame {
        final PatternFrame pattern;
        int slot, optionIndex, outputIndex, inputIndex, sibling;
        long seed, limit = Long.MAX_VALUE, netOutput;
        Choice<K> output;
        PatternFrame parent;

        ComponentFrame(PatternFrame pattern) {
            this.pattern = pattern;
        }

        // Local candidates are captured before the session starts. A container can be refilled only after return.
        private void constrain(Ingredient<K> ingredient, Choice<K> option, boolean feedback) {
            boolean refill = option.remainder != null && !option.key.equals(option.remainder);
            boolean fixed = ingredient.fixed() && !feedback;
            if (!refill && !fixed) return;
            boolean supplied = emitters.contains(option.key);
            boolean capped = fixed && !pattern.diagnostic && pattern.owner.routes.size() > 1
                && capacity.containsKey(option.key);
            boolean producible = !supplied && (refill || !capped)
                && !candidates.select(option.key, 1, pattern.recipe.pattern, 0).isEmpty();
            long held = initial.getOrDefault(option.key, 0L) + surplus.getOrDefault(option.key, 0L);
            if (refill && producible) limit = Math.min(limit, Math.max(1, held / option.amount / ingredient.count));
            if (!fixed || !capped && (supplied || producible)) return;
            long extra = capped ? Math.max(0, capacity.get(option.key) - emitted.getOrDefault(option.key, 0L)) : 0;
            long available = extra > Long.MAX_VALUE - held ? Long.MAX_VALUE : held + extra;
            limit = Math.min(limit, available / option.amount / ingredient.count);
        }

        @Override void advance() {
            if (slot < pattern.recipe.inputs.size()) {
                var ingredient = pattern.recipe.inputs.get(slot);
                var option = ingredient.options.get(optionIndex);
                boolean feedback = isSeed(ingredient, pattern.key);
                if (optionIndex == 0) {
                    pattern.needsAllocation |= !ingredient.fixed();
                    pattern.hasVariants |= ingredient.variants != null;
                    if (feedback) seed = Math.addExact(seed, Math.multiplyExact(ingredient.count, option.amount));
                }
                if (local && limit > 0) constrain(ingredient, option, feedback);
                if (!local || limit == 0 || ++optionIndex == ingredient.options.size()) {
                    slot++;
                    optionIndex = 0;
                }
                return;
            }
            if (parent == null) {
                long net = pattern.yield - seed;
                if (net <= 0 || (!cycles && seed > 0) || limit == 0) {
                    pattern.owner.batch = 1;
                    finish(false);
                    return;
                }
                if (pattern.times == 0) pattern.times = 1 + (pattern.quantity - 1) / net;
                pattern.times = Math.min(pattern.times, limit);
                if (local && pattern.owner.batch == 0 && pattern.owner.parent != null && seed == 0
                    && pattern.recipe.outputs.size() > 1 && pattern.owner.parentFrame != null
                    && pattern.owner.parentFrame.cursor + 1 < pattern.owner.parentFrame.recipe.inputs.size()) {
                    parent = pattern.owner.parentFrame;
                }
            }
            if (parent != null && output != null) {
                if (inputIndex < pattern.recipe.inputs.size()) {
                    var input = pattern.recipe.inputs.get(inputIndex++);
                    if (isSeed(input, output.key)) netOutput -= Math.multiplyExact(input.count, input.options.getFirst().amount);
                } else if (netOutput > 0 && sibling < parent.recipe.inputs.size()) {
                    var other = parent.recipe.inputs.get(sibling++);
                    if (isSeed(other, output.key)) {
                        long required = Math.multiplyExact(parent.times,
                            Math.multiplyExact(other.count, other.options.getFirst().amount));
                        long shortage = required - initial.getOrDefault(output.key, 0L) - surplus.getOrDefault(output.key, 0L);
                        if (shortage > 0) pattern.times = Math.max(pattern.times, 1 + (shortage - 1) / netOutput);
                    }
                } else output = null;
                return;
            }
            if (parent != null && outputIndex < pattern.recipe.outputs.size()) {
                var next = pattern.recipe.outputs.get(outputIndex++);
                if (!next.key.equals(pattern.key)) {
                    output = next;
                    netOutput = next.amount;
                    inputIndex = 0;
                    sibling = parent.cursor + 1;
                }
                return;
            }
            pattern.owner.reservedSeed = seed;
            pattern.owner.batch = pattern.times;
            pattern.recycledInputs = Math.multiplyExact(seed, pattern.times - 1);
            finish(true);
        }
    }

    private boolean isSeed(Ingredient<K> ingredient, K key) {
        if (!ingredient.fixed()) return false;
        var option = ingredient.options.getFirst();
        return key.equals(option.key) && option.remainder == null;
    }

    private enum PatternPhase { YIELD, INPUT, WAIT, OUTPUT, RETURN, COMMIT }
    private final class PatternFrame extends Frame {
        final DemandFrame owner;
        final Recipe<K, P> recipe;
        final K key;
        final long quantity;
        final boolean diagnostic;
        List<Choice<K>> returns;
        long times;
        long yield;
        long recycledInputs;
        boolean expanded;
        boolean boundary;
        boolean deferred;
        int cursor;
        PatternPhase phase = PatternPhase.YIELD;
        boolean needsAllocation;
        boolean hasVariants;

        PatternFrame(DemandFrame owner, Recipe<K, P> recipe, K key, long quantity, long times, boolean diagnostic) {
            this.owner = owner;
            this.recipe = recipe;
            this.key = key;
            this.quantity = quantity;
            this.times = times;
            this.diagnostic = diagnostic;
        }
        @Override void advance() {
            switch (phase) {
                case YIELD -> {
                    if (cursor < recipe.outputs.size()) {
                        var output = recipe.outputs.get(cursor++);
                        if (key.equals(output.key)) yield = Math.addExact(yield, output.amount);
                        if (cursor < recipe.outputs.size()) return;
                    }
                    if (yield == 0) finish(false);
                    else {
                        cursor = 0;
                        phase = PatternPhase.INPUT;
                        stack.push(new ComponentFrame(this));
                    }
                }
                case INPUT -> {
                    if (!success) finish(false);
                    else if (recipe.inputs.isEmpty()) phase = PatternPhase.OUTPUT;
                    else {
                        phase = PatternPhase.WAIT;
                        stack.push(new AlternativeFrame(this, 0));
                    }
                }
                case WAIT -> {
                    cursor = 0;
                    if (success) phase = PatternPhase.OUTPUT;
                    else if (!expanded && hasVariants) {
                        expanded = true;
                        stack.push(new AlternativeFrame(this, 0));
                    } else if (deferred && !boundary) {
                        boundary = true;
                        stack.push(new AlternativeFrame(this, 0));
                    } else finish(false);
                }
                case OUTPUT -> {
                    if (cursor < recipe.outputs.size()) {
                        var output = recipe.outputs.get(cursor++);
                        long amount = Math.multiplyExact(times, output.amount);
                        if (key.equals(output.key)) {
                            long recycled = Math.min(amount, recycledInputs);
                            amount -= recycled;
                            recycledInputs -= recycled;
                        }
                        change(surplus, output.key, amount);
                        if (cursor < recipe.outputs.size()) return;
                    }
                    phase = returns == null || returns.isEmpty() ? PatternPhase.COMMIT : PatternPhase.RETURN;
                }
                case RETURN -> {
                    var remainder = returns.removeLast();
                    change(surplus, remainder.key, remainder.amount);
                    if (returns.isEmpty()) phase = PatternPhase.COMMIT;
                }
                case COMMIT -> {
                    if (followsRoute && owner.branch != null && owner.branch.source != null
                            && sourceOf.apply(recipe.pattern) != owner.branch.source) {
                        followsRoute = false;
                        undo.add(() -> followsRoute = true);
                    }
                    steps.add(new Step<>(recipe.pattern, Math.multiplyExact(times, recipe.runs)));
                    undo.add(steps::removeLast);
                    finish(true);
                }
            }
        }
    }

    private enum OptionPhase { TRY, WAIT, SUFFIX, REVERT }

    /** Keep each reservation alive until the entire suffix has accepted its assignment. */
    private final class AlternativeFrame extends Frame {
        final PatternFrame owner;
        final Ingredient<K> input;
        final int slot;
        final long units;
        final List<Choice<K>> choices;
        Iterator<StockChoice<K>> variants;
        long attempt;
        int cursor;
        int mark;
        int returnMark;
        OptionPhase phase = OptionPhase.TRY;

        AlternativeFrame(PatternFrame owner, int slot) {
            this.owner = owner;
            this.slot = slot;
            input = owner.recipe.inputs.get(slot);
            var first = input.options.getFirst();
            boolean reusable = input.fixed() && first.key.equals(first.remainder) && first.amount == 1;
            units = reusable || isSeed(input, owner.key) ? input.count : Math.multiplyExact(input.count, owner.times);
            choices = owner.expanded && input.variants != null ? new ArrayList<>(input.options) : input.options;
        }

        AlternativeFrame(AlternativeFrame previous, long left) {
            owner = previous.owner;
            slot = previous.slot;
            input = previous.input;
            units = left;
            choices = previous.choices;
            cursor = previous.cursor;
            variants = previous.variants;
        }

        @Override void advance() {
            owner.cursor = slot;
            if (cursor == choices.size()) {
                if (owner.expanded && input.variants != null) {
                    if (variants == null) variants = input.variants.get();
                    if (variants.hasNext()) {
                        var next = variants.next();
                        initial.putIfAbsent(next.choice.key, next.stock);
                        choices.add(next.choice);
                        return;
                    }
                }
                finish(false);
                return;
            }
            var option = choices.get(cursor);
            switch (phase) {
                case TRY -> {
                    long available = Math.addExact(initial.getOrDefault(option.key, 0L),
                        surplus.getOrDefault(option.key, 0L)) / option.amount;
                    attempt = available > 0 ? Math.min(units, available) : units;
                    mark = undo.size();
                    returnMark = owner.returns == null ? 0 : owner.returns.size();
                    phase = OptionPhase.WAIT;
                    long amount = Math.multiplyExact(option.amount, attempt);
                    if (available >= attempt) {
                        reserve(option.key, amount);
                        success = true;
                        return;
                    }
                    var child = new DemandFrame(option.key, amount,
                        false, owner.recipe.pattern, slot, owner.diagnostic && cursor + 1 == choices.size());
                    child.parentFrame = owner;
                    child.deferSupply = local && !owner.boundary && owner.needsAllocation;
                    if (owner.owner.branch != null) child.branch = owner.owner.branch.children.get(option.key);
                    stack.push(child);
                }
                case WAIT -> {
                    if (!success) {
                        phase = OptionPhase.REVERT;
                        return;
                    }
                    if (option.remainder != null) {
                        if (owner.returns == null) owner.returns = new ArrayList<>();
                        owner.returns.add(new Choice<>(option.remainder, attempt, null));
                    }
                    phase = OptionPhase.SUFFIX;
                    if (attempt < units) stack.push(new AlternativeFrame(this, units - attempt));
                    else if (slot + 1 < owner.recipe.inputs.size()) stack.push(new AlternativeFrame(owner, slot + 1));
                    else finish(true);
                }
                case SUFFIX -> {
                    if (success) finish(true);
                    else {
                        rollbacks++;
                        phase = OptionPhase.REVERT;
                    }
                }
                case REVERT -> {
                    if (rollback(mark)) return;
                    if (owner.returns != null && owner.returns.size() > returnMark) {
                        owner.returns.removeLast();
                        return;
                    }
                    cursor++;
                    phase = OptionPhase.TRY;
                }
            }
        }
    }
}
