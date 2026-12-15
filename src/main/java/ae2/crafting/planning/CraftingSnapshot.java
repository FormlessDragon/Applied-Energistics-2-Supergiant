package ae2.crafting.planning;

import ae2.crafting.matching.InputMatching;
import ae2.crafting.matching.PlanningInputs;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGrid;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.ICraftingSimulationRequester;
import ae2.api.networking.crafting.PlanningPolicy;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.crafting.planning.PlanningSession.Choice;
import ae2.crafting.planning.PlanningSession.Demand;
import ae2.crafting.planning.PlanningSession.Ingredient;
import ae2.crafting.planning.PlanningSession.Recipe;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Captures reachable recipes and legal substitutions while access to the world is still permitted. */
public final class CraftingSnapshot {
    private final World world;
    private final ae2.api.networking.crafting.ICraftingService service;
    private final ae2.crafting.inv.NetworkCraftingSimulationState inventory;
    private final PlanningPolicy.Limits limits;
    private final ae2.api.networking.crafting.CraftingRoute route;
    private final CalculationStrategy strategy;
    private final PlanningPolicy policy;
    private final Map<AEKey, Long> stock = new HashMap<>();
    private final Map<AEKey, List<IPatternDetails>> temporary = new HashMap<>();
    private final ArrayList<Material> materials = new ArrayList<>();
    private int nextMaterial;
    private Material current;
    private boolean exactGraph = true;
    private final List<Demand<AEKey>> demands = new ArrayList<>();
    private Map<IPatternDetails, Recipe<AEKey, IPatternDetails>> recipes = new IdentityHashMap<>();
    private final Map<AEKey, List<IPatternDetails>> patterns =
        new it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap<>();
    private final HashSet<AEKey> emitters = new HashSet<>();
    private java.util.Iterator<IPatternDetails> cursor = java.util.Collections.emptyIterator();
    private java.util.Iterator<IPatternDetails> extras = java.util.Collections.emptyIterator();
    private List<IPatternDetails> candidates;
    private PatternCursor patternCursor;
    private java.util.Iterator<AEKey> balances;
    private long remaining;
    private long operations;
    private boolean complete;
    private boolean transferred;
    private boolean reusable = true;
    private boolean graph;
    private ArrayList<IPatternDetails> deferred = new ArrayList<>();
    private int materialized;
    private final PlanningPolicy.Selector selector;

    private final List<Shape> shapes = new ArrayList<>();
    private Index previous;
    private int recipeIndex, inputIndex;

    /** An indexed DAG may reuse its dependency table after every non-static slot has been checked. */
    public static final class Index {
        private final List<Shape> shapes;

        private Index(CraftingSnapshot snapshot) {
            shapes = snapshot.shapes;
        }

        public boolean immutable() { return shapes.isEmpty(); }
    }

    private record Shape(IPatternDetails source, GenericStack output, GenericStack[] inputs, long[] multipliers) {
        boolean matches(IPatternDetails.IInput[] slots, int index, World world) {
            if (index == inputs.length) {
                var outputs = source.getOutputs();
                return slots.length == index && outputs.size() == 1 && (output == outputs.getFirst() || output.equals(outputs.getFirst()));
            }
            if (slots.length != inputs.length) return false;
            var slot = slots[index];
            var options = slot.possibleInputs();
            var expected = inputs[index];
            ae2.crafting.matching.MatchingMetrics.check();
            return slot.match() == IPatternDetails.IInput.Match.EXACT && options.length == 1
                && (expected == options[0] || expected.equals(options[0])) && multipliers[index] == slot.getMultiplier()
                && slot.getRemainingKey(expected.what()) == null && slot.isValid(expected.what(), world);
        }
    }

    public Index index() {
        if (!complete || !reusable || !graph || !emitters.isEmpty()) return null;
        return new Index(this);
    }

    public void validate(Index index) { previous = index; }

    public boolean reusedIndex() { return previous != null && complete; }

