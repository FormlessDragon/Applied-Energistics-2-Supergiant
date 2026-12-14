package ae2.api.client;

import ae2.client.gui.me.crafting.GuiCraftAmount;
import ae2.client.gui.widgets.NumberEntryWidget;
import net.minecraftforge.fml.common.eventhandler.Event;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/** Exposes the live amount after native controls have been installed. */
@SideOnly(Side.CLIENT)
public final class CraftAmountGuiInitEvent extends Event {
    private final GuiCraftAmount screen;
    private final NumberEntryWidget input;

    public CraftAmountGuiInitEvent(GuiCraftAmount screen, NumberEntryWidget input) {
        this.screen = screen;
        this.input = input;
    }

    public GuiCraftAmount screen() {
        return screen;
    }

    public long amount() {
        return input.getLongValue().orElse(0);
    }

    public boolean fillTo() {
        return input.startsWithEquals();
    }
}
