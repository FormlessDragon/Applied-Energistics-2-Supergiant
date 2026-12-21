package ae2.worldgen.meteorite;

import ae2.core.definitions.AEBlocks;
import ae2.server.services.compass.ServerCompassService;
import ae2.util.HeightTestWorld;
import ae2.worldgen.MeteoriteWorldGen;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.common.util.Constants.NBT;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoriteCompletionTest {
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

    @Test
    void fillsGeneratedNeighborsAcrossNegativeRegionsAndResumesAfterReload() throws Exception {
        var world = HeightTestWorld.create(0, 127, 86, directory);
        var data = MeteoritesWorldData.get(world);
        // A seed-17 candidate next to a completion region boundary, with the meteorite extending north and west.
        int x = -15;
        int z = -33;
        data.markGenerated(x - 4, z - 4);
        data.markGenerated(x + 4, z + 4);
        data.markGenerated(x, z - 1);
        data.markGenerated(x + 1, z + 2);
        data.markGenerated(x + 5, z);
        var generator = new MeteoriteWorldGen();
        generator.generate(new Random(5), x, z, world, null, null);

        var saved = data.writeToNBT(new NBTTagCompound());
        var meteorites = saved.getTagList("meteorites", NBT.TAG_COMPOUND);
        assertEquals(1, meteorites.tagCount());
        var center = PlacedMeteoriteSettings.read(meteorites.getCompoundTagAt(0)).pos();
        assertEquals(AEBlocks.SKY_STONE_BLOCK.block(), world.getBlockState(center.north(4)).getBlock());
        assertFalse(data.hasGenerated(x - 1, z));
        var completed = saved.getTagList("completed", NBT.TAG_COMPOUND);
        assertEquals(1, completed.tagCount());
        assertEquals(center.toLong(), completed.getCompoundTagAt(0).getLong("meteorite"));
        // Original 9x9 row-major layout, including bits 0, 31, 40, 59 and 80.
        assertArrayEquals(new byte[]{1, 0, 0, -128, 0, 1, 0, 8, 0, 0, 1},
            completed.getCompoundTagAt(0).getByteArray("chunks"));

        var restored = new MeteoritesWorldData();
        restored.readFromNBT(saved);
        world.getPerWorldStorage().setData(MeteoritesWorldData.ID, restored);
        world.setBlockState(center.north(4), Blocks.AIR.getDefaultState(), 3);
        restored.completeChunk(world, x, z - 1, new Random(91));
        generator.generate(new Random(7), x, z, world, null, null);
        assertTrue(world.isAirBlock(center.north(4)));
        assertFalse(restored.isDirty());

        generator.generate(new Random(13), x - 1, z, world, null, null);
        assertTrue(restored.hasGenerated(x - 1, z));
        assertEquals(AEBlocks.SKY_STONE_BLOCK.block(), world.getBlockState(center.west(8)).getBlock());
    }

    @Test
    void nestedCompletionClaimsRemainingPiecesButNewMeteoritesWaitForTheNextSnapshot() throws Exception {
        var world = HeightTestWorld.create(0, 95, 80, directory);
        var data = MeteoritesWorldData.get(world);
        var first = meteoriteAt(20);
        var second = meteoriteAt(40);
        var late = meteoriteAt(60);
        data.addMeteorite(world, first);
        data.addMeteorite(world, second);

        data.completeChunk(world, -1, -1, new Random(17) {
            private boolean nested;

            @Override
            public int nextInt(int bound) {
                if (!nested) {
                    nested = true;
                    assertFalse(data.markChunkCompleted(first, -1, -1));
                    data.completeChunk(world, -1, -1, new Random(23));
                    assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(second.pos()).getBlock());
                    world.setBlockState(second.pos(), Blocks.AIR.getDefaultState(), 3);
                    data.addMeteorite(world, late);
                }
                return super.nextInt(bound);
            }
        });
        assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(first.pos()).getBlock());
        assertTrue(world.isAirBlock(second.pos()));
        assertEquals(Blocks.STONE, world.getBlockState(late.pos()).getBlock());
        data.completeChunk(world, -1, -1, new Random(31));
        assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(late.pos()).getBlock());
    }

    @Test
    void completionBitmapMatchesPieceFootprintAtAllOffsets() {
        var data = new MeteoritesWorldData();
        var settings = meteoriteAt(20);
        var piece = new MeteoriteStructurePiece(settings);
        for (int x = -7; x <= 5; x++) {
            for (int z = -7; z <= 5; z++) {
                assertEquals(piece.intersectsChunk(x, z), data.markChunkCompleted(settings, x, z));
                assertFalse(data.markChunkCompleted(settings, x, z));
            }
        }
    }

    private static PlacedMeteoriteSettings meteoriteAt(int y) {
        return new PlacedMeteoriteSettings(new BlockPos(-8, y, -8), 4, CraterType.NONE, FalloutMode.DEFAULT,
            false, false);
    }
}
