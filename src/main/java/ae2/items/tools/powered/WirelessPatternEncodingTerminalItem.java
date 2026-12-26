package ae2.items.tools.powered;

import ae2.api.stacks.AEItemKey;
import ae2.container.GuiIds;
import ae2.core.definitions.AEItems;
import ae2.helpers.WirelessPatternEncodingTerminalGuiHost;
import net.minecraft.item.ItemStack;

public class WirelessPatternEncodingTerminalItem extends WirelessTerminalItem {

    public WirelessPatternEncodingTerminalItem(double powerCapacity) {
        super(powerCapacity,
            "wireless_pattern_encoding_terminal",
            GuiIds.GuiKey.WIRELESS_PATTERN_ENCODING_TERMINAL,
            ItemStack::new,
            WirelessPatternEncodingTerminalGuiHost::new,
            WirelessTerminalDefinitionFactories.patternEncodingContainer(),
            WirelessTerminalDefinitionFactories.patternEncodingScreen(),
            "wireless_pattern_encoding_terminal",
            2,
            true);
    }

    @Override
    public AEItemKey getTerminalSwitchButtonIcon() {
        return AEItemKey.of(AEItems.BLANK_PATTERN.item());
    }
}
