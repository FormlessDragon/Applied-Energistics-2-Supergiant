package ae2.container.implementations;

import ae2.api.cellterminal.CellTerminalContainerHost;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.cellterminal.server.CellTerminalSession;
import ae2.container.SlotSemantics;
import ae2.util.HeightTestWorld;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.CombinedInternalInventory;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CellTerminalInventoryViewTest {
    @Test
    void tempSlotsInvalidateTheSessionWithoutLookingUpAnotherInventory() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            class Host extends TileEntity implements CellTerminalContainerHost {
                final InternalInventory cells = new AppEngInternalInventory(2);
                int requests;

                @Override public IGridNode getGridNode() { return null; }

                @Override public InternalInventory getTempCellStorage() {
                    requests++;
                    return new CombinedInternalInventory(cells);
                }
            }
            var host = new Host();
            var player = HeightTestWorld.allocate(EntityPlayerMP.class);
            player.world = HeightTestWorld.allocate(WorldServer.class);
            player.inventory = new InventoryPlayer(player);
            var menu = new ContainerCellTerminal(player.inventory, host);
            var grid = (IGrid) Proxy.newProxyInstance(IGrid.class.getClassLoader(), new Class<?>[]{IGrid.class},
                (_, method, _) -> { throw new AssertionError(method); });
            var session = new CellTerminalSession(grid);
            var field = ContainerCellTerminal.class.getDeclaredField("session");
            field.setAccessible(true);
            field.set(menu, session);
            menu.onSlotChange(menu.getSlots(SlotSemantics.CELL_TERMINAL_TARGET_UPGRADE).getFirst());
            assertEquals(0, session.getCacheRevision());
            menu.onSlotChange(menu.getSlots(SlotSemantics.TEMP_CELL).getFirst());
            assertEquals(1, session.getCacheRevision());
            assertEquals(1, host.requests);
        }
    }
}
