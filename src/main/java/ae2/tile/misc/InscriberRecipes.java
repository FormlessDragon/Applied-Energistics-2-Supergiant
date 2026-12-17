/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2014, AlgorithmX2, All rights reserved.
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
package ae2.tile.misc;

import ae2.api.ids.AEItemIds;
import ae2.recipes.AERecipeTypes;
import ae2.recipes.handlers.InscriberProcessType;
import ae2.recipes.handlers.InscriberRecipe;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.nbt.NBTTagCompound;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public final class InscriberRecipes {
    private static volatile InscriberRecipeIndex index;

    private InscriberRecipes() {
    }

    public static List<InscriberRecipe> getRecipes() {
        return AERecipeTypes.INSCRIBER.getRecipes();
    }

    static long getRevision() {
        return AERecipeTypes.INSCRIBER.getRevision();
    }

    private static InscriberRecipeIndex index() {
        var current = index;
        long revision = getRevision();
        if (current == null || current.revision != revision) {
            index = current = new InscriberRecipeIndex(revision, getRecipes());
        }
        return current;
    }

    @Nullable
    public static InscriberRecipe findRecipe(ItemStack input, ItemStack plateA, ItemStack plateB, boolean supportNamePress) {
        if (input.isEmpty()) {
            return null;
        }
        if (supportNamePress && isNaming(plateA, plateB)) {
            return makeNamePressRecipe(input, plateA, plateB);
        }
        return index().find(input, plateA, plateB, false);
    }

    static boolean canInsert(ItemStack input, ItemStack plateA, ItemStack plateB) {
        return isNaming(plateA, plateB) || index().find(input, plateA, plateB, true) != null;
    }

    public static boolean isValidOptionalIngredientCombination(ItemStack pressA, ItemStack pressB) {
        return index().find(ItemStack.EMPTY, pressA, pressB, false) != null;
    }

    public static boolean isValidOptionalIngredient(ItemStack stack) {
        return !stack.isEmpty() && canInsert(ItemStack.EMPTY, stack, ItemStack.EMPTY);
    }

    private static boolean isNaming(ItemStack a, ItemStack b) {
        return a.isEmpty() ? isNamePress(b) : isNamePress(a) && (b.isEmpty() || isNamePress(b));
    }

    private static boolean isNamePress(ItemStack stack) {
        return !stack.isEmpty() && AEItemIds.NAME_PRESS.equals(stack.getItem().getRegistryName());
    }

    private static InscriberRecipe makeNamePressRecipe(ItemStack input, ItemStack plateA, ItemStack plateB) {
        StringBuilder name = new StringBuilder();
        appendCustomName(name, plateA);
        appendCustomName(name, plateB);

        ItemStack renamedItem = input.copy();
        renamedItem.setCount(1);
        if (!name.isEmpty()) {
            renamedItem.setStackDisplayName(name.toString());
        }

        return new InscriberRecipe(
            Ingredient.fromStacks(input.copy()),
            renamedItem,
            plateA.isEmpty() ? Ingredient.EMPTY : Ingredient.fromStacks(plateA.copy()),
            plateB.isEmpty() ? Ingredient.EMPTY : Ingredient.fromStacks(plateB.copy()),
            InscriberProcessType.INSCRIBE);
    }

    private static void appendCustomName(StringBuilder name, ItemStack stack) {
        if (!stack.isEmpty() && stack.hasDisplayName()) {
            NBTTagCompound display = stack.getSubCompound("display");
            if (display == null || !display.hasKey("Name", 8)) {
                return;
            }
            if (!name.isEmpty()) {
                name.append(' ');
            }
            name.append(display.getString("Name"));
        }
    }
}
