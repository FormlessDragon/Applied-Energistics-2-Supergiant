package ae2.worldgen.meteorite;

import ae2.core.Tags;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.event.entity.EntityJoinWorldEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;

/** A delayed crater must not sweep up items left in the area by players between ticks. */
@Mod.EventBusSubscriber(modid = Tags.MOD_ID)
public final class MeteoriteCraterDrops implements AutoCloseable {
    private static final ThreadLocal<MeteoriteCraterDrops> ACTIVE = new ThreadLocal<>();
    private final World world;
    private final AxisAlignedBB bounds;
    private @Nullable ArrayList<EntityItem> drops;
    private boolean writing;

    MeteoriteCraterDrops(World world, AxisAlignedBB bounds) {
        this.world = world;
        this.bounds = bounds;
        ACTIVE.set(this);
    }

    // A block callback can synchronously start another piece. Its drops belong to that piece alone.
    static @Nullable MeteoriteCraterDrops suspend() {
        var current = ACTIVE.get();
        if (current != null) ACTIVE.remove();
        return current;
    }

    static void restore(@Nullable MeteoriteCraterDrops previous) {
        if (previous != null) ACTIVE.set(previous);
    }

    @Override
    public void close() {
        ACTIVE.remove();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onJoin(EntityJoinWorldEvent event) {
        if (!(event.getEntity() instanceof EntityItem item)) return;
        var active = ACTIVE.get();
        // Chunk loading posts the same event, but its saved entities already belong to a chunk.
        if (active == null || !active.writing || event.getWorld() != active.world
            || item.addedToChunk || item.isAddedToWorld() || !active.eligible(item)) return;
        if (active.drops == null) active.drops = new ArrayList<>();
        active.drops.add(item);
    }

    private boolean eligible(EntityItem item) {
        return item.world == world && !item.isDead && item.getOwner() == null && item.getThrower() == null
            && bounds.intersects(item.getEntityBoundingBox());
    }

    void put(MeteoriteBlockPutter putter, BlockPos pos, IBlockState current, IBlockState state) {
        writing = true;
        try {
            putter.put(world, pos, current, state);
        } finally {
            writing = false;
            if (drops != null && !drops.isEmpty()) {
                try {
                    for (var item : drops) {
                        // Other handlers can cancel the spawn, move the item, or assign ownership.
                        if (item.isAddedToWorld() && eligible(item)) item.setDead();
                    }
                } finally {
                    drops.clear();
                }
            }
        }
    }
}
