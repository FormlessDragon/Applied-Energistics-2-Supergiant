package ae2.crafting.pattern;

import ae2.api.stacks.GenericStack;
import ae2.container.ContainerConstants;
import ae2.crafting.CraftingCalculation;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemBucket;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.util.NonNullList;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandlerItem;

/** Identifies containers whose only contribution to a recipe is an exact quantity of fluid. */
final class CraftingFluidInputs {
    private CraftingFluidInputs() {
    }

    static GenericStack[] find(IRecipe recipe, ItemStack[] items, boolean legacyBucketsOnly) {
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> find(recipe, items, legacyBucketsOnly));
        }
        var result = new GenericStack[items.length];
        if (items.length != AECraftingPattern.CRAFTING_GRID_SLOTS
            || CapabilityFluidHandler.FLUID_HANDLER_ITEM_CAPABILITY == null) return result;
        NonNullList<ItemStack> remainders = null;
        for (int i = 0; i < items.length; i++) {
            var item = items[i];
            if (item == null || item.isEmpty() || item.getCount() != 1) continue;
            if (legacyBucketsOnly && !(item.getItem() instanceof ItemBucket) && item.getItem() != Items.MILK_BUCKET)
                continue;
            if (!item.hasCapability(CapabilityFluidHandler.FLUID_HANDLER_ITEM_CAPABILITY, null)) continue;
            // Some handlers replace the stack, others mutate its NBT. Never drain the editor's item.
            var handler = item.copy().getCapability(CapabilityFluidHandler.FLUID_HANDLER_ITEM_CAPABILITY, null);
            if (handler == null) continue;
            var drained = handler.drain(Integer.MAX_VALUE, true);
            if (drained == null || drained.amount <= 0) continue;
            var empty = handler.getContainer();
            if (empty.isEmpty() || empty.getCount() != 1 || ItemStack.areItemStacksEqual(item, empty)) continue;
            // A vanilla empty bucket is definitive. Other containers can still hold a second fluid.
            if (empty.getItem() != Items.BUCKET && (legacyBucketsOnly || stillContainsFluid(handler))) continue;
            if (remainders == null) {
                var grid = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);
                for (int slot = 0; slot < items.length; slot++) {
                    if (items[slot] != null) grid.setInventorySlotContents(slot, items[slot].copy());
                }
                remainders = recipe.getRemainingItems(grid);
            }
            // A consumed vessel, a different byproduct, or a partially drained tank is a real item input.
            if (i < remainders.size() && ItemStack.areItemStacksEqual(empty, remainders.get(i))) {
                result[i] = GenericStack.fromFluidStack(drained);
            }
        }
        return result;
    }

    // A rate-limited drain or a multi-tank handler can leave fluid in the returned item.
    private static boolean stillContainsFluid(IFluidHandlerItem handler) {
        for (var tank : handler.getTankProperties()) {
            var contents = tank.getContents();
            if (contents != null && contents.amount > 0) return true;
        }
        return false;
    }
}
