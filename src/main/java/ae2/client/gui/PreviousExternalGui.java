package ae2.client.gui;

import ae2.container.AEBaseContainer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.inventory.Container;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.jetbrains.annotations.Nullable;

@SideOnly(Side.CLIENT)
public final class PreviousExternalGui {
    @Nullable
    private static GuiScreen previousScreen;

    private PreviousExternalGui() {
    }

    public static void capture(@Nullable GuiScreen screen) {
        if (screen != null) {
            previousScreen = screen;
        }
    }

    public static void captureExternal(@Nullable GuiScreen screen) {
        if (screen == null
            || screen instanceof AEBaseGui<?>
            || (screen instanceof GuiContainer container && container.inventorySlots instanceof AEBaseContainer)) {
            return;
        }

        previousScreen = screen;
    }

    public static void restore(Minecraft minecraft, int windowId) {
        GuiScreen screen = previousScreen;
        previousScreen = null;

        if (minecraft.player != null) {
            if (screen instanceof GuiContainer guiContainer) {
                Container container = guiContainer.inventorySlots;
                container.windowId = windowId;
                minecraft.player.openContainer = container;
            } else if (screen == null && minecraft.player.inventoryContainer.windowId == windowId) {
                minecraft.player.openContainer = minecraft.player.inventoryContainer;
            }
        }

        minecraft.displayGuiScreen(screen);
    }

    public static void clear() {
        previousScreen = null;
    }
}
