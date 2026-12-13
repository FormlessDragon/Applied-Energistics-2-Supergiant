package ae2.spatial;

import net.minecraft.init.Bootstrap;
import net.minecraft.init.Blocks;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class SpatialStorageHeightTest {
    @Test
    void generatorUsesStorageCapacityAndRetainsExistingSectionCoordinates() {
        Bootstrap.register();
        var chunk = new ExtendedChunk();
        // An existing middle section can also supply the origin for leading empty sections.
        chunk.sections[5] = new ExtendedBlockStorage(16, false);
        SpatialStorageChunkGenerator.fillSections(chunk, Blocks.STONE.getDefaultState(), false);
        assertEquals(-64, chunk.sections[0].getYLocation());
        assertEquals(432, chunk.sections[31].getYLocation());
        for (var section : chunk.sections) {
            assertNotNull(section);
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        assertEquals(Blocks.STONE, section.get(x, y, z).getBlock());
                    }
                }
            }
        }
        var unshifted = new ExtendedChunk();
        SpatialStorageChunkGenerator.fillSections(unshifted, Blocks.STONE.getDefaultState(), false);
        assertEquals(0, unshifted.sections[0].getYLocation());
        assertEquals(496, unshifted.sections[31].getYLocation());
    }

    private static final class ExtendedChunk extends Chunk {
        final ExtendedBlockStorage[] sections = new ExtendedBlockStorage[32];

        private ExtendedChunk() {
            super(null, 0, 0);
        }

        @Override
        public ExtendedBlockStorage[] getBlockStorageArray() {
            return sections;
        }
    }
}