    public Object inventoryGeneration() { return inventory.generation(); }

    public boolean hasTemporaryPatterns() { return !temporary.isEmpty(); }

    public CraftingSnapshot(World world, IGrid grid, ICraftingSimulationRequester requester,
            List<GenericStack> targets, CalculationStrategy strategy, PlanningPolicy policy) {
        this.world = world;
        this.strategy = strategy;
        this.policy = policy;
        remaining = policy.operationBudget();
        inventory = new ae2.crafting.inv.NetworkCraftingSimulationState(grid.getStorageService().getCachedInventory());
        var root = targets.getFirst().what();
        long held = requester.protectedAmount();
        if (held < 0 || held > 0 && held > grid.getStorageService().getCachedInventory().get(root)) throw new IllegalStateException("Stale fill baseline");
        inventory.protect(root, held);
        service = grid.getCraftingService();
        limits = service instanceof ae2.me.service.CraftingService nativeService
            ? nativeService.planningLimits() : PlanningPolicy.Limits.DEFAULT;
        for (var pattern : requester.getAdditionalPatterns()) {
            for (var output : pattern.getOutputs()) {
                temporary.computeIfAbsent(output.what(), ignored -> new ArrayList<>()).add(pattern);
            }
        }
        route = requester.getRoute();
        selector = policy.selector();
        graph = targets.size() == 1 && selector == PlanningPolicy.Selector.IDENTITY;
        for (var path : route.choices().keySet()) if (path.size() > 1) graph = false;
        for (var target : targets) {
            enqueue(target.what());
            demands.add(new Demand<>(target.what(), target.amount(), PlanningSession.Mode.PRODUCE));
        }
    }

    /** The candidate table also tracks queued keys, including those currently being captured. */
    private Material enqueue(AEKey key) {
        var existing = patterns.get(key);
        if (existing != null) return (Material) existing;
        var material = new Material(key, materials.size());
        patterns.put(key, material);
        materials.add(material);
        return material;
    }

    /** Candidate order and material identity are fixed before handoff. No quantities belong to this table. */
    public static final class Material extends java.util.AbstractList<IPatternDetails> implements java.util.RandomAccess {
        private final AEKey key;
        private final int id;
        private List<IPatternDetails> sources = List.of();
        private Shape shape;
        private int[] dependencies;

        private Material(AEKey key, int id) {
            this.key = key;
            this.id = id;
        }

        @Override public int size() { return sources.size(); }
        @Override public IPatternDetails get(int index) { return sources.get(index); }
        public AEKey key() { return key; }
        public int id() { return id; }
        public GenericStack output() { return shape.output; }
        public int slots() { return dependencies.length; }
        public int dependency(int index) { return dependencies[index]; }
        public long unit(int index) { return shape.inputs[index].amount(); }
        public long multiplier(int index) { return shape.multipliers[index]; }

        /** Compare only the captured values, never live provider callbacks. */
        public boolean sameHeader(Material other) {
            return key.equals(other.key) && (isEmpty() ? other.isEmpty()
                : !other.isEmpty() && getFirst() == other.getFirst() && output().equals(other.output())
                    && slots() == other.slots());
        }

        public boolean sameSlot(Material other, int slot) {
            return dependency(slot) == other.dependency(slot) && unit(slot) == other.unit(slot)
                && multiplier(slot) == other.multiplier(slot);
        }
    }

    public long operations() { return operations; }

