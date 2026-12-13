package ae2.spatial;

import ae2.server.services.compass.ServerCompassService;
import ae2.util.HeightTestWorld;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SpatialWorldHeightTest {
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
    void sectionFillingAndSpatialSwapWorkAtBothEndsOfTheWorld(int minY, int maxY) throws Exception {
        var world = HeightTestWorld.create(minY, maxY, minY - 1, directory);
        var chunk = world.getChunk(0, 0);
        SpatialStorageChunkGenerator.fillSections(chunk, Blocks.STONE.getDefaultState(), false);
        var sections = chunk.getBlockStorageArray();
        assertEquals((maxY - minY + 1) / 16, sections.length);
        for (int i = 0, size = sections.length; i < size; i++) {
            assertEquals(minY + i * 16, sections[i].getYLocation());
            assertEquals(Blocks.STONE, sections[i].get(0, 0, 0).getBlock());
            assertEquals(Blocks.STONE, sections[i].get(15, 15, 15).getBlock());
        }

        world = HeightTestWorld.create(minY, maxY, minY - 1, directory);
        var from = new BlockPos(1, minY, 1);
        var to = new BlockPos(17, maxY - 1, 1);
        world.setBlockState(from, Blocks.STONE.getDefaultState(), 3);
        world.setBlockState(from.up(), Blocks.GLASS.getDefaultState(), 3);
        world.setBlockState(to, Blocks.GOLD_BLOCK.getDefaultState(), 3);
        world.setBlockState(to.up(), Blocks.DIRT.getDefaultState(), 3);
        var source = new CachedPlane(world, from.getX(), from.getY(), from.getZ(), from.getX(), from.getY() + 1, from.getZ());
        var target = new CachedPlane(world, to.getX(), to.getY(), to.getZ(), to.getX(), to.getY() + 1, to.getZ());
        source.swap(target);
        assertEquals(Blocks.GOLD_BLOCK, world.getBlockState(from).getBlock());
        assertEquals(Blocks.DIRT, world.getBlockState(from.up()).getBlock());
        assertEquals(Blocks.STONE, world.getBlockState(to).getBlock());
        assertEquals(Blocks.GLASS, world.getBlockState(to.up()).getBlock());
    }
}
