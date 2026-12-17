package ae2.tile.misc;

import ae2.recipes.handlers.InscriberRecipe;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/** Shared by all inscribers for one revision of the recipe registry. */
final class InscriberRecipeIndex {
    final long revision;
    private final InscriberRecipe[] recipes;
    private final SlotIndex middle = new SlotIndex();
    private final SlotIndex plates = new SlotIndex();

    InscriberRecipeIndex(long revision, List<InscriberRecipe> recipes) {
        this.revision = revision;
        this.recipes = recipes.toArray(InscriberRecipe[]::new);
        for (int i = 0; i < this.recipes.length; i++) {
            var recipe = this.recipes[i];
            this.middle.add(i, recipe.getMiddleInput(), Ingredient.EMPTY);
            this.plates.add(i, recipe.getTopOptional(), recipe.getBottomOptional());
        }
    }

    @Nullable
    InscriberRecipe find(ItemStack input, ItemStack top, ItemStack bottom, boolean partial) {
        Candidates candidates = input.isEmpty() ? null : this.middle.get(input);
        if (!top.isEmpty()) {
            candidates = this.plates.get(top).smaller(candidates);
        }
        if (!bottom.isEmpty()) {
            candidates = this.plates.get(bottom).smaller(candidates);
        }
        if (candidates == null) {
            return null;
        }

        // Merge in registration order, including predicates whose display stacks are not exhaustive.
        int[] indexed = candidates.indexed.elements();
        int[] dynamic = candidates.dynamic.elements();
        int n = candidates.indexed.size();
        int m = candidates.dynamic.size();
        for (int i = 0, j = 0; i < n || j < m; ) {
            int id = j == m || i < n && indexed[i] < dynamic[j] ? indexed[i++] : dynamic[j++];
            var recipe = this.recipes[id];
            if (!input.isEmpty() && !recipe.getMiddleInput().apply(input)) {
                continue;
            }
            var a = recipe.getTopOptional();
            var b = recipe.getBottomOptional();
            if (matches(a, top, partial) && matches(b, bottom, partial)
                || matches(a, bottom, partial) && matches(b, top, partial)) {
                return recipe;
            }
        }
        return null;
    }

    private static boolean matches(Ingredient ingredient, ItemStack stack, boolean partial) {
        return stack.isEmpty() ? partial || ingredient == Ingredient.EMPTY
            : ingredient != Ingredient.EMPTY && ingredient.apply(stack);
    }

    private static final class SlotIndex {
        private final Reference2ObjectOpenHashMap<Item, Candidates> items = new Reference2ObjectOpenHashMap<>();
        private final IntArrayList dynamic = new IntArrayList();
        private final Candidates fallback = new Candidates(this.dynamic);

        Candidates get(ItemStack stack) {
            var candidates = this.items.get(stack.getItem());
            return candidates != null ? candidates : this.fallback;
        }

        void add(int id, Ingredient a, Ingredient b) {
            if (isDynamic(a) || isDynamic(b)) {
                this.dynamic.add(id);
            } else {
                index(id, a);
                index(id, b);
            }
        }

        private static boolean isDynamic(Ingredient ingredient) {
            return ingredient != Ingredient.EMPTY
                && (ingredient.getClass() != Ingredient.class || ingredient.getMatchingStacks().length == 0);
        }

        private void index(int id, Ingredient ingredient) {
            if (ingredient == Ingredient.EMPTY) {
                return;
            }
            for (var stack : ingredient.getMatchingStacks()) {
                var candidates = this.items.computeIfAbsent(stack.getItem(), ignored -> new Candidates(this.dynamic));
                var ids = candidates.indexed;
                if (ids.isEmpty() || ids.getInt(ids.size() - 1) != id) {
                    ids.add(id);
                }
            }
        }
    }

    private static final class Candidates {
        final IntArrayList indexed = new IntArrayList();
        final IntArrayList dynamic;

        Candidates(IntArrayList dynamic) {
            this.dynamic = dynamic;
        }

        Candidates smaller(@Nullable Candidates other) {
            return other == null || this.indexed.size() + this.dynamic.size() < other.indexed.size() + other.dynamic.size()
                ? this : other;
        }
    }
}
