package ae2.worldgen.meteorite;

import ae2.core.definitions.AEBlocks;
import ae2.server.services.compass.ServerCompassService;
import ae2.util.HeightTestWorld;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoriteWorldHeightTest {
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
    @CsvSource({"0,255,32", "-64,319,-32", "-64,319,288"})
    void automaticPlacementUsesTerrainBelowZeroAndAbove255(int minY, int maxY, int groundY) throws Exception {
        var world = HeightTestWorld.create(minY, maxY, groundY, directory);
        var data = MeteoritesWorldData.get(world);
        assertTrue(MeteoriteStructure.forceSpawn(world, 0, 0, new Random(19), data));
        var saved = data.writeToNBT(new NBTTagCompound());
        var rows = saved.getTagList("meteorites", 10);
        assertEquals(1, rows.tagCount());
        var settings = PlacedMeteoriteSettings.read(rows.getCompoundTagAt(0));
        assertTrue(settings.pos().getY() < groundY);
        if (groundY < 0) assertTrue(settings.pos().getY() < 0);
        if (groundY > 255) assertTrue(settings.pos().getY() > 255);
        assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(settings.pos()).getBlock());
        assertEquals(settings.pos(), ServerCompassService.getClosestMeteorite(world, 0, 0, settings.pos(), false).orElseThrow());
        ServerCompassService.clearCache(world);
    }

    @ParameterizedTest
    @CsvSource({"0,255", "-64,319"})
    void generationCompassRemovalAndCompletionSurviveBothWorldRanges(int minY, int maxY) throws Exception {
        for (int y : new int[]{minY + 12, 63, maxY - 12}) {
            for (var crater : new CraterType[]{CraterType.NONE, CraterType.NORMAL, CraterType.WATER}) {
                var world = HeightTestWorld.create(minY, maxY, Math.min(maxY, y + 12), directory);
                assertEquals(maxY + 1, world.getHeight());
                assertEquals(maxY + 1, world.getActualHeight());
                var center = new BlockPos(8, y, 8);
                var settings = new PlacedMeteoriteSettings(center, 4, crater, FalloutMode.DEFAULT, false,
                    crater == CraterType.WATER && y < world.getSeaLevel());
                var rows = new NBTTagList();
                rows.appendTag(settings.write(new NBTTagCompound()));
                var root = new NBTTagCompound();
                root.setTag("meteorites", rows);
                var data = new MeteoritesWorldData();
                data.readFromNBT(root);
                world.getPerWorldStorage().setData(MeteoritesWorldData.ID, data);

                data.completeChunk(world, 0, 0, new Random(19));
                assertTrue(data.hasGenerated(0, 0));
                assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(center).getBlock());
                assertTrue(world.changes.values().contains(AEBlocks.SKY_STONE_BLOCK.block().getDefaultState()));
                assertEquals(center, ServerCompassService.getClosestMeteorite(world, 0, 0, center, false).orElseThrow());
                var snapshot = new NBTTagCompound();
                data.writeToNBT(snapshot);
                data.readFromNBT(snapshot);
                int changed = world.changes.size();
                data.completeChunk(world, 0, 0, new Random(991));
                assertEquals(changed, world.changes.size());
                assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(center).getBlock());

                world.setBlockState(center, Blocks.AIR.getDefaultState(), 3);
                ServerCompassService.notifyBlockChange(world, center);
                assertFalse(ServerCompassService.getClosestMeteorite(world, 0, 0, center, false).isPresent());
                ServerCompassService.clearCache(world);
            }
        }
    }
}
