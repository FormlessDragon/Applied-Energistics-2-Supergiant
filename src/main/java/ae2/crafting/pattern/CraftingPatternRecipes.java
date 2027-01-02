package ae2.crafting.pattern;

import ae2.api.stacks.AEItemKey;
import ae2.container.ContainerConstants;
import ae2.crafting.CraftingCalculation;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.TimeUnit;

/** Resolves saved crafting grids without rewriting their identity or firing crafting events during decode. */
final class CraftingPatternRecipes {
    // Recipe predicates can depend on the world. Neither the values nor the null-world sentinel retain a level.
    private static final LoadingCache<Object, CraftingPatternRecipes> WORLDS = CacheBuilder.newBuilder()
        .weakKeys().build(CacheLoader.from(ignored -> new CraftingPatternRecipes()));
    @SuppressWarnings("deprecation") // Keep compatibility with the Guava bundled with Forge 1.12.
    private final Cache<AEItemKey, Resolution> resolutions = CacheBuilder.newBuilder()
        .maximumSize(2048).expireAfterWrite(1, TimeUnit.MINUTES).build();
    private volatile @Nullable Candidates candidates;

    private record Resolution(int size, @Nullable IRecipe original, @Nullable IRecipe resolved) {
        boolean current(int size, @Nullable IRecipe original) {
            return this.size == size && this.original == original
                && (resolved == null || resolved == original || registered(resolved));
        }
    }

    static IRecipe resolve(AEItemKey definition, ResourceLocation id, ItemStack[] items, ItemStack output,
                           @Nullable World level, boolean canSubstitute) {
        var registry = ForgeRegistries.RECIPES;
        var original = registry.getValue(id);
        int size = registry.getKeys().size();
        var recipes = WORLDS.getUnchecked(level == null ? CraftingPatternRecipes.class : level);
        var result = recipes.resolutions.getIfPresent(definition);
        if (result == null || !result.current(size, original)) {
            if (CraftingCalculation.isCalculationThread()) {
                return CraftingCalculation.runOnMainThread(() -> resolve(definition, id, items, output, level, canSubstitute));
            }
            if (result != null && result.size == size) recipes.candidates = null;
            var resolved = recipes.find(original, new SavedGrid(definition, items, output, level), size, canSubstitute);
            result = new Resolution(size, original, resolved);
            recipes.resolutions.put(definition, result);
        }
        if (result.resolved == null) {
            throw new IllegalArgumentException("No matching crafting recipe for saved pattern " + id);
        }
        return result.resolved;
    }

    private @Nullable IRecipe find(@Nullable IRecipe original, SavedGrid saved, int size, boolean canSubstitute) {
        boolean possibleHook = false;
        if (original != null) {
            try {
                var hint = original.getRecipeOutput();
                boolean expected = hint.isEmpty() || AECraftingPattern.matchesOutput(saved.output, hint);
                // A custom recipe can reject the encoded examples and accept only a joint substitution,
                // or become available later. One rejected grid cannot establish that its ID was reused.
                if (expected && !RecipeGridConstraints.isStandard(original)
                    && (canSubstitute || original.isDynamic())) return original;
                var grid = saved.grid();
                if (original.matches(grid, saved.level)) {
                    if (expected) return original;
                    var actual = original.getCraftingResult(grid);
                    if (AECraftingPattern.matchesOutput(saved.output, actual)) return original;
                    possibleHook = ItemStack.areItemsEqual(saved.output, actual)
                        && saved.output.getCount() == actual.getCount();
                }
            } catch (RuntimeException | LinkageError ignored) {
                // A custom recipe may require a live server context. Leave its diagnosis to assembly.
                return original;
            }
        }

        var index = candidates;
        if (index == null || index.size != size) {
            candidates = index = new Candidates(size);
        }
        var replacement = saved.match(index.byOutput.get(saved.output.getItem()), original);
        if (replacement == null) replacement = saved.match(index.dynamic, original);
        // The original may rely on an ItemCraftedEvent to transform its output. Assembly verifies that result.
        return replacement == null && possibleHook ? original : replacement;
    }

    private static boolean registered(IRecipe recipe) {
        var id = recipe.getRegistryName();
        return id != null && ForgeRegistries.RECIPES.getValue(id) == recipe;
    }

    private record SavedGrid(AEItemKey definition, ItemStack[] items, ItemStack output, @Nullable World level) {
        @Nullable IRecipe match(@Nullable ObjectArrayList<IRecipe> recipes, @Nullable IRecipe original) {
            if (recipes == null) return null;
            Object[] entries = recipes.elements();
            for (int i = 0, size = recipes.size(); i < size; i++) {
                var candidate = (IRecipe) entries[i];
                if (candidate == original) continue;
                try {
                    // Reject other metadata/count variants of fixed recipes before copying a grid.
                    if (RecipeGridConstraints.isStandard(candidate)
                        && !AECraftingPattern.matchesOutput(output, candidate.getRecipeOutput())) continue;
                    var grid = grid();
                    if (candidate.matches(grid, level)
                        && AECraftingPattern.matchesOutput(output, candidate.getCraftingResult(grid))
                        && registered(candidate) && AECraftingPattern.acceptsSavedFluids(definition, candidate, items)) {
                        return candidate;
                    }
                } catch (RuntimeException | LinkageError ignored) {
                    // A broken third-party predicate must not hide a later working recipe.
                }
            }
            return null;
        }

        InventoryCrafting grid() {
            var grid = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);
            for (int i = 0; i < items.length; i++) {
                if (!items[i].isEmpty()) grid.setInventorySlotContents(i, items[i].copy());
            }
            return grid;
        }
    }

    // Only built after a stale ID is encountered. Preserve registry order within each output bucket.
    private static final class Candidates {
        final int size;
        final Reference2ObjectOpenHashMap<Item, ObjectArrayList<IRecipe>> byOutput = new Reference2ObjectOpenHashMap<>();
        final ObjectArrayList<IRecipe> dynamic = new ObjectArrayList<>();

        Candidates(int size) {
            this.size = size;
            for (var recipe : ForgeRegistries.RECIPES) {
                try {
                    var hint = recipe.getRecipeOutput();
                    if (!hint.isEmpty() && !recipe.isDynamic()) {
                        byOutput.computeIfAbsent(hint.getItem(), ignored -> new ObjectArrayList<>(1)).add(recipe);
                        continue;
                    }
                } catch (RuntimeException | LinkageError ignored) {
                    // No reliable preview. The actual result still has to match the saved stack.
                }
                dynamic.add(recipe);
            }
        }
    }
}
