package ae2.server.services.compass;

import ae2.core.definitions.AEBlocks;
import ae2.util.HeightTestWorld;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompassWorldHeightTest {
    private static AutoCloseable environment;
    @TempDir
    Path directory;

    @BeforeAll
    static void setup() throws Exception {
        environment = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void cleanup() throws Exception {
        ServerCompassService.clearCache();
        environment.close();
    }

    @ParameterizedTest
    @CsvSource({"0,255", "-64,319"})
    void indexingPersistenceAndRemovalUseActualSectionBases(int minY, int maxY) throws Exception {
        for (int y : new int[]{minY, minY + 15, 127, 255, maxY - 15, maxY}) {
            var world = HeightTestWorld.create(minY, maxY, minY - 1, directory);
            var target = new BlockPos(7, y, 9);
            world.setBlockState(target, AEBlocks.MYSTERIOUS_CUBE.block().getDefaultState(), 3);
            ServerCompassService.updateArea(world, world.getChunk(0, 0));
            var region = CompassRegion.get(world, new ChunkPos(0, 0));
            assertTrue(region.hasCompassTarget(0, 0, y >> 4));
            var saved = region.writeToNBT(new NBTTagCompound());
            region.readFromNBT(saved);
            assertTrue(region.hasCompassTarget(0, 0, y >> 4));
            assertEquals(target, ServerCompassService.getClosestMeteorite(world, 0, 0, target, false).orElseThrow());

            world.setBlockState(target, Blocks.AIR.getDefaultState(), 3);
            ServerCompassService.notifyBlockChange(world, target);
            assertFalse(region.hasCompassTarget(0, 0, y >> 4));
            assertTrue(ServerCompassService.getClosestMeteorite(world, 0, 0, target, false).isEmpty());
            ServerCompassService.clearCache(world);
        }
    }
}