    public boolean advance(int micros, java.util.function.BooleanSupplier cancelled) {
        long deadline = System.nanoTime() + micros * 1000L;
        int slice = Math.min(limits.sliceOperations(), Math.max(1, policy.sliceOperations()));
        if (previous != null) {
            IPatternDetails.IInput[] slots = null;
            do {
                if (cancelled.getAsBoolean()) return false;
                if (recipeIndex == previous.shapes.size()) {
                    return complete = true;
                }
                if (remaining-- <= 0) throw new ae2.crafting.CraftingRequests.BudgetExceeded();
                operations++;
                var shape = previous.shapes.get(recipeIndex);
                if (slots == null) slots = shape.source.getInputs();
                if (!shape.matches(slots, inputIndex, world)) {
                    previous = null;
                    if (service instanceof ae2.me.service.CraftingService nativeService)
                        nativeService.takeCachedGraph(demands.getFirst().key());
                } else if (inputIndex++ == shape.inputs.length) {
                    inputIndex = 0;
                    recipeIndex++;
                    slots = null;
                }
                if (previous == null) return false;
            } while (--slice > 0 && System.nanoTime() < deadline);
            return false;
        }
        do {
            if (cancelled.getAsBoolean()) return false;
            if (balances != null) {
                if (balances.hasNext()) {
                    if (remaining-- <= 0) throw new ae2.crafting.CraftingRequests.BudgetExceeded();
                    operations++;
                    captureBalance(balances.next());
                    continue;
                }
                balances = null;
            }
            if (patternCursor == null && !cursor.hasNext() && !extras.hasNext()) {
                if (current != null) {
                    current.sources = candidates;
                    if (!candidates.isEmpty() && (candidates.size() != 1 || current.shape == null)) exactGraph = false;
                    current = null;
                }
                if (nextMaterial == materials.size() && (graph || materialized == deferred.size())) return complete = true;
            }
            if (remaining-- <= 0) throw new ae2.crafting.CraftingRequests.BudgetExceeded();
            operations++;
            if (patternCursor != null) {
                if (patternCursor.advance()) patternCursor = null;
                continue;
            }
            if (cursor.hasNext() || extras.hasNext()) {
                var pattern = cursor.hasNext() ? cursor.next() : extras.next();
                if (!limits.substitutions() && !limits.permits(
                        ae2.helpers.patternprovider.PseudoPatternDetails.unwrap(pattern))) continue;
                if (candidates.isEmpty()) {
                    candidates = List.of(pattern);
                } else {
                    if (candidates.size() == 1) candidates = new ArrayList<>(candidates);
                    candidates.add(pattern);
                }
                if (graph && pattern instanceof IPatternDetails.DemandAware) {
                    graph = false;
                    balances = patterns.keySet().iterator();
                }
                if (!recipes.containsKey(pattern)) {
                    recipes.put(pattern, null);
                    boolean fixed = graph && !(pattern instanceof ae2.api.crafting.IAssemblerPattern)
                        && !ae2.helpers.patternprovider.PseudoPatternDetails.isPseudo(pattern);
                    reusable &= fixed;
                    if (candidates.size() > 1) reusable = false;
                    if (fixed) deferred.add(pattern);
                    patternCursor = new PatternCursor(pattern, fixed);
                }
                continue;
            }
            // A demand-aware source requires the stack planner, including the already visited prefix.
            if (nextMaterial == materials.size()) {
                patternCursor = new PatternCursor(deferred.get(materialized++), false);
                continue;
            }
            var material = materials.get(nextMaterial);
            var key = material.key;
            if (service instanceof ae2.me.service.CraftingService nativeService
                && !nativeService.prepareCandidates(key)) continue;
            nextMaterial++;
            if (!graph) captureBalance(key);
            if (service.canEmitFor(key)) emitters.add(key);
            current = material;
            candidates = List.of();
            cursor = service.getCraftingFor(key).iterator();
            extras = temporary.getOrDefault(key, List.of()).iterator();
        } while (--slice > 0 && System.nanoTime() < deadline);
        return false;
    }

    // Graph settlement reads only actual withdrawals. Stack planning needs the whole reachable prefix.
    private void captureBalance(AEKey key) {
        long available = inventory.getAvailableAmount(key);
        if (available > 0) stock.put(key, available);
    }

    /** One declared choice or output at a time keeps large ore dictionaries interruptible. */
    private final class PatternCursor {
        final IPatternDetails pattern;
        final IPatternDetails.IInput[] slots;
        final List<Ingredient<AEKey>> inputs;
        int index;
        Shape shape;
        final List<Choice<AEKey>> outputs;
        final java.util.Iterator<GenericStack> products;
        InputMatching.Declarations declared;
        List<Choice<AEKey>> choices;
        HashSet<GenericStack> seen;
        boolean dynamic;

