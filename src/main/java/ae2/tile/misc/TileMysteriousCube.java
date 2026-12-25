package ae2.tile.misc;

import ae2.tile.AEBaseTile;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.Chunk;
import org.jetbrains.annotations.Nullable;

/**
 * This only exists as a tile entity to allow better tracking of it.
 */
public class TileMysteriousCube extends AEBaseTile {
    private @Nullable IBlockState installing;

    public TileMysteriousCube() {
        super();
    }

    /** Chunk.addTileEntity calls validate before the new chunk is visible to World queries. */
    public static TileMysteriousCube install(Chunk chunk, BlockPos pos, IBlockState state) {
        var tile = new TileMysteriousCube();
        tile.installing = state;
        try {
            chunk.addTileEntity(pos, tile);
            return tile;
        } finally {
            tile.installing = null;
        }
    }

    @Override
    protected @Nullable IBlockState getBlockState() {
        return installing == null ? super.getBlockState() : installing;
    }
}
