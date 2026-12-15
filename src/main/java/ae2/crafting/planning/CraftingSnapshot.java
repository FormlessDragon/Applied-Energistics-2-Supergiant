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
import ae2.me.service.helpers.NetworkCraftingProviders;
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
    private final NetworkCraftingProviders.Candidates prepared = new NetworkCraftingProviders.Candidates();
    private List<IPatternDetails> candidates;
    private IPatternDetails single;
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

    private int sharedPages, allocatedPages;
    private long allocatedBytes, pageBytes;

    void reportPages(RequestTrace trace) {
        trace.sharedDependencyPages = sharedPages;
        trace.allocatedDependencyPages = allocatedPages;
        trace.allocatedDependencyBytes = allocatedBytes;
        trace.dependencyPageBytes = pageBytes;
    }

    private RecipeDefinitions.Builder builder = new RecipeDefinitions.Builder();
    private RecipeDefinitions previous, definitions;
    private RecipeDefinitions.Validation validation;
    private long outputAmount;

    public RecipeDefinitions index() { return complete && reusable ? definitions : null; }

    public void validate(RecipeDefinitions index) {
        previous = index;
        validation = index.new Validation();
    }

    private NetworkCraftingProviders.Publication publication;

    private boolean ownerRequired, workerRequested, mixed;

    public boolean workerRequested() { return workerRequested; }
    public boolean mixed() { return mixed; }

    public boolean ownerRequired() { return ownerRequired; }

    public boolean canPublish() { return graph && previous == null && temporary.isEmpty(); }

    public void bind(NetworkCraftingProviders.Publication publication) {
        if (!canPublish() || nextMaterial != 0) throw new IllegalStateException("Capture already started");
        this.publication = publication;
    }

    public boolean reusedIndex() { return previous != null && complete; }

    public Object inventoryGeneration() { return inventory.generation(); }

    public boolean hasTemporaryPatterns() { return !temporary.isEmpty(); }

    public CraftingSnapshot(World world, IGrid grid, ICraftingSimulationRequester requester,
            List<GenericStack> targets, CalculationStrategy strategy, PlanningPolicy policy,
            ae2.api.stacks.KeyCounter.Snapshot groups, long held) {
        this.world = world;
        this.strategy = strategy;
        remaining = policy.operationBudget();
        inventory = new ae2.crafting.inv.NetworkCraftingSimulationState(groups);
        var root = targets.getFirst().what();
        if (held < 0 || held > 0 && held > groups.get(root)) throw new IllegalStateException("Stale fill baseline");
        inventory.protect(root, held);
        service = grid.getCraftingService();
        limits = service instanceof ae2.me.service.CraftingService nativeService
            ? nativeService.planningLimits() : PlanningPolicy.Limits.DEFAULT;
        additional = List.copyOf(requester.getAdditionalPatterns()).iterator();
        route = requester.getRoute();
        paths = route.choices().keySet().iterator();
        selector = policy.selector();
        graph = targets.size() == 1 && selector == PlanningPolicy.Selector.IDENTITY;
        requested = targets.iterator();
    }

    private final java.util.Iterator<IPatternDetails> additional;
    private final java.util.Iterator<List<AEKey>> paths;
    private final java.util.Iterator<GenericStack> requested;
    private IPatternDetails extra;
    private java.util.Iterator<GenericStack> outputsPending = java.util.Collections.emptyIterator();

    /** Consume request-owned input before deciding eligibility for shared definitions. */
    public boolean prepare(PlanningSlice slice) {
        while (outputsPending.hasNext() || additional.hasNext()) {
            if (!slice.take()) return false;
            if (outputsPending.hasNext()) {
                temporary.computeIfAbsent(outputsPending.next().what(), ignored -> new ArrayList<>()).add(extra);
            } else {
                extra = additional.next();
                outputsPending = extra.getOutputs().iterator();
            }
        }
        while (graph && paths.hasNext()) {
            if (!slice.take()) return false;
            if (paths.next().size() > 1) graph = false;
        }
        while (requested.hasNext()) {
            if (!slice.take()) return false;
            var target = requested.next();
            enqueue(target.what());
            demands.add(new Demand<>(target.what(), target.amount(), PlanningSession.Mode.PRODUCE));
        }
        return true;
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
    private static final class Material extends java.util.AbstractList<IPatternDetails> implements java.util.RandomAccess {
        private final AEKey key;
        private final int id;
        private List<IPatternDetails> sources = List.of();
        private int lastOwner = -1;

        private Material(AEKey key, int id) {
            this.key = key;
            this.id = id;
        }

        @Override public int size() { return sources.size(); }
        @Override public IPatternDetails get(int index) { return sources.get(index); }
    }

    public long operations() { return operations; }

    private long validationOperations;
    private int validationPauses;

    public long validationOperations() { return validationOperations; }
    public int validationPauses() { return validationPauses; }

    private SnapshotTrace.Step nextStep() {
        if (balances != null) return SnapshotTrace.Step.BALANCE;
        if (patternCursor != null) return SnapshotTrace.Step.INPUT;
        if (single != null || cursor.hasNext() || extras.hasNext()) return SnapshotTrace.Step.PATTERN;
        return SnapshotTrace.Step.MATERIAL;
    }

    public boolean advance(PlanningSlice slice) {
        return advance(slice, false);
    }

    public boolean advance(PlanningSlice slice, boolean worker) {
        ownerRequired = workerRequested = false;
        if (previous != null) {
            while (!validation.complete()) {
                if (!slice.take()) {
                    validation.pause();
                    validationPauses++;
                    return false;
                }
                if (remaining-- <= 0) throw new ae2.crafting.CraftingRequests.BudgetExceeded();
                operations++;
                slice.label(SnapshotTrace.Step.VALIDATE);
                validationOperations++;
                if (!validation.advance(world)) {
                    previous = null;
                    validation = null;
                    break;
                }
            }
            if (previous != null) {
                definitions = previous;
                return complete = true;
            }
        }
        while (slice.take(nextStep())) {
            if (balances != null) {
                if (balances.hasNext()) {
                    if (remaining-- <= 0) throw new ae2.crafting.CraftingRequests.BudgetExceeded();
                    operations++;
                    slice.label(SnapshotTrace.Step.BALANCE);
                    captureBalance(balances.next());
                    continue;
                }
                balances = null;
            }
            if (patternCursor == null && single == null && !cursor.hasNext() && !extras.hasNext()) {
                if (current != null) {
                    current.sources = candidates;
                    if (candidates.size() > 1 || !candidates.isEmpty() && outputAmount == 0) exactGraph = false;
                    if (graph && exactGraph) builder.finishMaterial(current.key,
                        candidates.isEmpty() ? null : candidates.getFirst(), outputAmount);
                    outputAmount = 0;
                    current = null;
                }
                if (nextMaterial == materials.size() && (graph || materialized == deferred.size())) {
                    if (graph && exactGraph && temporary.isEmpty() && emitters.isEmpty() && route.choices().isEmpty() && !materials.getFirst().isEmpty())
                        definitions = builder.seal(patterns);
                    projection = null;
                    sharedPages = builder.sharedPages();
                    allocatedPages = builder.allocatedPages();
                    allocatedBytes = builder.allocatedBytes();
                    pageBytes = builder.pageBytes();
                    builder = null;
                    return complete = true;
                }
            }
            if (remaining-- <= 0) throw new ae2.crafting.CraftingRequests.BudgetExceeded();
            operations++;
            if (patternCursor != null) {
                slice.label(SnapshotTrace.Step.INPUT);
                if (patternCursor.advance()) patternCursor = null;
                continue;
            }
            if (single != null || cursor.hasNext() || extras.hasNext()) {
                slice.label(SnapshotTrace.Step.PATTERN);
                var pattern = single != null ? single : cursor.hasNext() ? cursor.next() : extras.next();
                single = null;
                if (!limits.substitutions() && !limits.permits(
                        ae2.helpers.patternprovider.PseudoPatternDetails.unwrap(pattern))) continue;
                if (candidates.isEmpty()) {
                    candidates = prepared.patterns != null && prepared.patterns.size() == 1
                        && prepared.patterns.getFirst() == pattern ? prepared.patterns : List.of(pattern);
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
                slice.label(SnapshotTrace.Step.PATTERN);
                patternCursor = new PatternCursor(deferred.get(materialized++), false);
                continue;
            }
            var material = materials.get(nextMaterial);
            var key = material.key;
            slice.label(SnapshotTrace.Step.MATERIAL);
            if (publication != null || service instanceof ae2.me.service.CraftingService) {
                boolean published = graph && publication != null && publication.read(key, prepared);
                if (worker && !published || !worker && published && !prepared.patterns.isEmpty()) {
                    ownerRequired = worker;
                    workerRequested = !worker;
                    mixed = true;
                    operations--;
                    remaining++;
                    return false;
                }
                if (!published && !((ae2.me.service.CraftingService) service).prepareCandidates(key, prepared)) continue;
                if (prepared.emitter) emitters.add(key);
                // A published single producer needs neither a candidate iterator nor a copied list.
                if (prepared.patterns.size() == 1) single = prepared.patterns.getFirst();
                else if (!prepared.patterns.isEmpty()) cursor = prepared.patterns.iterator();
            } else {
                if (service.canEmitFor(key)) emitters.add(key);
                cursor = service.getCraftingFor(key).iterator();
            }
            nextMaterial++;
            if (!graph) captureBalance(key);
            current = material;
            candidates = List.of();
            if (!temporary.isEmpty()) extras = temporary.getOrDefault(key, List.of()).iterator();
        }
        return false;
    }

    // Graph settlement reads only actual withdrawals. Stack planning needs the whole reachable prefix.
    private void captureBalance(AEKey key) {
        long available = inventory.getAvailableAmount(key);
        if (available > 0) stock.put(key, available);
    }

    private it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<Material> projection;

    /** One declared choice or output at a time keeps large ore dictionaries interruptible. */
    private final class PatternCursor {
        final IPatternDetails pattern;
        final IPatternDetails.IInput[] slots;
        final StaticRecipe shared;
        StaticRecipe.Builder capturing;
        final List<Ingredient<AEKey>> inputs;
        int index;
        final List<Choice<AEKey>> outputs;
        final java.util.Iterator<GenericStack> products;
        InputMatching.Declarations declared;
        List<Choice<AEKey>> choices;
        HashSet<GenericStack> seen;
        boolean dynamic;

        PatternCursor(IPatternDetails pattern, boolean dependenciesOnly) {
            this.pattern = pattern;
            shared = dependenciesOnly && exactGraph ? prepared.recipe(pattern) : null;
            if (shared != null) {
                outputAmount = shared.output().amount();
                slots = null;
                inputs = null;
                outputs = null;
                products = null;
                return;
            }
            slots = pattern.getInputs();
            if (dependenciesOnly && (reusable || exactGraph)) {
                var outputs = pattern.getOutputs();
                if (outputs.size() != 1 || !outputs.getFirst().what().equals(current.key) || outputs.getFirst().amount() <= 0) {
                    reusable = exactGraph = false;
                } else {
                    outputAmount = outputs.getFirst().amount();
                    if (exactGraph && prepared.owns(pattern) && pattern.supportsStaticExecution()) {
                        capturing = new StaticRecipe.Builder(pattern, outputs.getFirst(), slots.length, prepared.generation());
                    }
                }
            }
            inputs = dependenciesOnly ? null : new ArrayList<>(slots.length);
            outputs = dependenciesOnly ? null : new ArrayList<>();
            products = dependenciesOnly ? null : pattern.getOutputs().iterator();
        }

        private void capture(GenericStack stack, long multiplier) {
            Material dependency;
            if (shared != null || capturing != null) {
                if (projection == null) projection = new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>();
                int symbol = shared == null ? prepared.symbol(stack.what()) : shared.symbol(index);
                dependency = projection.get(symbol);
                if (dependency == null) {
                    dependency = enqueue(stack.what());
                    projection.put(symbol, dependency);
                }
                if (capturing != null) capturing.append(stack, multiplier, symbol);
            } else {
                dependency = enqueue(stack.what());
            }
            boolean repeated = dependency.lastOwner == current.id;
            if (shared != null || capturing != null) builder.dependency(dependency.id, repeated, shared);
            else builder.input(dependency.id, stack, multiplier, repeated);
            dependency.lastOwner = current.id;
        }

        private boolean finishSlot() {
            if (index < slots.length) return false;
            if (capturing != null && exactGraph) {
                var recipe = capturing.seal();
                builder.share(recipe);
                prepared.publish(recipe);
            }
            return true;
        }

        boolean advance() {
            if (shared != null) {
                if (index < shared.size()) {
                    capture(shared.input(index), 1);
                    index++;
                }
                if (index < shared.size()) return false;
                builder.share(shared);
                return true;
            }
            // The graph consumes provider patterns directly and needs only their reachable keys.
            if (inputs == null) {
                if (index == slots.length) return finishSlot();
                var slot = slots[index];
                if (declared == null) {
                    if (slot.match() == IPatternDetails.IInput.Match.EXACT) {
                        var options = slot.possibleInputs();
                        if (options.length == 0) { reusable = exactGraph = false; return true; }
                        if (exactGraph) {
                            long multiplier = slot.getMultiplier();
                            if (options.length != 1 || options[0].amount() <= 0 || multiplier <= 0
                                || slot.getRemainingKey(options[0].what()) != null) {
                                reusable = exactGraph = false;
                            } else {
                                capture(options[0], multiplier);
                            }
                        }
                        if (!exactGraph) enqueue(options[0].what());
                        index++;
                        return finishSlot();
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
        if (!complete || transferred) throw new IllegalStateException("Snapshot not available");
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
            if (definitions != null) calculation.bindMaterials(definitions);
            var sources = definitions == null ? patterns : definitions.candidates;
            var supplies = java.util.Set.copyOf(emitters);
            session.compile(() -> {
                long budget = session.remainingOperations();
                try {
                    return calculation.advanceComponent(sources, supplies, budget, session.remainingSlice());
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
