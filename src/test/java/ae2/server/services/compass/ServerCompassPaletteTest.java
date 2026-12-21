package ae2.server.services.compass;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.init.Bootstrap;
import net.minecraft.util.BitArray;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.BlockStateContainer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ServerCompassPaletteTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 5, 6, 7, 8})
    void missesSkipAllStorageReadsAndTheLastPaletteEntryStillMatches(int bits) throws Exception {
        var chunk = new Chunk(null, -2, 1);
        var section = new ExtendedBlockStorage(-48, false);
        // Air occupies slot zero. Leave exactly one free slot in the local palette.
        fill(section, (1 << bits) - 2);
        var storage = countReads(section);
        assertEquals(List.of(), ServerCompassService.findTargets(chunk, -3, section, Blocks.STONE));
        assertEquals(0, storage.reads);

        section.set(15, 15, 15, Blocks.STONE.getDefaultState());
        assertEquals((1 << bits) - 1, storage.getAt(4095));
        section.set(0, 15, 2, Blocks.STONE.getDefaultState());
        section.set(0, 1, 14, Blocks.STONE.getDefaultState());
        storage.reads = 0;
        assertEquals(List.of(new BlockPos(-32, -47, 30), new BlockPos(-32, -33, 18), new BlockPos(-17, -33, 31)),
            ServerCompassService.findTargets(chunk, -3, section, Blocks.STONE));
        assertEquals(4096, storage.reads);

        section.set(15, 15, 15, Blocks.AIR.getDefaultState());
        section.set(0, 15, 2, Blocks.AIR.getDefaultState());
        section.set(0, 1, 14, Blocks.AIR.getDefaultState());
        assertEquals(List.of(), ServerCompassService.findTargets(chunk, -3, section, Blocks.STONE));
    }

    @Test
    void registryPaletteFallsBackToTheFullScan() throws Exception {
        var section = new ExtendedBlockStorage(0, false);
        fill(section, 256);
        section.set(1, 2, 3, Blocks.STONE.getDefaultState());
        var storage = countReads(section);
        assertEquals(List.of(new BlockPos(1, 2, 3)),
            ServerCompassService.findTargets(new Chunk(null, 0, 0), 0, section, Blocks.STONE));
        assertEquals(4096, storage.reads);
    }

    @Test
    void aNullPaletteEntryDoesNotHideLaterStates() {
        var section = new ExtendedBlockStorage(0, false);
        section.getData().set(0, 0, 0, null);
        section.set(1, 2, 3, Blocks.STONE.getDefaultState());
        assertEquals(List.of(new BlockPos(1, 2, 3)),
            ServerCompassService.findTargets(new Chunk(null, 0, 0), 0, section, Blocks.STONE));
    }

    @Test
    void customStorageCanExposeTargetsOutsideItsPalette() {
        var section = new ExtendedBlockStorage(0, false) {
            @Override
            public IBlockState get(int x, int y, int z) {
                return x == 1 && y == 2 && z == 3 ? Blocks.STONE.getDefaultState() : super.get(x, y, z);
            }
        };
        assertEquals(List.of(new BlockPos(1, 2, 3)),
            ServerCompassService.findTargets(new Chunk(null, 0, 0), 0, section, Blocks.STONE));
    }

    private static void fill(ExtendedBlockStorage section, int count) {
        int index = 0;
        for (Block block : Block.REGISTRY) {
            if (block == Blocks.AIR || block == Blocks.STONE) continue;
            for (var state : block.getBlockState().getValidStates()) {
                section.set(index & 15, 0, index >> 4, state);
                if (++index == count) return;
            }
        }
        throw new AssertionError("Insufficient states for the test palette");
    }

    private static CountingStorage countReads(ExtendedBlockStorage section) throws Exception {
        var field = BlockStateContainer.class.getDeclaredField("storage");
        field.setAccessible(true);
        var original = (BitArray) field.get(section.getData());
        var words = original.getBackingLongArray();
        var storage = new CountingStorage(words.length * Long.SIZE / 4096);
        System.arraycopy(words, 0, storage.getBackingLongArray(), 0, words.length);
        field.set(section.getData(), storage);
        return storage;
    }

    private static final class CountingStorage extends BitArray {
        int reads;

        CountingStorage(int bits) {
            super(bits, 4096);
        }

        @Override
        public int getAt(int index) {
            reads++;
            return super.getAt(index);
        }
    }
}
