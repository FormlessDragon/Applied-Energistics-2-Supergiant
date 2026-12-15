package ae2.integration.modules.hei;

import ae2.core.localization.HeiText;
import it.unimi.dsi.fastutil.ints.IntCollection;
import it.unimi.dsi.fastutil.ints.IntCollections;
import mezz.jei.api.gui.IRecipeLayout;
import mezz.jei.api.recipe.transfer.IRecipeTransferError;
import mezz.jei.gui.TooltipRenderer;
import net.minecraft.client.Minecraft;
import org.jetbrains.annotations.NotNull;

final class PatternRecipeTransferUserError implements IRecipeTransferError {
    private final IRecipeLayout recipeLayout;
    private final IntCollection missingGuiSlots;
    private final IntCollection craftableGuiSlots;

    PatternRecipeTransferUserError(IRecipeLayout recipeLayout, IntCollection missingGuiSlots,
                                   IntCollection craftableGuiSlots) {
        this.recipeLayout = recipeLayout;
        this.missingGuiSlots = IntCollections.unmodifiable(missingGuiSlots);
        this.craftableGuiSlots = IntCollections.unmodifiable(craftableGuiSlots);
    }

    @Override
    public @NotNull Type getType() {
        return RecipeTransferHighlightHelper.transferType(recipeLayout, true);
    }

    @Override
    public void showError(@NotNull Minecraft minecraft, int mouseX, int mouseY, @NotNull IRecipeLayout recipeLayout, int recipeX,
                          int recipeY) {
        RecipeTransferHighlightHelper.drawHighlights(minecraft, recipeLayout, missingGuiSlots, craftableGuiSlots,
            recipeX, recipeY);
        TooltipRenderer.drawHoveringText(minecraft, HeiText.MoveItems.getLocal(), mouseX, mouseY);
    }
}
