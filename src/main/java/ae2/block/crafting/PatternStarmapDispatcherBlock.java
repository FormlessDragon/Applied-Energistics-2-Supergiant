package ae2.block.crafting;

import ae2.api.orientation.IOrientationStrategy;
import ae2.api.orientation.OrientationStrategies;
import ae2.block.AEBaseTileBlock;
import ae2.container.GuiIds;
import ae2.core.gui.GuiOpener;
import ae2.tile.crafting.TilePatternStarmapDispatcher;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

public final class PatternStarmapDispatcherBlock extends AEBaseTileBlock<TilePatternStarmapDispatcher> {
    public PatternStarmapDispatcherBlock() {
        super(Material.IRON);
        setOpaque();
        setFullSize();
        setHardness(2.2F);
        setResistance(11);
        setTileEntity(TilePatternStarmapDispatcher.class);
    }

    @Override
    public IOrientationStrategy getOrientationStrategy() {
        return OrientationStrategies.full();
    }

    @Override
    public boolean onBlockActivated(World world, BlockPos pos, IBlockState state, EntityPlayer player, EnumHand hand,
                                    EnumFacing face, float x, float y, float z) {
        if (super.onBlockActivated(world, pos, state, player, hand, face, x, y, z)) return true;
        var dispatcher = getTileEntity(world, pos);
        if (dispatcher == null) return false;
        if (!world.isRemote) GuiOpener.openGui(player, GuiIds.GuiKey.PATTERN_STARMAP_DISPATCHER, dispatcher);
        return true;
    }
}
