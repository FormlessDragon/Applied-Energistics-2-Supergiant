package ae2.tile.spatial;

import ae2.api.config.Actionable;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IManagedGridNode;
import ae2.api.networking.energy.IEnergyService;
import ae2.api.networking.events.GridSpatialEvent;
import ae2.api.networking.spatial.ISpatialService;
import ae2.items.storage.SpatialStorageCellItem;
import ae2.me.ManagedGridNode;
import ae2.util.HeightTestWorld;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpatialIOPortTransitionTest {
    @Test
    void eventUsesPortWorldButCellSwapsThePylonWorld() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            var portWorld = HeightTestWorld.allocate(WorldServer.class);
            var pylonWorld = HeightTestWorld.allocate(WorldServer.class);
            var min = new BlockPos(-8, 24, 4);
            var max = min.add(3, 3, 3);
            var spatial = proxy(ISpatialService.class, (_, method, _) -> switch (method.getName()) {
                case "hasRegion", "isValidRegion" -> true;
                case "getLevel" -> pylonWorld;
                case "getMin" -> min;
                case "getMax" -> max;
                case "requiredPower" -> 100L;
                default -> throw new AssertionError(method);
            });
            double[] spent = {0};
            var energy = proxy(IEnergyService.class, (_, _, args) -> {
                if (args[1] == Actionable.MODULATE) spent[0] += (double) args[0];
                return args[0];
            });
            var grid = proxy(IGrid.class, (_, method, args) -> switch (method.getName()) {
                case "getSpatialService" -> spatial;
                case "getEnergyService" -> energy;
                case "postEvent" -> {
                    assertSame(portWorld, ((GridSpatialEvent) args[0]).spatialIoLevel);
                    yield args[0];
                }
                default -> throw new AssertionError(method);
            });
            var node = proxy(IGridNode.class, (_, _, _) -> 42);
            var port = new TileSpatialIOPort() {
                @Override
                protected IManagedGridNode createMainNode() {
                    return new ManagedGridNode(this, (_, _) -> {}) {
                        @Override
                        public boolean isActive() {
                            return true;
                        }

                        @Override
                        public void ifPresent(BiConsumer<IGrid, IGridNode> action) {
                            action.accept(grid, node);
                        }
                    };
                }

                @Override
                public ItemStack getItemFromTile() {
                    return ItemStack.EMPTY;
                }

                @Override
                public void saveChanges() {
                }
            };
            port.setWorld(portWorld);
            var cell = new ItemStack(new SpatialStorageCellItem(2) {
                @Override
                public boolean doSpatialTransition(ItemStack stack, WorldServer world, BlockPos from, BlockPos to, int owner) {
                    assertSame(pylonWorld, world);
                    assertEquals(min, from);
                    assertEquals(max, to);
                    assertEquals(42, owner);
                    return true;
                }
            });
            port.getInternalInventory().setItemDirect(0, cell);
            var transition = TileSpatialIOPort.class.getDeclaredMethod("transition");
            transition.setAccessible(true);
            transition.invoke(port);
            assertEquals(100, spent[0]);
            assertTrue(port.getInternalInventory().getStackInSlot(0).isEmpty());
            assertSame(cell, port.getInternalInventory().getStackInSlot(1));
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
