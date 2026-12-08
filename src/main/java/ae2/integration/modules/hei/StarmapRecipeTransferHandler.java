package ae2.integration.modules.hei;

import ae2.api.client.PatternRecipeTransferSlot;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.starmap.StarmapEncoders;
import ae2.api.starmap.StarmapPatternForm;
import ae2.container.me.starmap.ContainerStarmap;
import ae2.core.localization.GuiText;
import ae2.core.localization.ItemModText;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.mixins.hei.AccessorRecipeLayout;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import mezz.jei.api.gui.IRecipeLayout;
import mezz.jei.api.recipe.VanillaRecipeCategoryUid;
import mezz.jei.api.recipe.transfer.IRecipeTransferError;
import mezz.jei.api.recipe.transfer.IRecipeTransferHandler;
import mezz.jei.api.recipe.transfer.IRecipeTransferHandlerHelper;
import mezz.jei.api.recipe.wrapper.ICraftingRecipeWrapper;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Imports the definition directly. Creating a physical pattern is a separate dispatcher operation.
 */
final class StarmapRecipeTransferHandler implements IRecipeTransferHandler<ContainerStarmap> {
    private final IRecipeTransferHandlerHelper errors;

    StarmapRecipeTransferHandler(IRecipeTransferHandlerHelper errors) {
        this.errors = errors;
    }

    private static List<GenericStack> selected(List<List<GenericStack>> slots, boolean craftingGrid) {
        var result = new ObjectArrayList<GenericStack>(slots.size());
        for (var alternatives : slots) {
            // GenericIngredientHelper places the currently displayed alternative first.
            if (alternatives.isEmpty()) {
                if (craftingGrid) result.add(null);
            } else {
                var stack = alternatives.getFirst();
                result.add(craftingGrid ? new GenericStack(stack.what(), 1) : stack);
            }
        }
        return result;
    }

    private static void send(ContainerStarmap container, StarmapPatternForm form) {
        var tag = new NBTTagCompound();
        tag.setTag("form", form.save());
        container.sendCommand("import", tag);
    }

    @Override
    public @NotNull Class<ContainerStarmap> getContainerClass() {
        return ContainerStarmap.class;
    }

    @Override
    public @Nullable IRecipeTransferError transferRecipe(@NotNull ContainerStarmap container, @NotNull IRecipeLayout layout,
                                                         @NotNull EntityPlayer player, boolean maxTransfer, boolean doTransfer) {
        var category = layout.getRecipeCategory().getUid();
        boolean crafting = VanillaRecipeCategoryUid.CRAFTING.equals(category);
        var inputs = GenericIngredientHelper.getIngredients(layout, true, crafting, 9);
        var outputs = GenericIngredientHelper.getIngredients(layout, false, false, 9);
        ResourceLocation recipeId = layout instanceof AccessorRecipeLayout accessor
            && accessor.ae2$getRecipeWrapper() instanceof ICraftingRecipeWrapper recipe ? recipe.getRegistryName() : null;

        // Give every registered adapter its original alternatives and positions before the vanilla fallback.
        for (var encoder : StarmapEncoders.all()) {
            var form = encoder.importRecipe(category, recipeId, inputs, outputs);
            if (form != null) {
                if (!encoder.id().equals(form.type())) return errors.createInternalError();
                if (doTransfer) send(container, form);
                return null;
            }
        }
        if (VanillaRecipeCategoryUid.FUEL.equals(category) || VanillaRecipeCategoryUid.INFORMATION.equals(category)) {
            return errors.createInternalError();
        }

        var selectedInputs = selected(inputs, crafting);
        if (!crafting && container.mergeProcessingInputs()) {
            var merged = new ObjectArrayList<PatternRecipeTransferSlot>();
            for (var stack : selectedInputs) PatternEncodingRecipeTransferHandler.addOrMerge(merged, stack);
            selectedInputs.clear();
            for (var slot : merged) selectedInputs.add(slot.getStack());
        }
        var selectedOutputs = selected(outputs, false);
        if (CollectionLoops.allMatch(selectedInputs, Objects::isNull) || selectedOutputs.isEmpty()) {
            return errors.createInternalError();
        }
        if (selectedInputs.size() > AEProcessingPattern.MAX_INPUT_SLOTS
            || selectedOutputs.size() > AEProcessingPattern.MAX_OUTPUT_SLOTS) {
            return errors.createUserErrorWithTooltip(ItemModText.RecipeTooLarge.getLocal());
        }
        if (crafting && CollectionLoops.anyMatch(selectedInputs, s -> s != null && !(s.what() instanceof AEItemKey))) {
            return errors.createUserErrorWithTooltip(GuiText.InvalidPattern.getLocal());
        }
        if (doTransfer) {
            var options = new NBTTagCompound();
            if (crafting) {
                if (recipeId != null) options.setString("recipe", recipeId.toString());
            } else {
                options.setString("category", category);
            }
            send(container, new StarmapPatternForm(crafting ? StarmapEncoders.CRAFTING : StarmapEncoders.PROCESSING,
                selectedInputs, selectedOutputs, options));
        }
        return null;
    }
}
