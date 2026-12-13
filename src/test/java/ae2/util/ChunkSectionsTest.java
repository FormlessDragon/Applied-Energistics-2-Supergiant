package ae2.util;

import net.minecraft.init.Bootstrap;
import net.minecraft.init.Blocks;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class ChunkSectionsTest {
    @Test
    void storageArrayOrderDoesNotDetermineWorldAltitude() {
        Bootstrap.register();
        var low = new ExtendedBlockStorage(-64, false);
        var high = new ExtendedBlockStorage(512, false);
        low.set(0, 0, 0, Blocks.STONE.getDefaultState());
        high.set(0, 0, 0, Blocks.STONE.getDefaultState());
        var chunk = new SectionChunk(high, low, null);
        assertSame(low, ChunkSections.find(chunk, -4));
        assertSame(high, ChunkSections.find(chunk, 32));
        assertNull(ChunkSections.find(chunk, 0));
        assertEquals(-64, ChunkSections.minBlockY(chunk, 0));
        assertEquals(527, ChunkSections.maxBlockY(chunk, 0));
        assertEquals(1024, ChunkSections.maxBlockY(chunk, 1024));
        assertEquals(-200, ChunkSections.minBlockY(new SectionChunk(), -200));
    }

    private static final class SectionChunk extends Chunk {
        private final ExtendedBlockStorage[] sections;

        SectionChunk(ExtendedBlockStorage... sections) {
            super(null, 0, 0);
            this.sections = sections;
        }

        @Override
        public ExtendedBlockStorage[] getBlockStorageArray() {
            return sections;
        }
    }
}
