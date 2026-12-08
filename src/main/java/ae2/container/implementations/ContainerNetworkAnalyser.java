package ae2.container.implementations;

import ae2.api.implementations.guiobjects.ItemGuiHost;
import ae2.container.AEBaseContainer;
import ae2.items.tools.NetworkAnalyserConfig;
import ae2.items.tools.NetworkAnalyserItem;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.item.ItemStack;

public class ContainerNetworkAnalyser extends AEBaseContainer {
    private final ItemGuiHost<?> host;

    public ContainerNetworkAnalyser(InventoryPlayer playerInventory, ItemGuiHost<?> host) {
        super(playerInventory, host);
        this.host = host;
    }

    public NetworkAnalyserConfig getConfig() {
        ItemStack stack = this.host.getItemStack();
        return NetworkAnalyserItem.getConfig(stack);
    }

    public void saveConfig(NetworkAnalyserConfig config) {
        ItemStack stack = this.host.getItemStack();
        if (stack.getItem() instanceof NetworkAnalyserItem) {
            NetworkAnalyserItem.setConfig(stack, config);
        }
    }
}
