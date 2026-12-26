package ae2.items.tools.powered;

import ae2.client.gui.me.items.PatternEncodingAccessIconRenderer;
import ae2.container.GuiIds;
import ae2.helpers.WirelessPEATerminalGuiHost;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

public class WirelessPEATerminalItem extends WirelessTerminalItem {

    public WirelessPEATerminalItem(double powerCapacity) {
        super(powerCapacity,
            "wireless_pattern_encoding_access_terminal",
            GuiIds.GuiKey.WIRELESS_PEA_TERMINAL,
            ItemStack::new,
            WirelessPEATerminalGuiHost::new,
            WirelessTerminalDefinitionFactories.patternEncodingAccessContainer(),
            WirelessTerminalDefinitionFactories.patternEncodingAccessScreen(),
            "wireless_pattern_encoding_access_terminal",
            2,
            true);
    }

    @Override
    public TerminalSwitchButtonStyle getTerminalSwitchButtonStyle() {
        return TerminalSwitchButtonStyle.CUSTOM;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public Object getTerminalSwitchButtonIcon() {
        return PatternEncodingAccessIconRenderer.INSTANCE;
    }
}
