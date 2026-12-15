package ae2.crafting.display;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingService;
import ae2.me.service.CraftingService;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;

/** One server-side tree window owns all provider reads, including those of batch subplans. */
public final class TreeMachineSession {
    private final ArrayDeque<Task> pending = new ArrayDeque<>();
    private final CraftingMachines machines;
    private final ICraftingService service;
    private final long revision;

    public TreeMachineSession(ICraftingService service) {
        this.service = service;
        machines = new CraftingMachines(service);
        revision = revision();
    }

    private long revision() {
        return service instanceof CraftingService gridService ? gridService.planningRevision() : 0;
    }

    public CompletableFuture<DisplayRecipes> capture(DisplayRecipes recipes) {
        var result = new CompletableFuture<DisplayRecipes>();
        pending.add(new Task(recipes, result));
        return result;
    }

    /** Discard incomplete location data if the provider index changes while reading it. */
    public boolean advance(long budgetNanos) {
        long start = System.nanoTime();
        while (!pending.isEmpty()) {
            var task = pending.element();
            try {
                if (revision != revision()) {
                    task.result.complete(task.recipes);
                } else {
                    if (task.patterns.hasNext()) {
                        var pattern = task.patterns.next();
                        task.info.put(pattern, machines.lookup(pattern));
                    }
                    if (!task.patterns.hasNext()) {
                        task.result.complete(revision == revision() ? task.recipes.withMachines(task.info) : task.recipes);
                    }
                }
            } catch (RuntimeException failure) {
                task.result.completeExceptionally(failure);
            }
            if (task.result.isDone()) pending.remove();
            if (System.nanoTime() - start >= budgetNanos) break;
        }
        return pending.isEmpty();
    }

    private static final class Task {
        final DisplayRecipes recipes;
        final CompletableFuture<DisplayRecipes> result;
        final java.util.Iterator<IPatternDetails> patterns;
        final IdentityHashMap<IPatternDetails, CraftingMachines.MachineInfo> info = new IdentityHashMap<>();

        Task(DisplayRecipes recipes, CompletableFuture<DisplayRecipes> result) {
            this.recipes = recipes;
            this.result = result;
            patterns = recipes.patterns();
        }
    }
}
