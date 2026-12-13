package ae2.worldgen.meteorite;

import ae2.worldgen.meteorite.fallout.FalloutMode;
import net.minecraft.init.Bootstrap;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoriteHeightTest {
    @Test
    void chunkIntersectionDependsOnHorizontalExtentAtEveryAltitude() {
        Bootstrap.register();
        for (int y : new int[]{-1024, -64, 0, 255, 256, 1024}) {
            var piece = new MeteoriteStructurePiece(new BlockPos(8, y, 8), 4, CraterType.NONE,
                FalloutMode.DEFAULT, false, false);
            assertTrue(piece.intersectsChunk(0, 0));
            assertTrue(piece.intersectsChunk(-4, 4));
            assertFalse(piece.intersectsChunk(5, 0));
        }
    }
}