        PatternCursor(IPatternDetails pattern, boolean dependenciesOnly) {
            this.pattern = pattern;
            slots = pattern.getInputs();
            if (dependenciesOnly && (reusable || exactGraph)) {
                var outputs = pattern.getOutputs();
                if (outputs.size() != 1 || !outputs.getFirst().what().equals(current.key) || outputs.getFirst().amount() <= 0) {
                    reusable = exactGraph = false;
                } else {
                    shape = new Shape(pattern, outputs.getFirst(), new GenericStack[slots.length], new long[slots.length]);
                    if (reusable && !pattern.supportsStaticExecution()) shapes.add(shape);
                    current.shape = shape;
                    current.dependencies = new int[slots.length];
                }
            }
            inputs = dependenciesOnly ? null : new ArrayList<>(slots.length);
            outputs = dependenciesOnly ? null : new ArrayList<>();
            products = dependenciesOnly ? null : pattern.getOutputs().iterator();
        }

        boolean advance() {
            // The graph consumes provider patterns directly and needs only their reachable keys.
            if (inputs == null) {
                if (index == slots.length) return true;
                var slot = slots[index];
                if (declared == null) {
                    if (slot.match() == IPatternDetails.IInput.Match.EXACT) {
                        var options = slot.possibleInputs();
                        if (options.length == 0) { reusable = exactGraph = false; return true; }
                        var dependency = enqueue(options[0].what());
                        if (shape != null) {
                            shape.inputs[index] = options[0];
                            shape.multipliers[index] = slot.getMultiplier();
                            current.dependencies[index] = dependency.id;
                            if (options.length != 1 || options[0].amount() <= 0 || shape.multipliers[index] <= 0
                                || slot.getRemainingKey(options[0].what()) != null) reusable = exactGraph = false;
                        }
                        return ++index == slots.length;
                    }
                    reusable = exactGraph = false;
                    declared = new InputMatching.Declarations(slot);
                    if (!declared.hasNext()) return true;
                }
                var candidate = declared.advance();
                if (candidate != null) {
                    if (slot.getRemainingKey(candidate.what()) != null) reusable = false;
                    enqueue(candidate.what());
                }
                if (!declared.hasNext()) {
                    declared = null;
                    index++;
                }
                return index == slots.length;
            }
            if (inputs.size() < slots.length) {
                var slot = slots[inputs.size()];
                if (declared == null) {
                    reusable &= slot.match() == IPatternDetails.IInput.Match.EXACT;
                    declared = new InputMatching.Declarations(slot);
                    if (!declared.hasNext()) return true;
                    choices = new ArrayList<>();
                    seen = null;
                    dynamic = false;
                }
                var stack = declared.advance();
                if (choices.isEmpty() && declared.hasNext()) seen = new HashSet<>();
                if (stack != null && (seen == null || seen.add(stack))) {
                    choices.add(PlanningInputs.choice(slot, stack));
                    dynamic |= InputMatching.dynamic(slot, stack.what());
                    enqueue(stack.what());
                }
                if (!declared.hasNext()) {
                    inputs.add(PlanningInputs.capture(slot, choices, dynamic, world, inventory));
                    declared = null;
                }
                return false;
            }
            if (products.hasNext()) {
                var stack = products.next();
                outputs.add(new Choice<>(stack.what(), stack.amount(), null));
                if (products.hasNext()) return false;
            }
            recipes.put(pattern, new Recipe<>(pattern, inputs, outputs));
            return true;
        }
    }

