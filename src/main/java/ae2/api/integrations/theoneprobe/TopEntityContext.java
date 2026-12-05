package ae2.api.integrations.theoneprobe;

import mcjty.theoneprobe.api.IProbeHitEntityData;
import mcjty.theoneprobe.api.IProbeInfo;
import mcjty.theoneprobe.api.ProbeMode;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.world.World;

/**
 * Actual TOP callback arguments. info is the current layout node. Valid only in this body callback.
 */
public record TopEntityContext(ProbeMode mode, IProbeInfo info, EntityPlayer player,
                               World world, Entity entity, IProbeHitEntityData hit) {
}
