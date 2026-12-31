package ae2.container.implementations;

import ae2.container.AEBaseContainer;
import ae2.container.SlotSemantics;
import ae2.container.slot.AppEngSlot;
import ae2.tile.misc.TileIngredientBuffer;
import net.minecraft.entity.player.InventoryPlayer;

public class ContainerIngredientBuffer extends AEBaseContainer {
    public ContainerIngredientBuffer(InventoryPlayer ip, TileIngredientBuffer host) {
        super(ip, host);
        var inventory = host.getBuffer().createGuiWrapper();
        for (int index = 0, size = inventory.size(); index < size; index++) {
            addSlot(new AppEngSlot(inventory, index), SlotSemantics.STORAGE);
        }
        addPlayerInventorySlots(8, 112);
    }
}
