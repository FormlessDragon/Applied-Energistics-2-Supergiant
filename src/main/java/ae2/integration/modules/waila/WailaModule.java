package ae2.integration.modules.waila;

import ae2.integration.modules.igtooltip.TooltipProviderRegistry;
import mcp.mobius.waila.api.IWailaRegistrar;
import net.minecraft.block.Block;
import net.minecraft.entity.Entity;

@SuppressWarnings("unused")
public final class WailaModule {
    private WailaModule() {
    }

    public static void register(IWailaRegistrar registrar) {
        var bodies = new TooltipProviderRegistry(false, true);
        registrar.registerBodyProvider(new WailaBlockEntityInfoProvider(bodies), Block.class);
        registrar.registerBodyProvider(new WailaEntityInfoProvider(bodies), Entity.class);

        var data = new TooltipProviderRegistry(true, false);
        var blockDataProvider = new WailaBlockEntityInfoProvider(data);
        for (var type : data.blockDataTypes()) {
            registrar.registerNBTProvider(blockDataProvider, type);
        }
        var entityDataProvider = new WailaEntityInfoProvider(data);
        for (var type : data.entityDataTypes()) {
            registrar.registerNBTProvider(entityDataProvider, type);
        }
    }
}
