package ae2.items.tools.powered;

import ae2.api.stacks.AEItemKey;
import ae2.container.GuiIds;
import ae2.helpers.WirelessCraftingTerminalGuiHost;
import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;

public class WirelessCraftingTerminalItem extends WirelessTerminalItem {

    public WirelessCraftingTerminalItem(double powerCapacity) {
        super(powerCapacity,
            "wireless_crafting_terminal",
            GuiIds.GuiKey.WIRELESS_CRAFTING_TERMINAL,
            ItemStack::new,
            WirelessCraftingTerminalGuiHost::new,
            WirelessTerminalDefinitionFactories.craftingContainer(),
            WirelessTerminalDefinitionFactories.craftingScreen(),
            "wireless_crafting_terminal",
            2,
            true);
    }

    @Override
    public AEItemKey getTerminalSwitchButtonIcon() {
        return AEItemKey.of(new ItemStack(Blocks.CRAFTING_TABLE));
    }
}
