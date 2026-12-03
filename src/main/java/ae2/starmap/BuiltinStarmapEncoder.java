package ae2.starmap;

import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.stacks.AEItemKey;
import ae2.api.starmap.StarmapEncoder;
import ae2.api.starmap.StarmapEncoders;
import ae2.api.starmap.StarmapPatternForm;
import ae2.client.gui.Icon;
import ae2.container.ContainerConstants;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.patternprovider.PatternContainer;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.CraftingManager;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;

public record BuiltinStarmapEncoder(ResourceLocation id) implements StarmapEncoder {
    @Override
    @SideOnly(Side.CLIENT)
    public Icon icon() {
        return crafting() ? Icon.TAB_CRAFTING : Icon.TAB_PROCESSING;
    }

    private boolean crafting() {
        return id.equals(StarmapEncoders.CRAFTING);
    }

    @Override
    public @Nullable StarmapPatternForm open(IPatternDetails pattern) {
        var options = new NBTTagCompound();
        if (crafting() && pattern instanceof AECraftingPattern p) {
            options.setString("recipe", p.getRecipeId().toString());
            options.setBoolean("substitute", p.canSubstitute());
            options.setBoolean("fluids", p.canSubstituteFluids());
            return new StarmapPatternForm(id, p.getSparseInputs(), p.getSparseOutputs(), options);
        }
        if (!crafting() && pattern instanceof AEProcessingPattern p) {
            if (p.getRecipeTypeUid() != null) options.setString("category", p.getRecipeTypeUid());
            return new StarmapPatternForm(id, p.getSparseInputs(), p.getSparseOutputs(), options);
        }
        return null;
    }

    @Override
    public ItemStack encode(World world, StarmapPatternForm form) {
        if (form.inputs().isEmpty()) return ItemStack.EMPTY;
        var options = form.options();
        if (!crafting()) {
            if (form.inputs().size() > AEProcessingPattern.MAX_INPUT_SLOTS || form.outputs().isEmpty()
                || form.outputs().getFirst() == null || form.outputs().size() > AEProcessingPattern.MAX_OUTPUT_SLOTS) {
                return ItemStack.EMPTY;
            }
            return PatternDetailsHelper.encodeProcessingPattern(form.inputs(), form.outputs(), options.getString("category"));
        }
        if (form.inputs().size() > 9) return ItemStack.EMPTY;
        var grid = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);
        var inputs = new ItemStack[9];
        Arrays.fill(inputs, ItemStack.EMPTY);
        for (int i = 0; i < form.inputs().size(); i++) {
            var stack = form.inputs().get(i);
            if (stack == null) continue;
            if (!(stack.what() instanceof AEItemKey key) || stack.amount() != 1) return ItemStack.EMPTY;
            inputs[i] = key.toStack(1);
            grid.setInventorySlotContents(i, inputs[i]);
        }
        var recipe = options.hasKey("recipe", 8) ? CraftingManager.REGISTRY.getObject(
            new ResourceLocation(options.getString("recipe"))) : null;
        if (recipe == null || !recipe.matches(grid, world)) recipe = CraftingManager.findMatchingRecipe(grid, world);
        if (recipe == null || recipe.getRegistryName() == null) return ItemStack.EMPTY;
        var output = recipe.getCraftingResult(grid);
        if (output.isEmpty()) return ItemStack.EMPTY;
        return PatternDetailsHelper.encodeCraftingPattern(recipe, inputs, output,
            options.getBoolean("substitute"), options.getBoolean("fluids"));
    }

    @Override
    public boolean accepts(PatternContainer target, IPatternDetails pattern) {
        return target.isAssemblerPatternContainer() == crafting();
    }
}
