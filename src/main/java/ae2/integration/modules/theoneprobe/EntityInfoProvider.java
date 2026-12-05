package ae2.integration.modules.theoneprobe;

import ae2.api.integrations.igtooltip.TooltipContext;
import ae2.api.integrations.theoneprobe.TopEntityContext;
import ae2.core.AppEng;
import ae2.integration.modules.igtooltip.TooltipProviderRegistry;
import mcjty.theoneprobe.api.IProbeHitEntityData;
import mcjty.theoneprobe.api.IProbeInfo;
import mcjty.theoneprobe.api.IProbeInfoEntityProvider;
import mcjty.theoneprobe.api.ProbeMode;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;

public final class EntityInfoProvider implements IProbeInfoEntityProvider {
    private final TooltipProviderRegistry providers;

    public EntityInfoProvider(TooltipProviderRegistry providers) {
        this.providers = providers;
    }

    @Override
    public String getID() {
        return AppEng.MOD_ID + ":entity";
    }

    @Override
    public void addProbeEntityInfo(ProbeMode mode, IProbeInfo probeInfo, EntityPlayer player, World world,
                                   Entity entity, IProbeHitEntityData hit) {
        var serverData = new NBTTagCompound();
        if (player instanceof EntityPlayerMP) {
            providers.collectEntityData(player, entity, serverData);
        }
        var context = new TooltipContext(serverData, hit.getHitVec(), player);
        var builder = new TopTooltipBuilder(new TopEntityContext(mode, probeInfo, player, world, entity, hit));
        providers.buildEntityBody(entity, context, builder);
    }
}
