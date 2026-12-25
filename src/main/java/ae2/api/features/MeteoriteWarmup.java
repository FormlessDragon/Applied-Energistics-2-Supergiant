package ae2.api.features;

import ae2.core.AELog;
import ae2.worldgen.MeteoriteWorldGen;
import ae2.worldgen.meteorite.MeteoriteStructure;
import com.google.common.collect.MapMaker;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Random;

/**
 * Optional, best-effort hints for a terrain scheduler. All offers run inline on the owning server thread.
 * The scheduler must only enqueue bounded work and return immediately. It must not load chunks, wait for
 * results, retain the world or read live world state on a worker. Discard outstanding work on world unload.
 * Generation still performs its original world queries in order, even after a successful offer.
 */
public final class MeteoriteWarmup {
    public static final int MAX_OFFERS_PER_TICK = 64;
    private static volatile @Nullable Handler handler;

    private MeteoriteWarmup() {
    }

    public enum Phase {
        CENTER, RIM, PLACEMENT
    }

    @FunctionalInterface
    public interface Handler {
        /** The last two coordinates are the suggested target chunk. Dropping hints is always safe. */
        void offer(WorldServer world, Phase phase, int originChunkX, int originChunkZ, int chunkX, int chunkZ);
    }

    @FunctionalInterface
    public interface ColumnVisitor {
        /** Return true to stop the traversal. Coordinates are in blocks. */
        boolean visit(int blockX, int blockZ);
    }

    /** Attempted offers for this loaded world. The scheduler owns acceptance, hit and wait statistics. */
    public record Diagnostics(long center, long rim, long placement, long failures) {
    }

    /** Read on the server thread. No terrain, save data or work is requested. */
    public static Diagnostics diagnostics(WorldServer world) {
        var server = world.getMinecraftServer();
        if (server == null || !server.isCallingFromMinecraftThread()) {
            throw new IllegalStateException("Meteorite diagnostics require the owning server thread");
        }
        var budget = Budget.WORLDS.get(world);
        return budget == null ? new Diagnostics(0, 0, 0, 0)
            : new Diagnostics(budget.center, budget.rim, budget.placement, budget.failures);
    }

    /**
     * The immutable horizontal sample plan for a candidate. The center samples the inclusive square
     * center +/- scanRadius(), x outermost, z innermost. No world reference is required to visit the rim.
     */
    public record Plan(int centerX, int centerZ, float radius) {
        public static Plan draw(int chunkX, int chunkZ, Random random) {
            return new Plan((chunkX << 4) + random.nextInt(16), (chunkZ << 4) + random.nextInt(16),
                2.0f + random.nextFloat() * 6.0f);
        }

        public int scanRadius() {
            return Math.max(1, (int) (radius * 2.0f));
        }

