package ae2.crafting;

import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.container.ContainerConstants;
import ae2.crafting.pattern.AECraftingPattern;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapelessRecipes;
import net.minecraft.util.NonNullList;
import net.minecraft.world.World;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class CraftingRecipeRecoveryTest extends CraftingRecipeTestSupport {
    private static class Probe extends ShapelessRecipes {
        int hints;
        int matches;
        int results;

        Probe(String name, Item ingredient, ItemStack output) {
            super("", output, NonNullList.from(Ingredient.EMPTY, Ingredient.fromItems(ingredient)));
            setRegistryName("ae2_recovery_test", name);
        }

        Probe register() {
            ForgeRegistries.RECIPES.register(this);
            return this;
        }

        @Override
        public ItemStack getRecipeOutput() {
            hints++;
            return super.getRecipeOutput();
        }

        @Override
        public boolean matches(InventoryCrafting grid, World level) {
            matches++;
            return grid.getStackInSlot(7).getItem() == Items.STICK && super.matches(grid, level);
        }

        @Override
        public ItemStack getCraftingResult(InventoryCrafting grid) {
            results++;
            return super.getCraftingResult(grid);
        }
    }

    private static ItemStack dye(String name) {
        return new ItemStack(Items.DYE, 1, 8).setStackDisplayName(name);
    }

    private static ItemStack encode(String name, ItemStack output) {
        var recipe = new Probe(name, Items.STICK, output);
        var grid = new ItemStack[9];
        Arrays.fill(grid, ItemStack.EMPTY);
        grid[7] = new ItemStack(Items.STICK);
        var pattern = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(pattern, recipe, grid, output, false, true);
        return pattern;
    }

    private static AECraftingPattern decode(ItemStack pattern) {
        return new AECraftingPattern(AEItemKey.of(pattern.copy()), CraftingTestNetwork.world());
    }

    @Test
    void validIdNeverBuildsTheIndexOrCallsTheResultCallback() {
        var other = new Probe("other", Items.STICK, new ItemStack(Items.DIAMOND)).register();
        var recipe = new Probe("valid", Items.STICK, dye("valid")).register();
        var pattern = encode("valid", dye("valid"));
        int hints = other.hints;
        for (int i = 0; i < 100; i++) assertSame(recipe, decode(pattern).getRecipe());
        assertEquals(hints, other.hints);
        assertEquals(0, other.matches);
        assertEquals(1, recipe.matches);
        assertEquals(0, recipe.results);
    }

    @Test
    void renamedIdUsesOriginalGridAndRejectsWrongActualResultsWithoutRewritingThePattern() {
        var pattern = encode("old", dye("renamed"));
        var unrelated = new Probe("unrelated", Items.STICK, new ItemStack(Items.COAL)).register();
        var wrongCount = new Probe("count", Items.STICK, dye("renamed")) {
            @Override
            public ItemStack getCraftingResult(InventoryCrafting grid) {
                var result = super.getCraftingResult(grid);
                result.setCount(2);
                return result;
            }
        }.register();
        var wrongTag = new Probe("tag", Items.STICK, dye("different")).register();
        var current = new Probe("renamed", Items.STICK, dye("renamed")).register();
        var recovered = decode(pattern);
        assertEquals(AEItemKey.of(pattern), recovered.getDefinition());
        assertEquals(current.getRegistryName(), recovered.getRecipeId());
        assertTrue(recovered.isFluidInputEnabled());
        assertFalse(recovered.canSubstitute());
        for (int i = 0; i < 100; i++) assertSame(current, decode(pattern).getRecipe());
        assertEquals(0, unrelated.matches);
        assertEquals(1, wrongCount.results);
        assertEquals(1, wrongTag.results);
        assertEquals(1, current.matches);
        assertEquals(1, current.results);
        var grid = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);
        grid.setInventorySlotContents(7, new ItemStack(Items.STICK));
        assertTrue(ItemStack.areItemStacksEqual(dye("renamed"), recovered.assemble(grid, CraftingTestNetwork.world())));
        var restored = new Probe("old", Items.STICK, dye("renamed")).register();
        assertSame(restored, decode(pattern).getRecipe());
    }

    @Test
    void reusedIdWithChangedInputOrOutputDoesNotShadowAReplacement() {
        new Probe("wrong_input", Items.APPLE, dye("reused")).register();
        new Probe("wrong_output", Items.STICK, dye("obsolete")).register();
        var replacement = new Probe("replacement", Items.STICK, dye("reused")).register();
        assertSame(replacement, decode(encode("wrong_input", dye("reused"))).getRecipe());
        assertSame(replacement, decode(encode("wrong_output", dye("reused"))).getRecipe());
        new Probe("changed_item", Items.STICK, new ItemStack(Items.DIAMOND)).register();
        assertThrows(IllegalArgumentException.class, () -> decode(encode("changed_item", dye("unavailable"))));
    }

    @Test
    void customSubstitutionsDoNotLoseTheirRecipeWhenOnlyAnAlternativeGridWorks() {
        var original = new Probe("coupled", Items.APPLE, dye("coupled")) {
            @Override
            public boolean matches(InventoryCrafting grid, World level) {
                matches++;
                return grid.getStackInSlot(7).getItem() == Items.APPLE;
            }
        }.register();
        var other = new Probe("same_output", Items.STICK, dye("coupled")).register();
        var pattern = encode("coupled", dye("coupled"));
        pattern.getTagCompound().getCompoundTag("encoded_crafting_pattern").setBoolean("canSubstitute", true);
        assertSame(original, decode(pattern).getRecipe());
        assertEquals(0, original.matches);
        assertEquals(0, other.matches);
    }

    @Test
    void directFluidRecoveryRequiresTheOriginalContainerReturn() {
        var grid = new ItemStack[9];
        Arrays.fill(grid, ItemStack.EMPTY);
        grid[4] = new ItemStack(Items.WATER_BUCKET);
        var pattern = new ItemStack(Items.PAPER);
        var output = dye("fluid");
        var ingredients = NonNullList.from(Ingredient.EMPTY, Ingredient.fromItems(Items.WATER_BUCKET));
        var consumed = new ShapelessRecipes("", output, ingredients) {
            @Override
            public NonNullList<ItemStack> getRemainingItems(InventoryCrafting grid) {
                return NonNullList.withSize(9, ItemStack.EMPTY);
            }
        };
        consumed.setRegistryName("ae2_recovery_test", "consumed");
        ForgeRegistries.RECIPES.register(consumed);
        var returned = new ShapelessRecipes("", output, ingredients) {
            @Override
            public NonNullList<ItemStack> getRemainingItems(InventoryCrafting grid) {
                var result = NonNullList.withSize(9, ItemStack.EMPTY);
                result.set(4, new ItemStack(Items.BUCKET));
                return result;
            }
        };
        returned.setRegistryName("ae2_recovery_test", "returned");
        ForgeRegistries.RECIPES.register(returned);
        AECraftingPattern.encode(pattern, returned, grid, output, true, true);
        pattern.getTagCompound().getCompoundTag("encoded_crafting_pattern").setString("recipeId", "ae2_recovery_test:old_bucket");
        var recovered = decode(pattern);
        assertSame(returned, recovered.getRecipe());
        assertTrue(recovered.canSubstitute());
        assertEquals(new GenericStack(AEFluidKey.of(FluidRegistry.WATER), 1000), recovered.getSparseInputs().get(4));
    }

    @Test
    void missesAreCachedAndRegistrationMakesDynamicRecoveryPossible() {
        var pattern = encode("gone", dye("late"));
        var mismatch = new Probe("not_late", Items.STICK, dye("unrelated")).register();
        int hints = mismatch.hints;
        for (int i = 0; i < 100; i++) assertThrows(IllegalArgumentException.class, () -> decode(pattern));
        assertEquals(1, mismatch.results);
        assertThrows(IllegalArgumentException.class, () -> decode(encode("another_gone", dye("other"))));
        assertEquals(hints + 1, mismatch.hints);
        var replacement = new Probe("late", Items.STICK, dye("late")) {
            @Override
            public ItemStack getRecipeOutput() {
                return ItemStack.EMPTY;
            }
        }.register();
        assertSame(replacement, decode(pattern).getRecipe());
    }
}
