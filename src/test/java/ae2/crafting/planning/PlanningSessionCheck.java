package ae2.crafting.planning;

import ae2.crafting.planning.PlanningSession.Choice;
import ae2.crafting.planning.PlanningSession.Demand;
import ae2.crafting.planning.PlanningSession.Ingredient;
import ae2.crafting.planning.PlanningSession.Mode;
import ae2.crafting.planning.PlanningSession.Recipe;
import ae2.crafting.planning.PlanningSession.State;
import ae2.crafting.planning.PlanningSession.Step;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Independent of game bootstrap so the stack can be checked with a deliberately small JVM stack. */
public final class PlanningSessionCheck {
    private static Ingredient<String> input(String key, long amount) {
        return new Ingredient<>(List.of(new Choice<>(key, 1, null)), amount);
    }

    @SafeVarargs
    private static Recipe<String, String> recipe(String id, String key, long amount, Ingredient<String>... inputs) {
        return new Recipe<>(id, List.of(inputs), List.of(new Choice<>(key, amount, null)));
    }

    private static PlanningSession<String, String> session(Map<String, Long> stock, boolean fallback) {
        var a = recipe("A", "A", 1, input("B", 2), input("C", 1));
        var routes = Map.of("A", fallback ? List.of(a, recipe("alt", "A", 1, input("X", 1))) : List.of(a),
            "B", List.of(recipe("B", "B", 1, input("D", 3))),
            "C", List.of(recipe("C", "C", 1, input("D", 2), input("E", 1))));
        return new PlanningSession<>(stock, List.of(new Demand<>("A", 10, Mode.PRODUCE)),
            (key, left, parent, slot) -> routes.getOrDefault(key, List.of()), Set.of(), false, 100000);
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    @org.junit.jupiter.api.Test
    void planningInvariants() {
        main(new String[0]);
    }

    @org.junit.jupiter.api.Test
    void sharedStockAndProtectedRoot() {
        var targets = List.of(new Demand<>("A", 3, Mode.FILL_TO), new Demand<>("B", 1, Mode.PRODUCE));
        var recipes = Map.of("A", List.of(recipe("a", "A", 1, input("X", 1))),
            "B", List.of(recipe("b", "B", 1, input("X", 1))));
        var vm = new PlanningSession<String, String>(Map.of("A", 2L, "X", 1L), targets,
            (key, n, p, slot) -> recipes.getOrDefault(key, List.of()), Set.of(), false, 1000);
        check(vm.step(1000) == State.MISSING);
        var plan = vm.result();
        check(plan.used().equals(Map.of("X", 1L)));
        check(plan.missing().equals(Map.of("X", 1L)));
        check(plan.protectedStock().equals(Map.of("A", 2L)));
        check(plan.delivered().equals(Map.of("A", 1L, "B", 1L)));
    }

    @org.junit.jupiter.api.Test
    void zeroDemandAndExhaustionHaveDistinctTerminalStates() {
        for (long stock : List.of(0L, 1L)) {
            var vm = new PlanningSession<String, String>(Map.of("X", stock),
                List.of(new Demand<>("X", 1, Mode.FILL_TO)), (k, n, p, s) -> List.of(), Set.of(), false, 1);
            State expected = stock == 0 ? State.BUDGET_EXHAUSTED : State.SATISFIED;
            check(vm.step(10) == expected);
            check(vm.step(10) == expected);
        }
    }

    @org.junit.jupiter.api.Test
    void seededGrowthUsesNetYieldAndKeepsSeed() {
        var grow = recipe("grow", "A", 2, input("A", 1), input("B", 1));
        for (long seed : List.of(0L, 1L)) {
            var vm = new PlanningSession<String, String>(Map.of("A", seed, "B", 10L),
                List.of(new Demand<>("A", 10, Mode.PRODUCE)),
                (key, n, p, slot) -> key.equals("A") ? List.of(grow) : List.of(), Set.of(), false, 1000);
            State state;
            do { state = vm.step(1); } while (state == State.YIELDED);
            check(state == (seed == 0 ? State.MISSING : State.READY));
            check(vm.result().steps().equals(List.of(new Step<>("grow", 10))));
            check(vm.result().used().get("B") == 10);
            check(vm.result().remaining().get("A") == 1);
            if (seed == 0) check(vm.result().missing().equals(Map.of("A", 1L)));
        }
    }

    @org.junit.jupiter.api.Test
    void retryEarlierSlotBeforeExpandingVariants() {
        for (boolean explicit : List.of(true, false)) {
            int[] loads = {0};
            var a = new Choice<>("a", 1, "container");
            var b = new Choice<>("b", 1, null);
            var slot = new Ingredient<>(explicit ? List.of(a, b) : List.of(a), 1, () -> {
                loads[0]++;
                return List.of(new PlanningSession.StockChoice<>(b, 1)).iterator();
            });
            var make = recipe("make", "out", 1, slot, input("a", 1));
            var vm = new PlanningSession<String, String>(explicit ? Map.of("a", 1L, "b", 1L) : Map.of("a", 1L),
                List.of(new Demand<>("out", 1, Mode.PRODUCE)),
                (key, n, p, s) -> key.equals("out") ? List.of(make) : List.of(), Set.of(), false, 1000);
            while (vm.step(1) == State.YIELDED) continue;
            check(vm.result().used().equals(Map.of("a", 1L, "b", 1L)));
            check(vm.result().missing().isEmpty() && !vm.result().remaining().containsKey("container"));
            check(loads[0] == (explicit ? 0 : 1));
        }
    }

    @org.junit.jupiter.api.Test
    void localRetriesOnlyAfterDeferredSupply() {
        var options = new Ingredient<>(List.of(new Choice<>("x", 1, null), new Choice<>("y", 1, null)), 1);
        var route = recipe("make", "target", 1, options);
        for (boolean supplied : List.of(false, true)) {
            int[] probes = {0};
            var vm = new PlanningSession<String, String>(Map.of(), List.of(new Demand<>("target", 1, Mode.PRODUCE)),
                (key, left, parent, slot) -> {
                    if (key.equals("target")) return List.of(route);
                    if (key.equals("x")) probes[0]++;
                    return List.of();
                }, supplied ? Set.of("y") : Set.of(), false, 1000);
            vm.constrainInternalShortages(Map.of());
            while (vm.step(1) == State.YIELDED) continue;
            check(probes[0] == (supplied ? 2 : 1));
            check(vm.result().emitted().equals(supplied ? Map.of("y", 1L) : Map.of()));
            check(vm.result().missing().equals(supplied ? Map.of() : Map.of("target", 1L)));
        }
    }

    @org.junit.jupiter.api.Test
    void nestedByproductDemandSurvivesSingleInstructionSlices() {
        var parent = recipe("parent", "result", 1, input("first", 1), input("second", 6));
        var child = new Recipe<>("child", List.of(input("raw", 1)),
            List.of(new Choice<>("first", 1, null), new Choice<>("second", 2, null)));
        var routes = Map.of("result", List.of(parent), "first", List.of(child), "second", List.of(child));
        for (int slice : List.of(1, 1000)) {
            var vm = new PlanningSession<String, String>(Map.of("raw", 3L),
                List.of(new Demand<>("result", 1, Mode.PRODUCE)),
                (key, left, pattern, slot) -> routes.getOrDefault(key, List.of()), Set.of(), false, 1000);
            vm.constrainInternalShortages(Map.of());
            while (vm.step(slice) == State.YIELDED) continue;
            check(vm.result().steps().equals(List.of(new Step<>("child", 3), new Step<>("parent", 1))));
            check(vm.result().used().equals(Map.of("raw", 3L)));
        }
    }

    public static void main(String[] args) {
        var stock = Map.of("B", 5L, "D", 100L, "E", 10L);
        var vm = session(stock, false);
        check(vm.step(10000) == State.READY);
        var result = vm.result();
        check(result.used().equals(Map.of("B", 5L, "D", 65L, "E", 10L)));
        check(result.remaining().get("D") == 35);
        check(result.steps().equals(List.of(new Step<>("B", 15), new Step<>("C", 10), new Step<>("A", 10))));
        for (int i = 1; i <= vm.operations(); i++) {
            var sliced = session(stock, false);
            while (sliced.step(i) == State.YIELDED) continue;
            check(result.equals(sliced.result()));
        }
        var retry = session(Map.of("B", 5L, "D", 100L, "X", 10L), true);
        check(retry.step(10000) == State.READY);
        check(retry.result().used().equals(Map.of("X", 10L)));
        check(retry.result().steps().equals(List.of(new Step<>("alt", 10))));
        var cancelled = session(stock, false);
        cancelled.step(20);
        cancelled.cancel();
        check(cancelled.step(1) == State.CANCELLED);
        var fill = new Demand<>("A", 1000, Mode.FILL_TO);
        check(fill.required(300) == 700);
        var cycle = recipe("grow", "A", 2, input("A", 1));
        for (long seed : List.of(0L, 1L)) {
            var growth = new PlanningSession<String, String>(Map.of("A", seed),
                List.of(new Demand<>("A", 1, Mode.PRODUCE)), (k, n, p, s) -> List.of(cycle), Set.of(), false, 500);
            check(growth.step(500) == (seed == 0 ? State.MISSING : State.READY));
        }
        var deep = new PlanningSession<String, String>(Map.of("0", 1L),
            List.of(new Demand<>("20000", 1, Mode.PRODUCE)),
            (k, n, p, s) -> List.of(recipe(k, k, 1, input(Integer.toString(Integer.parseInt(k) - 1), 1))),
            Set.of(), false, 1000000);
        while (deep.step(23) == State.YIELDED) continue;
        check(deep.result().steps().size() == 20000);
        System.out.println("depth=" + deep.peakDepth() + " operations=" + deep.operations()
            + " safe points=" + vm.operations() + " rollback=" + retry.rollbacks());
    }
}
