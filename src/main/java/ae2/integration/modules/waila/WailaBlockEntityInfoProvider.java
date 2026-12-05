package ae2.integration.modules.waila;

import ae2.api.integrations.igtooltip.BlockTooltipTarget;
import ae2.api.integrations.igtooltip.TooltipContext;
import ae2.integration.modules.igtooltip.NetworkDebugProvider;
import ae2.integration.modules.igtooltip.TooltipProviderRegistry;
import mcp.mobius.waila.api.IWailaConfigHandler;
import mcp.mobius.waila.api.IWailaDataAccessor;
import mcp.mobius.waila.api.IWailaDataProvider;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.jetbrains.annotations.NotNull;

import java.util.List;

public final class WailaBlockEntityInfoProvider implements IWailaDataProvider {
    private static final String COLLECTED = "ae2:tooltip_data_collected";
    private final TooltipProviderRegistry providers;

    public WailaBlockEntityInfoProvider(boolean loadServerData, boolean loadClientBody) {
        this(new TooltipProviderRegistry(loadServerData, loadClientBody));
    }

    public WailaBlockEntityInfoProvider(TooltipProviderRegistry providers) {
        this.providers = providers;
    }

    private static Vec3d getHitLocation(IWailaDataAccessor accessor) {
        RayTraceResult hit = accessor.getMOP();
        if (hit != null && hit.hitVec != null) {
            return hit.hitVec;
        }
        BlockPos pos = accessor.getPosition();
        return pos == null ? Vec3d.ZERO : new Vec3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    @Override
    public @NotNull List<String> getWailaBody(ItemStack itemStack, List<String> currentToolTip,
                                              IWailaDataAccessor accessor, IWailaConfigHandler config) {
        var serverData = accessor.getNBTData();
        if (serverData == null) {
            serverData = new NBTTagCompound();
        }
        var target = new BlockTooltipTarget(accessor.getWorld(), accessor.getPosition(), accessor.getBlockState(),
            accessor.getTileEntity());
        var hitLocation = getHitLocation(accessor);
        var context = new TooltipContext(serverData, hitLocation, accessor.getPlayer());
        var builder = new WailaTooltipBuilder(currentToolTip);
        providers.buildBlockBody(target, context, builder);
        if (target.blockEntity() != null) {
            NetworkDebugProvider.addProbeInfoFromServerData(target.blockEntity(), hitLocation, serverData, builder);
        }
        return currentToolTip;
    }

    @Override
    public @NotNull NBTTagCompound getNBTData(EntityPlayerMP player, TileEntity te, NBTTagCompound tag,
                                              World world, BlockPos pos) {
        if (tag == null) {
            tag = new NBTTagCompound();
        }
        // Waila can dispatch the same provider through both the block and tile class hierarchy.
        if (!tag.getBoolean(COLLECTED)) {
            tag.setBoolean(COLLECTED, true);
            providers.collectBlockData(player, new BlockTooltipTarget(world, pos, world.getBlockState(pos), te), tag);
            if (te != null) {
                NetworkDebugProvider.provideServerData(player, te, tag);
            }
        }
        return tag;
    }
}
