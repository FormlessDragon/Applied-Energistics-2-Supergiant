/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2026, TeamAppliedEnergistics, All rights reserved.
 */

package ae2.mixins.hei;

import ae2.integration.modules.hei.StandardRecipeTransferHandler;
import mezz.jei.api.recipe.transfer.IRecipeTransferHandlerHelper;
import mezz.jei.api.recipe.transfer.IRecipeTransferInfo;
import mezz.jei.recipes.RecipeTransferRegistry;
import mezz.jei.startup.StackHelper;
import mezz.jei.transfer.BasicRecipeTransferHandler;
import net.minecraft.inventory.Container;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Leave category checks, registration and custom handlers to the installed JEI or HEI version. */
@Mixin(value = RecipeTransferRegistry.class, remap = false)
public abstract class MixinRecipeTransferRegistry {
    @Redirect(method = "addRecipeTransferHandler(Lmezz/jei/api/recipe/transfer/IRecipeTransferInfo;)V",
        at = @At(value = "NEW", target = "mezz/jei/transfer/BasicRecipeTransferHandler"))
    private <C extends Container> BasicRecipeTransferHandler<C> ae2$createStandardHandler(
        StackHelper stackHelper, IRecipeTransferHandlerHelper handlerHelper, IRecipeTransferInfo<C> info) {
        return new StandardRecipeTransferHandler<>(stackHelper, handlerHelper, info);
    }
}
