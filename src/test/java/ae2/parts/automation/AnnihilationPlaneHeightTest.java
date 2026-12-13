package ae2.parts.automation;

import ae2.api.behaviors.PickupSink;
import ae2.api.behaviors.PickupStrategy;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.energy.IEnergySource;
import ae2.api.networking.ticking.TickRateModulation;
import ae2.util.HeightTestWorld;
import net.minecraft.entity.Entity;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AnnihilationPlaneHeightTest {
    private static AutoCloseable environment;
    @TempDir
    Path directory;

    @BeforeAll
    static void setup() throws Exception {
        environment = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void cleanup() throws Exception {
        environment.close();
    }

    @ParameterizedTest
    @CsvSource({"0,255", "-64,319"})
    void topDustModeDoesNotReplacePickupAtOtherHeightsOrWithABlockInFront(int minY, int maxY) throws Exception {
        var world = HeightTestWorld.create(minY, maxY, minY - 1, directory);
        var grid = (IGrid) Proxy.newProxyInstance(IGrid.class.getClassLoader(), new Class<?>[]{IGrid.class},
            (_, method, _) -> null);
        var node = (IGridNode) Proxy.newProxyInstance(IGridNode.class.getClassLoader(), new Class<?>[]{IGridNode.class},
            (_, method, _) -> method.getName().equals("grid") ? grid : null);
        for (int y : new int[]{minY, minY + 1, 254, 255, maxY - 1, maxY, maxY + 1}) {
            var part = HeightTestWorld.allocate(ProbePlane.class);
            var tile = new TileEntity() {};
            tile.setWorld(world);
            tile.setPos(new BlockPos(0, y, 0));
            part.setPartHostInfo(EnumFacing.UP, null, tile);
            var interval = AnnihilationPlanePart.class.getDeclaredField("workInterval");
            interval.setAccessible(true);
            interval.setLong(part, 2);
            part.pickups = 0;
            part.updateContinuousGeneration();
            assertEquals(y == maxY ? TickRateModulation.IDLE : TickRateModulation.SLEEP,
                part.tickingRequest(node, 2));
            assertEquals(y == maxY ? 0 : 1, part.pickups);
        }

        var part = HeightTestWorld.allocate(ProbePlane.class);
        var tile = new TileEntity() {};
        tile.setWorld(world);
        tile.setPos(new BlockPos(1, maxY, 1));
        part.setPartHostInfo(EnumFacing.UP, null, tile);
        var interval = AnnihilationPlanePart.class.getDeclaredField("workInterval");
        interval.setAccessible(true);
        interval.setLong(part, 2);
        part.updateContinuousGeneration();
        // A height implementation may expose a block beyond its reported maximum.
        world.maxY++;
        world.setBlockState(tile.getPos().up(), Blocks.STONE.getDefaultState(), 3);
        assertEquals(TickRateModulation.URGENT, part.tickingRequest(node, 2));
        assertEquals(1, part.pickups);
    }

    private static final class ProbePlane extends AnnihilationPlanePart {
        int pickups;

        private ProbePlane() {
            super(null);
        }

        @Override
        public boolean isActive() {
            return true;
        }

        @Override
        protected List<PickupStrategy> getPickupStrategies() {
            return List.of(new PickupStrategy() {
                @Override
                public void reset() {
                }

                @Override
                public boolean canPickUpEntity(Entity entity) {
                    return false;
                }

                @Override
                public boolean pickUpEntity(IEnergySource energy, PickupSink sink, Entity entity) {
                    return false;
                }

                @Override
                public Result tryPickup(IEnergySource energy, PickupSink sink) {
                    pickups++;
                    var tile = getTileEntity();
                    return tile.getWorld().isAirBlock(tile.getPos().up()) ? Result.CANT_PICKUP : Result.PICKED_UP;
                }
            });
        }
    }
}
