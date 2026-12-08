package ae2.integration.modules.waila;

import ae2.api.integrations.igtooltip.TooltipContext;
import ae2.integration.modules.igtooltip.TooltipProviderRegistry;
import mcp.mobius.waila.api.IWailaConfigHandler;
import mcp.mobius.waila.api.IWailaEntityAccessor;
import mcp.mobius.waila.api.IWailaEntityProvider;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.jetbrains.annotations.NotNull;

import java.util.List;

public final class WailaEntityInfoProvider implements IWailaEntityProvider {
    private static final String COLLECTED = "ae2:entity_tooltip_data_collected";
    private final TooltipProviderRegistry providers;

    public WailaEntityInfoProvider(TooltipProviderRegistry providers) {
        this.providers = providers;
    }

    @Override
    public @NotNull List<String> getWailaBody(Entity entity, List<String> tooltip,
                                              IWailaEntityAccessor accessor, IWailaConfigHandler config) {
        var data = accessor.getNBTData();
        if (data == null) {
            data = new NBTTagCompound();
        }
        var hit = accessor.getMOP();
        var hitLocation = hit != null && hit.hitVec != null ? hit.hitVec : Vec3d.ZERO;
        providers.buildEntityBody(entity, new TooltipContext(data, hitLocation, accessor.getPlayer()),
            new WailaTooltipBuilder(tooltip));
        return tooltip;
    }

    @Override
    public @NotNull NBTTagCompound getNBTData(EntityPlayerMP player, Entity entity, NBTTagCompound tag, World world) {
        if (tag == null) {
            tag = new NBTTagCompound();
        }
        if (!tag.getBoolean(COLLECTED)) {
            tag.setBoolean(COLLECTED, true);
            providers.collectEntityData(player, entity, tag);
        }
        return tag;
    }
}