        /** Visit candidate columns in query order. The real scan stops at the first qualifying ocean floor. */
        public boolean visitRim(int centerY, int seaLevel, ColumnVisitor visitor) {
            int maxY = seaLevel - 1;
            double h = centerY - radius + 1;
            for (int dx = -32; dx <= 32; dx++) {
                int dxSquared = dx * dx;
                if (maxY <= h + dxSquared * 0.0175 || maxY >= h + (dxSquared + 32 * 32) * 0.02) {
                    continue;
                }
                for (int dz = -32; dz <= 32; dz++) {
                    int distance = dxSquared + dz * dz;
                    if (maxY > h + distance * 0.0175 && maxY < h + distance * 0.02
                        && visitor.visit(centerX + dx, centerZ + dz)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** Install a single process-wide sink at initialization, or pass null to disable hints. */
    public static void setHandler(@Nullable Handler handler) {
        MeteoriteWarmup.handler = handler;
    }

    /** Called on world unload. Also stop any offer loop whose handler caused a nested unload. */
    public static void clear(WorldServer world) {
        var budget = Budget.WORLDS.remove(world);
        if (budget != null) budget.failed = true;
    }

    /**
     * Call on the server thread before a prospective chunk is populated. Uses only the seed, dimension
     * and configuration, so even previously generated chunks can be predicted. Returns the number of
     * offers attempted, up to limit. All phases share one per-world, per-server-tick target budget.
     */
    public static int preview(WorldServer world, int chunkX, int chunkZ, int limit) {
        if (limit <= 0) return 0;
        var budget = budget(world);
        if (budget == null) return 0;
        var plan = MeteoriteWorldGen.plan(world.getSeed(), chunkX, chunkZ);
        if (plan == null || !MeteoriteStructure.isDimensionAllowed(world)) return 0;
        return center(world, budget, plan, limit);
    }

    /**
     * Optional server-thread hook when terrain is ready for delivery, before population or decoration.
     * A delivered chunk can unlock itself, west, north or northwest. At most one of those origins can
     * contain a candidate (the region separation is eight chunks). Offer its center before speculative
     * rim columns, sharing the regular tick budget. This never approves terrain or starts generation.
     *
     * @return the number of unique offers attempted, up to limit
     */
    public static int terrainReady(WorldServer world, int chunkX, int chunkZ, int limit) {
        if (limit <= 0) return 0;
        var budget = budget(world);
        if (budget == null || !MeteoriteStructure.isDimensionAllowed(world)) return 0;
        long seed = world.getSeed();
        for (int i = 0; i < 4; i++) {
            int x = chunkX - (i & 1), z = chunkZ - (i >> 1);
            var plan = MeteoriteWorldGen.plan(seed, x, z);
            if (plan == null) continue;
            int offered = center(world, budget, plan, limit);
            if (offered >= limit || budget.full()) return offered;
            return offered + previewRim(world, budget, plan, limit - offered);
        }
        return 0;
    }

    /**
     * Optional second pass after the foreground center previews. The true height is unknown until terrain
     * is read. Offer at most the nearest row/column just beyond the center scan, in rim traversal order.
     * The exact beforeRim pass still runs with the actual Y. Both passes share the normal tick budget.
     */
    public static int previewRim(WorldServer world, int chunkX, int chunkZ, int limit) {
        if (limit <= 0) return 0;
        var budget = budget(world);
        if (budget == null) return 0;
        var plan = MeteoriteWorldGen.plan(world.getSeed(), chunkX, chunkZ);
        if (plan == null || !MeteoriteStructure.isDimensionAllowed(world)) return 0;
        return previewRim(world, budget, plan, limit);
    }

    private static int previewRim(WorldServer world, Budget budget, Plan plan, int limit) {
        int chunkX = plan.centerX() >> 4, chunkZ = plan.centerZ() >> 4;
        int r = plan.scanRadius();
        int minX = (plan.centerX() - r) >> 4;
        int maxX = (plan.centerX() + r) >> 4;
        int minZ = (plan.centerZ() - r) >> 4;
        int maxZ = (plan.centerZ() + r) >> 4;
        int count = 0;
        for (int x = minX - 1; x <= maxX + 1; x++) {
            for (int z = minZ - 1; z <= maxZ + 1; z++) {
                // A corner outside both axes is less likely than a direct extension of a sampled column.
                if ((x < minX || x > maxX) == (z < minZ || z > maxZ)) continue;
                if (budget.offer(world, Phase.RIM, chunkX, chunkZ, x, z)) count++;
                if (count >= limit || budget.full()) return count;
            }
        }
        return count;
    }

    /** Called just before the generator asks for the biome and samples the center. */
    public static void beforeCenter(WorldServer world, Plan plan) {
        var budget = budget(world);
        if (budget != null) center(world, budget, plan, MAX_OFFERS_PER_TICK);
    }

    private static int center(WorldServer world, Budget budget, Plan plan, int limit) {
        int radius = plan.scanRadius();
        if (radius > 16) return 0; // Ignore an out-of-range externally constructed plan.
        int count = 0;
        for (int x = (plan.centerX - radius) >> 4; x <= (plan.centerX + radius) >> 4; x++) {
            for (int z = (plan.centerZ - radius) >> 4; z <= (plan.centerZ + radius) >> 4; z++) {
                if (budget.offer(world, Phase.CENTER, plan.centerX >> 4, plan.centerZ >> 4, x, z)) count++;
                if (count >= limit || budget.full()) return count;
            }
        }
        return count;
    }

    /** Called once the live center height is known, before the first rim sample. */
    public static void beforeRim(WorldServer world, Plan plan, int centerY, int seaLevel) {
        var budget = budget(world);
        if (budget == null) return;
        plan.visitRim(centerY, seaLevel, (x, z) -> {
            budget.offer(world, Phase.RIM, plan.centerX >> 4, plan.centerZ >> 4, x >> 4, z >> 4);
            return budget.full();
        });
    }

    /** Hint the piece's chunk and its four direct neighbors before block placement and notifications. */
    public static void beforePlacement(WorldServer world, int chunkX, int chunkZ) {
        var budget = budget(world);
        if (budget == null) return;
        budget.offer(world, Phase.PLACEMENT, chunkX, chunkZ, chunkX, chunkZ);
        budget.offer(world, Phase.PLACEMENT, chunkX, chunkZ, chunkX - 1, chunkZ);
        budget.offer(world, Phase.PLACEMENT, chunkX, chunkZ, chunkX + 1, chunkZ);
        budget.offer(world, Phase.PLACEMENT, chunkX, chunkZ, chunkX, chunkZ - 1);
        budget.offer(world, Phase.PLACEMENT, chunkX, chunkZ, chunkX, chunkZ + 1);
    }

    private static @Nullable Budget budget(WorldServer world) {
        if (handler == null || MeteoriteTerrain.managed(world)) return null;
        var server = world.getMinecraftServer();
        if (server == null || !server.isCallingFromMinecraftThread() || world.isRemote) return null;
        var budget = Budget.WORLDS.computeIfAbsent(world, _ -> new Budget());
        if (budget.inCallback) return null;
        int tick = server.getTickCounter();
        if (budget.tick != tick) {
            budget.tick = tick;
            budget.offered.clear();
            budget.failed = false;
        }
        return budget.full() ? null : budget;
    }

    private static final class Budget {
        // Identity-based weak keys. Values contain only counters and packed coordinates, never a world or sink.
        private static final Map<WorldServer, Budget> WORLDS = new MapMaker().weakKeys().makeMap();
        private final LongOpenHashSet offered = new LongOpenHashSet(MAX_OFFERS_PER_TICK);
        private int tick;
        private boolean inCallback;
        private boolean failed;
        private boolean warned;
        private long center, rim, placement, failures;

        boolean full() {
            return failed || offered.size() >= MAX_OFFERS_PER_TICK;
        }

        boolean offer(WorldServer world, Phase phase, int originX, int originZ, int x, int z) {
            var sink = handler;
            if (sink == null || full() || !offered.add(ChunkPos.asLong(x, z))) return false;
            switch (phase) {
                case CENTER -> center++;
                case RIM -> rim++;
                case PLACEMENT -> placement++;
            }
            inCallback = true;
            try {
                sink.offer(world, phase, originX, originZ, x, z);
            } catch (RuntimeException | LinkageError e) {
                failures++;
                failed = true;
                if (!warned) {
                    warned = true;
                    AELog.warn(e, "Meteorite terrain warmup failed, skipping further hints this tick");
                }
            } finally {
                inCallback = false;
            }
            return true;
        }
    }
}
