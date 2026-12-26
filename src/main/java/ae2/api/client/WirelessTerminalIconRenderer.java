package ae2.api.client;

import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/** Draws the contents of a wireless universal terminal switch button after its background. */
@SideOnly(Side.CLIENT)
@FunctionalInterface
public interface WirelessTerminalIconRenderer {
    /**
     * The GUI transform is already positioned at the top left of the icon area, including any window scaling.
     * Draw in local coordinates within {@code width} and {@code height} and restore any render state you change.
     */
    void run(Minecraft minecraft, int width, int height, float partialTicks, boolean hovered, boolean enabled);
}
