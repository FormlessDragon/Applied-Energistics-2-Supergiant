package ae2.crafting.matching;

import ae2.api.crafting.IPatternDetails.IInput;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.crafting.CraftingCalculation;
import ae2.crafting.inv.CraftingSimulationState;
import ae2.crafting.planning.PlanningSession.Choice;
import ae2.crafting.planning.PlanningSession.Ingredient;
import ae2.crafting.planning.PlanningSession.StockChoice;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/** Bind the candidate source to the request. Only recipe callbacks require the world thread. */
public final class PlanningInputs {
    private PlanningInputs() {}

    public static Ingredient<AEKey> capture(IInput input, List<Choice<AEKey>> choices, boolean dynamic,
                                             World world, NetworkCraftingSimulationState inventory) {
        if (!dynamic) return new Ingredient<>(choices, input.getMultiplier());
        return new Ingredient<>(choices, input.getMultiplier(), new Deferred(() ->
            validate(input, world, InputMatching.candidates(input, inventory::findFuzzyTemplates),
                inventory::getAvailableAmount)));
    }

    /** Local recipes bind their deferred inventory only after all declarations have been captured. */
    public static final class Local {
        private final IInput input;
        private final InputMatching.Declarations declarations;
        private final List<Choice<AEKey>> choices = new ArrayList<>();
        private HashSet<GenericStack> seen;

        public Local(IInput input) {
            this.input = input;
            declarations = new InputMatching.Declarations(input);
        }

        public boolean empty() { return choices.isEmpty() && !declarations.hasNext(); }

        public Ingredient<AEKey> advance(World world, CraftingSimulationState parent, Map<AEKey, Long> stock) {
            if (!declarations.hasNext()) return null;
            var stack = declarations.advance();
            if (choices.isEmpty() && declarations.hasNext()) seen = new HashSet<>();
            if (stack != null && (seen == null || seen.add(stack))) choices.add(choice(input, stack));
            if (declarations.hasNext()) return null;
            if (input.match() != IInput.Match.FUZZY) return new Ingredient<>(choices, input.getMultiplier());
            return new Ingredient<>(choices, input.getMultiplier(), new Deferred(() ->
                validate(input, world, InputMatching.candidates(input, parent::findFuzzyTemplates),
                    key -> stock.computeIfAbsent(key, parent::getAvailableAmount))));
        }
    }

    public static Choice<AEKey> choice(IInput input, GenericStack stack) {
        return new Choice<>(stack.what(), stack.amount(), input.getRemainingKey(stack.what()));
    }

    private static Iterator<StockChoice<AEKey>> validate(IInput input, World world, Iterable<GenericStack> stacks,
                                                         ToLongFunction<AEKey> stock) {
        var declared = new HashSet<>(InputMatching.declared(input));
        var cursor = stacks.iterator();
        return new Iterator<>() {
            StockChoice<AEKey> next;

            @Override public boolean hasNext() {
                while (next == null && cursor.hasNext()) {
                    var stack = cursor.next();
                    if (declared.contains(stack)) continue;
                    MatchingMetrics.check();
                    var option = CraftingCalculation.runOnMainThread(() ->
                        input.isValid(stack.what(), world) ? choice(input, stack) : null);
                    if (option != null) next = new StockChoice<>(option, stock.applyAsLong(stack.what()));
                }
                return next != null;
            }

            @Override public StockChoice<AEKey> next() {
                if (!hasNext()) throw new NoSuchElementException();
                var result = next;
                next = null;
                return result;
            }
        };
    }

    /** Each branch replays the validated prefix and advances the shared source only on a cache miss. */
    private static final class Deferred implements Supplier<Iterator<StockChoice<AEKey>>> {
        private final Supplier<Iterator<StockChoice<AEKey>>> source;
        private final List<StockChoice<AEKey>> choices = new ArrayList<>();
        private Iterator<StockChoice<AEKey>> cursor;

        Deferred(Supplier<Iterator<StockChoice<AEKey>>> source) { this.source = source; }

        @Override public Iterator<StockChoice<AEKey>> get() {
            if (cursor == null) cursor = source.get();
            return new Iterator<>() {
                int index;
                @Override public boolean hasNext() {
                    return index < choices.size() || cursor.hasNext();
                }

                @Override public StockChoice<AEKey> next() {
                    if (index == choices.size()) choices.add(cursor.next());
                    return choices.get(index++);
                }
            };
        }
    }
}
