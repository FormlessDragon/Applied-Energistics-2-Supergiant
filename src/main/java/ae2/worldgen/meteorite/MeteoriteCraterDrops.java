package ae2.worldgen.meteorite;

import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;

/** Track the block-drop producer only. Player tosses, loaded items and unrelated joins never participate. */
public final class MeteoriteCraterDrops implements AutoCloseable {
    private static final ThreadLocal<MeteoriteCraterDrops> ACTIVE = new ThreadLocal<>();
    private final World world;
    private @Nullable ArrayList<Drop> drops;
    private boolean writing;

    MeteoriteCraterDrops(World world) {
        this.world = world;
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

    /** Called just before Block.spawnAsEntity submits a fresh drop to the world. */
    public static void recordBlockDrop(Entity entity) {
        var active = ACTIVE.get();
        if (active == null || !active.writing || !(entity instanceof EntityItem item)
            || item.getClass() != EntityItem.class) return;
        if (item.addedToChunk || item.isAddedToWorld() || !active.eligible(item)) return;
        if (active.drops == null) active.drops = new ArrayList<>();
        var stack = item.getItem();
        active.drops.add(new Drop(item, stack, stack.getCount(), item.posX, item.posY, item.posZ));
    }

    private boolean eligible(EntityItem item) {
        return item.world == world && !item.isDead && item.getOwner() == null && item.getThrower() == null;
    }

    private record Drop(EntityItem item, ItemStack stack, int count, double x, double y, double z) {
        boolean unchanged() {
            return item.isAddedToWorld() && item.posX == x && item.posY == y && item.posZ == z
                && item.getItem() == stack && stack.getCount() == count;
        }
    }

    void put(MeteoriteBlockPutter putter, BlockPos pos, IBlockState current, IBlockState state) {
        writing = true;
        try {
            putter.put(world, pos, current, state);
        } finally {
            writing = false;
            if (drops != null && !drops.isEmpty()) {
                try {
                    for (var drop : drops) {
                        // Other handlers can cancel the spawn, move the item, or assign ownership.
                        if (drop.unchanged() && eligible(drop.item)) drop.item.setDead();
                    }
                } finally {
                    drops.clear();
                }
            }
        }
    }
}
