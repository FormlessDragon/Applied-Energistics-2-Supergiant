package ae2.api.integrations.igtooltip;

import net.minecraft.block.state.IBlockState;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

/**
 * A block snapshot, including blocks without a tile entity. No client-only or backend-specific types.
 */
public record BlockTooltipTarget(World world, BlockPos pos, IBlockState state, @Nullable TileEntity blockEntity) {
}
