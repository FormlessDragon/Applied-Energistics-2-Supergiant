package ae2.util;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.item.crafting.ShapelessRecipes;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.oredict.ShapedOreRecipe;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingRecipeUtilTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        Bootstrap.register();
    }

    private static ShapedOreRecipe recipe(String... shape) {
        var arguments = new ObjectArrayList<Object>();
        arguments.add(shape);
        String symbols = String.join("", shape);
        var items = new Item[]{Items.IRON_INGOT, Items.GOLD_INGOT, Items.APPLE, Items.REDSTONE};
        for (int i = 0; i < items.length; i++) {
            char symbol = (char) ('A' + i);
            if (symbols.indexOf(symbol) < 0) continue;
            arguments.add(symbol);
            arguments.add(items[i]);
        }
        return new ShapedOreRecipe(new ResourceLocation("test", "grid"), Items.DIAMOND, arguments.toArray());
    }

    private static void checkLayout(IRecipe recipe, int occupied, int expected) {
        var matrix = CraftingRecipeUtil.craftingMatrix(recipe, occupied);
        assertNotNull(matrix);
        var grid = new InventoryCrafting(new Container() {
            @Override
            public boolean canInteractWith(@NotNull EntityPlayer player) {
                return true;
            }
        }, 3, 3);
        int actual = 0;
        for (int i = 0; i < 9; i++) {
            var ingredient = matrix.get(i);
            if (ingredient == Ingredient.EMPTY) continue;
            actual |= 1 << i;
            grid.setInventorySlotContents(i, ingredient.getMatchingStacks()[0].copy());
        }
        assertEquals(expected, actual);
        assertTrue(recipe.matches(grid, null));
    }

    @Test
    void vanillaAndForgeShapedRecipesHaveTheSameRowStride() {
        var forge = recipe("AB", "CD");
        var vanilla = new ShapedRecipes("", 2, 2, forge.getIngredients(), forge.getRecipeOutput());
        checkLayout(forge, 0, 0b000_011_011);
        checkLayout(vanilla, 0, 0b000_011_011);
        checkLayout(recipe("A ", "BC", " D"), 0, 0b010_011_001);
        checkLayout(recipe("A", "B", "C"), 0, 0b001_001_001);
    }

    @Test
    void onlyAValidTranslationMayMoveTheServerRecipe() {
        checkLayout(recipe("A"), 0b000_010_000, 0b000_010_000);
        checkLayout(recipe("A", "B"), 0b000_010_010, 0b000_010_010);
        checkLayout(recipe("AB"), 0b000_011_000, 0b000_011_000);
        checkLayout(recipe("ABC", "D  "), 0b001_111_000, 0b001_111_000);
        checkLayout(recipe("AB", "CD"), 0b000_001_111, 0b000_011_011);
        checkLayout(recipe("AB"), 0b000_001_100, 0b000_000_011);
    }

    @Test
    void shapelessRecipesRemainPackedAndOversizedShapesAreRejected() {
        var forge = recipe("AB", "CD");
        checkLayout(new ShapelessRecipes("", new ItemStack(Items.DIAMOND), forge.getIngredients()),
            0b000_011_011, 0b000_001_111);
        var oversize = new ShapedRecipes("", 4, 1, forge.getIngredients(), forge.getRecipeOutput());
        assertNull(CraftingRecipeUtil.craftingMatrix(oversize, 0));
    }
}
