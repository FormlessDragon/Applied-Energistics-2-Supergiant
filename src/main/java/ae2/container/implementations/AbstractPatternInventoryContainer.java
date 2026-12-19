package ae2.container.implementations;

import ae2.container.AEBaseContainer;
import ae2.container.guisync.GuiSync;
import ae2.core.gui.PatternContainerGuiReturnContext;
import ae2.helpers.patternprovider.PatternContainer;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.tileentity.TileEntity;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public abstract class AbstractPatternInventoryContainer extends AEBaseContainer {
    @GuiSync(12)
    public boolean remote;

    protected AbstractPatternInventoryContainer(InventoryPlayer inventory, PatternContainer host) {
        super(inventory, host);
        this.remote = PatternContainerGuiReturnContext.isOpeningFromPatternAccessTerminal(inventory.player);
    }

    public static @Nullable AbstractPatternInventoryContainer remoteParentOf(AEBaseContainer child) {
        if (child.getReturnToContainerOverride() instanceof AbstractPatternInventoryContainer parent
            && parent.remote && parent.getPlayer() == child.getPlayer() && parent.getTarget() == child.getTarget()) {
            return parent;
        }
        return null;
    }

    @Override
    public boolean hasExternalGuiReturn() {
        return remote || super.hasExternalGuiReturn();
    }

    @Override
    protected boolean canInteractiveDistance(@NotNull EntityPlayer player, @NotNull TileEntity tile) {
        // AEBaseContainer already checks that the tile is valid and in the player's world.
        return remote ? player.world.isBlockLoaded(tile.getPos()) : super.canInteractiveDistance(player, tile);
    }
}