    public PlanningSession<AEKey, IPatternDetails> session(ae2.crafting.CraftingCalculation calculation) {
        if (!complete || transferred || reusedIndex()) throw new IllegalStateException("Snapshot not available");
        transferred = true;

        var session = new PlanningSession<AEKey, IPatternDetails>(stock, demands, (key, remaining, parent, slot) -> {
            var raw = patterns.getOrDefault(key, List.of());
            var ordered = selector.select(key, remaining, parent, slot, raw);
            var result = new ArrayList<Recipe<AEKey, IPatternDetails>>();
            var allowed = new IdentityHashMap<IPatternDetails, Boolean>();
            for (var pattern : raw) allowed.put(pattern, true);
            for (var pattern : ordered) {
                var sourceRecipe = recipes.get(pattern);
                if (allowed.remove(pattern) == null) {
                    throw new IllegalArgumentException("Unknown source");
                }
                if (sourceRecipe == null) continue;
                var selectedRecipe = sourceRecipe;
                if (pattern instanceof IPatternDetails.DemandAware scalable) {
                    var derived = scalable.forDemand(key, remaining);
                    if (derived != pattern) {
                        if (IPatternDetails.sourceOf(derived) != pattern) {
                            throw new IllegalStateException("Wrong source");
                        }
                        selectedRecipe = specialize(derived, sourceRecipe);
                    }
                }
                result.add(selectedRecipe);
            }
            return result;
        }, emitters, strategy == CalculationStrategy.CRAFT_LESS, remaining);
        session.bind(route.choices(), route.locked(), IPatternDetails::sourceOf);
        session.limitCycles(limits.cycles());
        // Only a closed, context-independent component can share the graph's single balance per key.
        if (graph) {
            // The graph owns the candidate table exclusively after handoff.
            recipes = null;
            deferred = null;
            var root = demands.getFirst().key();
            var choice = route.choices().get(List.of(root));
            if (choice != null) {
                var candidates = new ArrayList<>(patterns.get(root));
                boolean visible = candidates.removeIf(candidate -> candidate == choice);
                if (route.locked() && !visible) throw new IllegalStateException("Locked source unavailable");
                if (route.locked()) candidates.clear();
                if (visible) candidates.addFirst(choice);
                patterns.put(root, List.copyOf(candidates));
            }
            if (exactGraph && emitters.isEmpty() && choice == null && !materials.getFirst().isEmpty()) {
                calculation.bindMaterials(java.util.Collections.unmodifiableList(materials));
            }
            var supplies = java.util.Set.copyOf(emitters);
            session.compile(() -> {
                long budget = session.remainingOperations();
                try {
                    return calculation.advanceComponent(patterns, supplies, budget);
                } finally {
                    session.chargeComponent(budget - calculation.unspentOperations());
                }
            }, inventory::getAvailableAmount);
        }
        return session;
    }

    /** Reuse captured substitutions. Only counts may change when a request scales a recipe. */
    private static Recipe<AEKey, IPatternDetails> specialize(IPatternDetails pattern,
                                                            Recipe<AEKey, IPatternDetails> source) {
        var inputs = new ArrayList<Ingredient<AEKey>>();
        var slots = pattern.getInputs();
        if (slots.length != source.inputs().size()) throw new IllegalStateException("Changed slot count");
        for (int index = 0; index < slots.length; index++) {
            var original = source.inputs().get(index);
            var options = slots[index].possibleInputs();
            if (options.length != original.options().size()) throw new IllegalStateException("Changed choices");
            var choices = new ArrayList<Choice<AEKey>>();
            for (int i = 0; i < options.length; i++) {
                var previous = original.options().get(i);
                if (!options[i].what().equals(previous.key())) throw new IllegalStateException("Changed input");
                choices.add(new Choice<>(previous.key(), options[i].amount(), previous.remainder()));
            }
            inputs.add(new Ingredient<>(choices, slots[index].getMultiplier(), original.variants()));
        }
        var outputs = new ArrayList<Choice<AEKey>>();
        for (var output : pattern.getOutputs()) outputs.add(new Choice<>(output.what(), output.amount(), null));
        return new Recipe<>(pattern, inputs, outputs);
    }
}
