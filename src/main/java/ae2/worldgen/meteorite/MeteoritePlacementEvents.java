package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteTerrain;
import ae2.api.features.MeteoriteWarmup;
import ae2.core.AEConfig;
import ae2.core.Tags;
import com.google.common.collect.MapMaker;
import net.minecraft.world.WorldServer;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.util.Map;

/** Resume saved work independently of whether further terrain generation occurs in this dimension. */
@Mod.EventBusSubscriber(modid = Tags.MOD_ID)
public final class MeteoritePlacementEvents {
    private static final Map<WorldServer, MeteoritesWorldData> ACTIVE = new MapMaker().weakKeys().makeMap();
    private static final int RECOVERY_STEPS = 4096;

    private MeteoritePlacementEvents() {
    }

    static void activate(WorldServer world, MeteoritesWorldData data) {
        ACTIVE.put(world, data);
    }

    @SubscribeEvent
    public static void onChunkLoad(ChunkEvent.Load event) {
        if (!(event.getWorld() instanceof WorldServer world)) return;
        var data = ACTIVE.get(world);
        if (data == null) return;
        var server = world.getMinecraftServer();
        if (server != null && !server.isCallingFromMinecraftThread()) return;
        data.wakePlacements(event.getChunk().x, event.getChunk().z);
    }

    @SubscribeEvent
    public static void onLoad(WorldEvent.Load event) {
        if (!(event.getWorld() instanceof WorldServer world)) return;
        // Check existing saves once, without creating a file or running the legacy importer on world load.
        var storage = world.getPerWorldStorage();
        if (storage.getOrLoadData(MeteoritesWorldData.class, MeteoritesWorldData.ID) instanceof MeteoritesWorldData data
            && data.pendingPlacementCount() > 0) {
            data.setPlacementWorldOpen(true);
            activate(world, data);
        }
    }

    @SubscribeEvent
    public static void onUnload(WorldEvent.Unload event) {
        if (!(event.getWorld() instanceof WorldServer world)) return;
        MeteoriteTerrain.unload(world);
        MeteoriteWarmup.clear(world);
        var data = ACTIVE.remove(world);
        if (data != null) data.setPlacementWorldOpen(false);
    }

    @SubscribeEvent
    public static void onTick(TickEvent.WorldTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !(event.world instanceof WorldServer world)) return;
        var data = ACTIVE.get(world);
        if (data == null || MeteoriteTerrain.managed(world)) return;
        if (world.getPerWorldStorage().getOrLoadData(MeteoritesWorldData.class, MeteoritesWorldData.ID) != data) {
            ACTIVE.remove(world, data);
            data.setPlacementWorldOpen(false);
            return;
        }
        int steps = AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick;
        data.tickPlacements(world, steps > 0 ? steps : RECOVERY_STEPS);
        if (data.pendingPlacementCount() == 0) ACTIVE.remove(world, data);
    }
}
