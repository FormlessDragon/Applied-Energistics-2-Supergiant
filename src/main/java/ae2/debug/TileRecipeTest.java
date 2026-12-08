/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2026, TeamAppliedEnergistics, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.debug;

import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.orientation.BlockOrientation;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.container.ContainerConstants;
import ae2.core.AELog;
import ae2.core.definitions.AEBlocks;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.tile.grid.AENetworkedTile;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.FurnaceRecipes;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.common.crafting.IShapedRecipe;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import net.minecraftforge.oredict.OreDictionary;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;

public final class TileRecipeTest extends AENetworkedTile implements ICraftingProvider {
    private final ObjectArrayList<IPatternDetails> patterns = new ObjectArrayList<>();

    public TileRecipeTest() {
        getMainNode().addService(ICraftingProvider.class, this);
    }

    private static ItemStack representative(Ingredient ingredient) {
        for (var candidate : ingredient.getMatchingStacks()) {
            var input = representative(candidate);
            if (!input.isEmpty() && ingredient.apply(input)) return input;
        }
        return ItemStack.EMPTY;
    }

    private static ItemStack representative(ItemStack stack) {
        if (stack.isEmpty()) return ItemStack.EMPTY;
        var result = stack.copy();
        result.setCount(1);
        if (result.getMetadata() == OreDictionary.WILDCARD_VALUE) result.setItemDamage(0);
        return result;
    }

    @Override
    public ItemStack getItemFromTile() {
        return AEBlocks.RECIPE_TEST.stack();
    }

    @Override
    public EnumSet<EnumFacing> getGridConnectableSides(BlockOrientation orientation) {
        return EnumSet.allOf(EnumFacing.class);
    }

    @Override
    public void onReady() {
        super.onReady();
        if (world == null || world.isRemote) return;
        if (patterns.isEmpty()) generatePatterns();
        ICraftingProvider.requestUpdate(getMainNode());
    }

    @Override
    public List<? extends IPatternDetails> getAvailablePatterns() {
        return patterns;
    }

    @Override
    public boolean pushPattern(IPatternDetails pattern, KeyCounter[] inputHolder, int multiplier) {
        return false;
    }

    @Override
    public boolean isBusy() {
        return false;
    }

    private void generatePatterns() {
        int crafting = 0, smelting = 0, skipped = 0;
        for (var recipe : ForgeRegistries.RECIPES) {
            try {
                var pattern = craftingPattern(recipe);
                if (pattern == null) skipped++;
                else {
                    patterns.add(pattern);
                    crafting++;
                }
            } catch (RuntimeException exception) {
                skipped++;
                AELog.warn(exception, "Recipe tester could not encode crafting recipe %s", recipe.getRegistryName());
            }
        }
        for (var recipe : FurnaceRecipes.instance().getSmeltingList().entrySet()) {
            var input = representative(recipe.getKey());
            var output = recipe.getValue();
            if (input.isEmpty() || output.isEmpty()) {
                skipped++;
                continue;
            }
            var encoded = PatternDetailsHelper.encodeProcessingPattern(
                List.of(new GenericStack(AEItemKey.of(input), 1)),
                List.of(new GenericStack(AEItemKey.of(output), output.getCount())), "minecraft.smelting");
            patterns.add(new AEProcessingPattern(AEItemKey.of(encoded)));
            smelting++;
        }
        AELog.info("Recipe tester generated crafting=%d smelting=%d skipped=%d", crafting, smelting, skipped);
    }

    @Nullable
    private IPatternDetails craftingPattern(IRecipe recipe) {
        var ingredients = recipe.getIngredients();
        if (ingredients.isEmpty() || ingredients.size() > 9 || recipe.getRegistryName() == null) return null;
        int width = recipe instanceof IShapedRecipe shaped ? shaped.getRecipeWidth() : 3;
        if (width < 1 || width > 3 || recipe instanceof IShapedRecipe shaped && shaped.getRecipeHeight() > 3)
            return null;
        var inputs = new ItemStack[9];
        Arrays.fill(inputs, ItemStack.EMPTY);
        var grid = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);
        for (int i = 0; i < ingredients.size(); i++) {
            var ingredient = ingredients.get(i);
            if (ingredient == Ingredient.EMPTY) continue;
            var input = representative(ingredient);
            if (input.isEmpty()) return null;
            int slot = i / width * 3 + i % width;
            inputs[slot] = input;
            grid.setInventorySlotContents(slot, input);
        }
        if (!recipe.matches(grid, world)) return null;
        var output = recipe.getCraftingResult(grid);
        if (output.isEmpty()) return null;
        var encoded = PatternDetailsHelper.encodeCraftingPattern(recipe, inputs, output, false, false);
        return new AECraftingPattern(AEItemKey.of(encoded), world);
    }
}
