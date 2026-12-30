package ae2.crafting.pattern;

import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import crafttweaker.api.minecraft.CraftTweakerMC;
import crafttweaker.mc1120.recipes.MCRecipeShaped;
import ic2.core.recipe.AdvRecipe;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.item.crafting.ShapelessRecipes;
import net.minecraftforge.oredict.ShapedOreRecipe;
import net.minecraftforge.oredict.ShapelessOreRecipe;

import java.util.List;

/** Necessary conditions only. A surviving grid still goes through the recipe, crafting events and returns. */
final class RecipeGridConstraints {
    // Keep optional classes in their own class files. Subclasses may override both matching and remainders.
    private static final String IC2_SHAPED = "ic2.core.recipe.AdvRecipe";
    private static final String CT_SHAPED = "crafttweaker.mc1120.recipes.MCRecipeShaped";

    private RecipeGridConstraints() {
    }

    static boolean mayMatch(IRecipe recipe, int slot, int occupiedIndex, AEItemKey item) {
        return switch (recipe.getClass().getName()) {
            case IC2_SHAPED -> Industrial.matches(recipe, occupiedIndex, item);
            case CT_SHAPED -> Scripted.matches(recipe, slot, item);
            default -> true;
        };
    }

    static boolean isStandard(IRecipe recipe) {
        var type = recipe.getClass();
        return type == ShapedRecipes.class || type == ShapelessRecipes.class
            || type == ShapedOreRecipe.class || type == ShapelessOreRecipe.class;
    }

    static boolean fixedReturns(IRecipe recipe, List<List<GenericStack>> choices) {
        if (!isStandard(recipe)) {
            switch (recipe.getClass().getName()) {
                case IC2_SHAPED -> {
                    if (Industrial.consumesAll(recipe)) return true;
                }
                case CT_SHAPED -> {
                    if (Scripted.transformsInputs(recipe)) return false;
                }
                default -> {
                    return false;
                }
            }
        }
        // For default Forge remainders only variable slots can change the score. A fixed tool is safe.
        var checked = new ObjectOpenHashSet<AEItemKey>();
        for (var slot : choices) {
            if (slot.size() == 1) continue;
            for (var option : slot) {
                if (!(option.what() instanceof AEItemKey item)) return false;
                if (checked.add(item) && item.getItem().hasContainerItem(item.toStack())) return false;
            }
        }
        return true;
    }

    private static final class Industrial {
        static boolean matches(IRecipe recipe, int index, AEItemKey key) {
            var shaped = (AdvRecipe) recipe;
            // IC2 checks occupied slots in scan order after testing the shifted shape mask.
            // Its JEI ingredient list can be empty or padded, even for a valid hidden recipe.
            if (index < 0 || index >= shaped.input.length) return true;
            if (shaped.input[index].matches(key.toStack())) return true;
            var mirrored = shaped.inputMirrored;
            return mirrored != null && (index >= mirrored.length || mirrored[index].matches(key.toStack()));
        }

        static boolean consumesAll(IRecipe recipe) {
            return ((AdvRecipe) recipe).consuming;
        }
    }

    private static final class Scripted {
        static boolean matches(IRecipe recipe, int slot, AEItemKey key) {
            var shaped = (MCRecipeShaped) recipe;
            var inputs = shaped.getIIngredients();
            int width = shaped.getRecipeWidth(), height = shaped.getRecipeHeight();
            int x = slot % 3, y = slot / 3;
            var stack = CraftTweakerMC.getIItemStackForMatching(key.toStack());
            // The script can allow both mirror axes. Accept every offset covering the physical slot.
            for (int row = 0; row < height; row++) {
                if (!covers(row, height, y)) continue;
                for (int col = 0; col < width; col++) {
                    var input = inputs[row][col];
                    if (input != null && covers(col, width, x) && input.matches(stack)) return true;
                }
            }
            return false;
        }

        private static boolean covers(int index, int size, int position) {
            int mirrored = size - 1 - index;
            return index <= position && position <= index + 3 - size
                || mirrored <= position && position <= mirrored + 3 - size;
        }

        static boolean transformsInputs(IRecipe recipe) {
            for (var row : ((MCRecipeShaped) recipe).getIIngredients()) {
                for (var input : row) {
                    if (input != null && (input.hasTransformers() || input.hasNewTransformers())) return true;
                }
            }
            return false;
        }
    }
}
