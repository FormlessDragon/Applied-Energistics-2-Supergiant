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

import java.util.ArrayDeque;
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
    private final ArrayDeque<AEKey> queue = new ArrayDeque<>();
    private final List<Demand<AEKey>> demands = new ArrayList<>();
    private final Map<IPatternDetails, Recipe<AEKey, IPatternDetails>> recipes = new IdentityHashMap<>();
    private final Map<AEKey, List<IPatternDetails>> patterns =
        new it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap<>();
    private final HashSet<AEKey> emitters = new HashSet<>();
    private java.util.Iterator<IPatternDetails> cursor = java.util.Collections.emptyIterator();
    private java.util.Iterator<IPatternDetails> extras = java.util.Collections.emptyIterator();
    private AEKey currentKey;
    private List<IPatternDetails> candidates;
    private PatternCursor patternCursor;
    private long remaining;
    private long operations;
    private boolean complete;
    private boolean transferred;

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
        for (var target : targets) {
            queue.add(target.what());
            demands.add(new Demand<>(target.what(), target.amount(), PlanningSession.Mode.PRODUCE));
        }
    }

    public long operations() { return operations; }

    public boolean advance(int micros, java.util.function.BooleanSupplier cancelled) {
        long deadline = System.nanoTime() + micros * 1000L;
        int slice = Math.min(limits.sliceOperations(), Math.max(1, policy.sliceOperations()));
        do {
            if (cancelled.getAsBoolean()) return false;
            if (patternCursor == null && !cursor.hasNext() && !extras.hasNext()) {
                if (currentKey != null) {
                    patterns.put(currentKey, candidates.size() <= 1 ? candidates : java.util.Collections.unmodifiableList(candidates));
                    currentKey = null;
                }
                if (queue.isEmpty()) return complete = true;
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
                if (!recipes.containsKey(pattern)) patternCursor = new PatternCursor(pattern);
                continue;
            }
            var key = queue.element();
            if (patterns.containsKey(key)) {
                queue.remove();
                continue;
            }
            if (service instanceof ae2.me.service.CraftingService nativeService
                && !nativeService.prepareCandidates(key)) continue;
            queue.remove();
            long available = inventory.getAvailableAmount(key);
            if (available > 0) stock.put(key, available);
            if (service.canEmitFor(key)) emitters.add(key);
            currentKey = key;
            candidates = List.of();
            cursor = service.getCraftingFor(key).iterator();
            extras = temporary.getOrDefault(key, List.of()).iterator();
        } while (--slice > 0 && System.nanoTime() < deadline);
        return false;
    }

    /** One declared choice or output at a time keeps large ore dictionaries interruptible. */
    private final class PatternCursor {
        final IPatternDetails pattern;
        final IPatternDetails.IInput[] slots;
        final List<Ingredient<AEKey>> inputs = new ArrayList<>();
        final List<Choice<AEKey>> outputs = new ArrayList<>();
        final java.util.Iterator<GenericStack> products;
        java.util.Iterator<GenericStack> declared;
        List<Choice<AEKey>> choices;
        HashSet<GenericStack> seen;
        boolean dynamic;

        PatternCursor(IPatternDetails pattern) {
            this.pattern = pattern;
            slots = pattern.getInputs();
            products = pattern.getOutputs().iterator();
        }

        boolean advance() {
            if (inputs.size() < slots.length) {
                var slot = slots[inputs.size()];
                if (declared == null) {
                    var options = InputMatching.declared(slot);
                    if (options.isEmpty()) return true;
                    declared = options.iterator();
                    choices = new ArrayList<>();
                    seen = options.size() > 1 ? new HashSet<>() : null;
                    dynamic = false;
                }
                var stack = declared.next();
                if (seen == null || seen.add(stack)) {
                    choices.add(PlanningInputs.choice(slot, stack));
                    dynamic |= InputMatching.dynamic(slot, stack.what());
                    queue.add(stack.what());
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
        if (!complete || transferred) throw new IllegalStateException("Snapshot not available");
        transferred = true;
        var selector = policy.selector();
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
        if (demands.size() == 1 && selector == PlanningPolicy.Selector.IDENTITY && closedComponent(recipes)) {
            // The graph owns the candidate table exclusively after handoff.
            recipes.clear();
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

    private boolean closedComponent(Map<IPatternDetails, Recipe<AEKey, IPatternDetails>> recipes) {
        for (var path : route.choices().keySet()) if (path.size() > 1) return false;
        for (var pattern : recipes.keySet()) if (pattern instanceof IPatternDetails.DemandAware) return false;
        return true;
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
