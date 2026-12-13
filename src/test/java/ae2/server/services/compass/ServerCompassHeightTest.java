package ae2.server.services.compass;

import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ServerCompassHeightTest {
    @Test
    void targetsOutsideTheStorageArrayCanBeIndexedAndRemoved() {
        Bootstrap.register();
        var chunk = new SparseChunk();
        chunk.target = new BlockPos((chunk.x << 4) + 2, -51, (chunk.z << 4) + 7);
        assertEquals(List.of(chunk.target), ServerCompassService.findTargets(chunk, -4, null, Blocks.STONE));
        chunk.target = new BlockPos(chunk.target.getX(), 525, chunk.target.getZ());
        assertEquals(List.of(chunk.target), ServerCompassService.findTargets(chunk, 32, null, Blocks.STONE));
        assertEquals(List.of(), ServerCompassService.findTargets(chunk, -4, null, Blocks.STONE));

        var section = new ExtendedBlockStorage(512, false);
        section.set(2, 13, 7, Blocks.STONE.getDefaultState());
        assertEquals(List.of(chunk.target), ServerCompassService.findTargets(chunk, 32, section, Blocks.STONE));
    }

    private static final class SparseChunk extends Chunk {
        BlockPos target;

        private SparseChunk() {
            super(null, -7, 13);
        }

        @Override
        public IBlockState getBlockState(BlockPos pos) {
            return (pos.equals(target) ? Blocks.STONE : Blocks.AIR).getDefaultState();
        }
    }
}
