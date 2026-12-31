package ae2.container.implementations;

import ae2.api.cellterminal.CellTerminalBusTarget;
import ae2.api.cellterminal.CellTerminalCellSlotTarget;
import ae2.api.cellterminal.CellTerminalContainerHost;
import ae2.api.cellterminal.CellTerminalTargetLocator;
import ae2.api.cellterminal.CellTerminalUpgradeSnapshot;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.storage.cells.CellState;
import ae2.cellterminal.server.CellTerminalSession;
import ae2.cellterminal.server.CellTerminalSnapshot;
import ae2.container.SlotSemantics;
import ae2.container.slot.AppEngSlot;
import ae2.util.HeightTestWorld;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.CombinedInternalInventory;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CellTerminalInventoryViewTest {
    @Test
    void selectedUpgradeSlotsReadOneSnapshotPerRefreshAndClearOnRemoval() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            class Host extends TileEntity implements CellTerminalContainerHost {
                @Override public IGridNode getGridNode() { return null; }
                @Override public InternalInventory getTempCellStorage() { return InternalInventory.empty(); }
            }
            var player = HeightTestWorld.allocate(EntityPlayerMP.class);
            player.world = HeightTestWorld.allocate(WorldServer.class);
            player.inventory = new InventoryPlayer(player);
            var menu = new ContainerCellTerminal(player.inventory, new Host());
            var locator = new CellTerminalTargetLocator(new ResourceLocation("ae2:test"), 0, BlockPos.ORIGIN, null);
            int[] reads = {0};
            var bus = (CellTerminalBusTarget) Proxy.newProxyInstance(CellTerminalBusTarget.class.getClassLoader(),
                new Class<?>[]{CellTerminalBusTarget.class}, (_, method, _) -> switch (method.getName()) {
                    case "locator" -> locator;
                    case "stableTargetId" -> "test";
                    case "getUpgradeSnapshot" -> new CellTerminalUpgradeSnapshot(Collections.nCopies(8,
                        new ItemStack(++reads[0] == 1 ? Items.DIAMOND : Items.APPLE)));
                    default -> throw new AssertionError(method);
                });
            setField(menu, "lastSnapshot", new CellTerminalSnapshot("test", 1, List.of(), List.of(bus), List.of()));
            setField(menu, "selectedTargetId", "test");
            setField(menu, "selectedTargetLocator", locator);
            var refresh = ContainerCellTerminal.class.getDeclaredMethod("updateTargetUpgradeSlots");
            refresh.setAccessible(true);
            var slots = menu.getSlots(SlotSemantics.CELL_TERMINAL_TARGET_UPGRADE);
            assertEquals(8, slots.size());
            var view = ((AppEngSlot) slots.getFirst()).getInventory();
            refresh.invoke(menu);
            for (int i = 0; i < slots.size(); i++) {
                assertSame(Items.DIAMOND, view.getStackInSlot(i).getItem());
            }
            assertEquals(1, reads[0]);
            refresh.invoke(menu);
            assertSame(Items.APPLE, view.getStackInSlot(7).getItem());
            assertEquals(2, reads[0]);
            setField(menu, "lastSnapshot", new CellTerminalSnapshot("test", 2, List.of(), List.of(), List.of()));
            refresh.invoke(menu);
            assertTrue(view.getStackInSlot(7).isEmpty());
            assertFalse(((AppEngSlot) slots.getFirst()).isSlotEnabled());
        }
    }

    private static void setField(ContainerCellTerminal menu, String name, Object value) throws Exception {
        var field = ContainerCellTerminal.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(menu, value);
    }

    @Test
    void cellStatisticsUseOneInventoryPerEntry() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            int[] reads = {0};
            var slot = (CellTerminalCellSlotTarget) Proxy.newProxyInstance(CellTerminalCellSlotTarget.class.getClassLoader(),
                new Class<?>[]{CellTerminalCellSlotTarget.class}, (_, method, _) -> switch (method.getName()) {
                    case "getCellInventory" -> {
                        reads[0]++;
                        yield null;
                    }
                    case "getCellStack" -> ItemStack.EMPTY;
                    case "isMounted" -> false;
                    case "getCellState" -> CellState.ABSENT;
                    case "slotIndex" -> 0;
                    default -> throw new AssertionError(method);
                });
            CellTerminalClientState.CellSlotEntry.fromTarget(slot, CellTerminalClientState.CellTerminalTab.SUBNETS,
                null, null, -1, "test",
                new CellTerminalTargetLocator(new ResourceLocation("ae2:test"), 0, BlockPos.ORIGIN, null));
            assertEquals(1, reads[0]);
        }
    }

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
            setField(menu, "session", session);
            menu.onSlotChange(menu.getSlots(SlotSemantics.CELL_TERMINAL_TARGET_UPGRADE).getFirst());
            assertEquals(0, session.getCacheRevision());
            menu.onSlotChange(menu.getSlots(SlotSemantics.TEMP_CELL).getFirst());
            assertEquals(1, session.getCacheRevision());
            assertEquals(1, host.requests);
        }
    }
}
