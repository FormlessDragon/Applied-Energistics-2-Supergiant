package ae2.recipes.game;

import ae2.items.tools.powered.WirelessTerminalItem;
import ae2.items.tools.powered.WirelessTerminalRegistry;
import ae2.items.tools.powered.WirelessUniversalTerminalItem;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.util.NonNullList;
import net.minecraft.world.World;
import net.minecraftforge.common.ForgeHooks;
import net.minecraftforge.registries.IForgeRegistryEntry;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;


public final class WirelessUniversalTerminalRecipe extends IForgeRegistryEntry.Impl<IRecipe> implements IRecipe {

    private final WirelessUniversalTerminalItem universalTerminal;

    public WirelessUniversalTerminalRecipe(WirelessUniversalTerminalItem universalTerminal) {
        this.universalTerminal = universalTerminal;
    }

    @Override
    public boolean matches(@NotNull InventoryCrafting inv, @NotNull World worldIn) {
        return findBase(inv) != null;
    }

    // null means invalid. EMPTY means a new universal terminal, otherwise the stack is borrowed.
    @Nullable
    private ItemStack findBase(InventoryCrafting inv) {
        ItemStack universal = ItemStack.EMPTY;
        ObjectOpenHashSet<String> terminals = null;
        for (int i = 0, size = inv.getSizeInventory(); i < size; i++) {
            ItemStack stack = inv.getStackInSlot(i);
            if (stack.isEmpty()) {
                continue;
            }

            if (stack.getItem() == this.universalTerminal) {
                if (!universal.isEmpty()) {
                    return null;
                }
                universal = stack;
                continue;
            }

            if (!(stack.getItem() instanceof WirelessTerminalItem terminal)
                || terminal instanceof WirelessUniversalTerminalItem) {
                return null;
            }
            var definition = WirelessTerminalRegistry.ofItem(terminal);
            if (definition == null) return null;
            if (terminals == null) terminals = new ObjectOpenHashSet<>(size);
            if (!terminals.add(definition.id())) return null;
        }
        if (terminals == null) return null;
        if (!universal.isEmpty()) {
            for (String id : this.universalTerminal.getInstalledTerminalIds(universal)) {
                if (terminals.contains(id)) return null;
            }
        }
        return universal;
    }

    @Override
    public @NotNull ItemStack getCraftingResult(InventoryCrafting inv) {
        var base = findBase(inv);
        if (base == null) return ItemStack.EMPTY;
        var universal = base.isEmpty() ? new ItemStack(this.universalTerminal) : base.copy();
        universal.setCount(1);

        for (int i = 0, size = inv.getSizeInventory(); i < size; i++) {
            ItemStack stack = inv.getStackInSlot(i);
            if (stack.getItem() instanceof WirelessTerminalItem terminal && terminal != this.universalTerminal) {
                this.universalTerminal.addTerminal(universal, stack, terminal);
            }
        }

        return universal;
    }

    @Override
    public boolean canFit(int width, int height) {
        return width * height >= 1;
    }

    @Override
    public @NotNull ItemStack getRecipeOutput() {
        return new ItemStack(this.universalTerminal);
    }

    @Override
    public @NotNull NonNullList<ItemStack> getRemainingItems(@NotNull InventoryCrafting inv) {
        return ForgeHooks.defaultRecipeGetRemainingItems(inv);
    }
}
