package ae2.container.interfaces;

import ae2.api.networking.security.IActionHost;
import ae2.api.storage.ITerminalHost;

/** Terminal menus that offer the network crafting status screen. */
public interface ICraftingStatusSource {
    ITerminalHost getHost();

    default boolean canOpenCraftingStatus() {
        var host = getHost();
        if (!(host instanceof IActionHost actionHost) || !host.getLinkStatus().connected()) {
            return false;
        }
        var node = actionHost.getActionableNode();
        return node != null && node.isActive();
    }
}
