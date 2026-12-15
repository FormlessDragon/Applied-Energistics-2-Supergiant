package ae2.util;

import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.util.NonNullList;
import net.minecraftforge.common.crafting.IShapedRecipe;
import org.jetbrains.annotations.Nullable;

public final class CraftingRecipeUtil {
    private CraftingRecipeUtil() {
    }

    public static NonNullList<Ingredient> ensure3by3CraftingMatrix(IRecipe recipe) {
        var matrix = craftingMatrix(recipe, 0);
        if (matrix == null) throw new IllegalArgumentException("Recipe does not fit a 3x3 crafting grid");
        return matrix;
    }

    /** JEI may center a narrow recipe. Only use its offset when the entire server-side shape matches. */
    public static @Nullable NonNullList<Ingredient> craftingMatrix(IRecipe recipe, int occupiedSlots) {
        var ingredients = recipe.getIngredients();
        int size = ingredients.size();
        if (size > 9) return null;
        var matrix = NonNullList.withSize(9, Ingredient.EMPTY);
        if (!(recipe instanceof IShapedRecipe shaped)) {
            for (int i = 0; i < size; i++) matrix.set(i, ingredients.get(i));
            return matrix;
        }

        int width = shaped.getRecipeWidth();
        int height = shaped.getRecipeHeight();
        if (width < 1 || width > 3 || height < 1 || height > 3 || size != width * height) return null;
        int offset = 0;
        if (occupiedSlots != 0 && size < 9) {
            int shape = 0;
            for (int i = 0; i < size; i++) {
                if (ingredients.get(i) != Ingredient.EMPTY) shape |= 1 << (i / width * 3 + i % width);
            }
            int shift = Integer.numberOfTrailingZeros(occupiedSlots) - Integer.numberOfTrailingZeros(shape);
            if (shift >= 0 && shift % 3 + width <= 3 && shift / 3 + height <= 3 && shape << shift == occupiedSlots) {
                offset = shift;
            }
        }
        for (int i = 0; i < size; i++) {
            matrix.set(offset + i / width * 3 + i % width, ingredients.get(i));
        }
        return matrix;
    }
}
