package ae2.integration.modules.hei;

import ae2.api.integrations.hei.IngredientConverter;
import ae2.api.integrations.hei.IngredientConverters;
import ae2.api.stacks.GenericStack;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import mezz.jei.api.gui.IGuiIngredient;
import mezz.jei.api.gui.IRecipeLayout;
import net.minecraft.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

public final class GenericIngredientHelper {
    private GenericIngredientHelper() {
    }

    @Nullable
    public static GenericStack ingredientToStack(Object ingredient) {
        if (ingredient == null) return null;

        // HEI bookmark items wrap an ingredient and carry the amount they were bookmarked with.
        if (HeiCompat.isHei()) {
            GenericStack bookmarkStack = HeiBookmarkItems.asBookmarkStack(ingredient);
            if (bookmarkStack != null) {
                return bookmarkStack;
            }
        }

        for (IngredientConverter<?> converter : IngredientConverters.getConverters()) {
            GenericStack stack = tryConvertToStack(converter, ingredient);
            if (stack != null) {
                return stack;
            }
        }
        return null;
    }

    public static boolean hasItemStackTooltip(@Nullable Object ingredient) {
        return ingredient instanceof ItemStack || (HeiCompat.isHei() && HeiBookmarkItems.isItemStack(ingredient));
    }

    @Nullable
    public static Object getHoveredInBookmark() {
        var runtime = HeiPlugin.getRuntime();
        if (runtime == null) {
            return null;
        }

        Object ingredient = runtime.getIngredientListOverlay().getIngredientUnderMouse();
        if (ingredient != null) {
            return ingredient;
        }
        return runtime.getBookmarkOverlay().getIngredientUnderMouse();
    }

    @Nullable
    public static Object stackToIngredient(GenericStack stack) {
        if (stack == null) return null;
        for (IngredientConverter<?> converter : IngredientConverters.getConverters()) {
            Object ingredient = tryConvertToIngredient(converter, stack);
            if (ingredient != null) {
                return ingredient;
            }
        }
        return null;
    }

    public static List<List<GenericStack>> getIngredients(IRecipeLayout recipeLayout, boolean input,
                                                          boolean craftingLayout, int craftingGridSize) {
        List<List<GenericStack>> result = new ObjectArrayList<>();
        if (recipeLayout == null) {
            return result;
        }

        if (craftingLayout) {
            for (int i = 0; i < craftingGridSize; i++) {
                result.add(new ObjectArrayList<>());
            }
        }

        for (IngredientConverter<?> converter : IngredientConverters.getConverters()) {
            addIngredients(result, recipeLayout, converter, input, craftingLayout, craftingGridSize);
        }
        return result;
    }

    record GuiSlot<T>(int index, IGuiIngredient<T> ingredient) {
    }

    /** GUI slot numbers define recipe order. Retain empty inputs because they occupy positions in shaped recipes. */
    static <T> ObjectArrayList<GuiSlot<T>> orderedSlots(Map<Integer, ? extends IGuiIngredient<T>> ingredients,
                                                       boolean input) {
        var result = new ObjectArrayList<GuiSlot<T>>(ingredients.size());
        if (ingredients instanceof Int2ObjectMap<? extends IGuiIngredient<T>> map) {
            for (var it = Int2ObjectMaps.fastIterator(map); it.hasNext(); ) {
                var entry = it.next();
                var ingredient = entry.getValue();
                if (ingredient != null && ingredient.isInput() == input) {
                    result.add(new GuiSlot<>(entry.getIntKey(), ingredient));
                }
            }
        } else {
            ingredients.forEach((index, ingredient) -> {
                if (index != null && ingredient != null && ingredient.isInput() == input) {
                    result.add(new GuiSlot<>(index, ingredient));
                }
            });
        }
        result.sort(Comparator.comparingInt(GuiSlot::index));
        return result;
    }

    private static <T> void addIngredients(List<List<GenericStack>> result, IRecipeLayout recipeLayout,
                                           IngredientConverter<T> converter, boolean input, boolean craftingLayout,
                                           int craftingGridSize) {
        int processingSlot = result.size();
        var ingredientGroup = converter.getIngredientGroup(recipeLayout);
        if (ingredientGroup == null) {
            return;
        }

        Map<Integer, ? extends IGuiIngredient<T>> ingredients = ingredientGroup.getGuiIngredients();
        if (ingredients == null || ingredients.isEmpty()) {
            return;
        }

        var slots = orderedSlots(ingredients, input);
        Object[] elements = slots.elements();
        for (int i = 0, size = slots.size(); i < size; i++) {
            @SuppressWarnings("unchecked")
            var entry = (GuiSlot<T>) elements[i];
            int slotIndex = craftingLayout ? entry.index() - 1 : processingSlot++;
            if (craftingLayout && (slotIndex < 0 || slotIndex >= craftingGridSize)) continue;

            List<GenericStack> stacks = collectStacks(converter, entry.ingredient());
            if (!stacks.isEmpty()) {
                ensureSize(result, slotIndex + 1);
                result.set(slotIndex, stacks);
            }
        }
    }

    private static <T> List<GenericStack> collectStacks(IngredientConverter<T> converter,
                                                        IGuiIngredient<T> guiIngredient) {
        ObjectList<GenericStack> stacks = new ObjectArrayList<>();
        T displayed = guiIngredient.getDisplayedIngredient();
        addConvertedStack(stacks, converter, displayed);

        List<T> allIngredients = guiIngredient.getAllIngredients();
        if (allIngredients != null) {
            CollectionLoops.forEach(allIngredients, ingredient -> addConvertedStack(stacks, converter, ingredient));
        }
        return stacks;
    }

    private static <T> void addConvertedStack(List<GenericStack> stacks, IngredientConverter<T> converter,
                                              @Nullable T ingredient) {
        if (ingredient == null) {
            return;
        }

        GenericStack stack = converter.getStackFromIngredient(ingredient);
        if (isValidStack(stack)) {
            stacks.add(stack);
        }
    }

    @Nullable
    private static <T> GenericStack tryConvertToStack(IngredientConverter<T> converter, Object ingredient) {
        if (converter.getIngredientType().getIngredientClass().isInstance(ingredient)) {
            GenericStack stack = converter.getStackFromIngredient(
                converter.getIngredientType().getIngredientClass().cast(ingredient));
            return isValidStack(stack) ? stack : null;
        }
        return null;
    }

    /**
     * Converts a wrapped generic stack to its native HEI ingredient when a converter is registered for its key type.
     * Unsupported key types keep their wrapper so they remain usable by the cell-view renderer.
     */
    public static Object unwrapWrappedIngredient(Object ingredient) {
        if (ingredient instanceof ItemStack itemStack) {
            GenericStack stack = GenericStack.unwrapItemStack(itemStack);
            if (stack != null) {
                Object converted = stackToIngredient(stack);
                if (converted != null) {
                    return converted;
                }
            }
        }
        return ingredient;
    }

    @Nullable
    private static <T> T tryConvertToIngredient(IngredientConverter<T> converter, GenericStack stack) {
        return converter.getIngredientFromStack(stack);
    }

    private static void ensureSize(List<List<GenericStack>> result, int size) {
        while (result.size() < size) {
            result.add(new ObjectArrayList<>());
        }
    }

    private static boolean isValidStack(@Nullable GenericStack stack) {
        return stack != null && stack.what() != null && stack.amount() > 0;
    }
}
