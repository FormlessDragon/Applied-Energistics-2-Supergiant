package ae2.api.networking.spatial;

import ae2.api.networking.energy.SpatialEnergyStorage.Change;
import ae2.tile.spatial.TileSpatialIOPort;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static net.minecraftforge.common.util.Constants.NBT.TAG_COMPOUND;
import static net.minecraftforge.common.util.Constants.NBT.TAG_INT;
import static net.minecraftforge.common.util.Constants.NBT.TAG_LONG;

/**
 * Optional host for spatial transfers that stage and publish both dimensions in one durable transaction.
 * The host owns journaling, chunk/port fencing, plot reservations, scheduling and restart recovery.
 * A managed operation must never use the legacy live swap or legacy tile move callbacks.
 */
public final class SpatialStorageTransactions {
    private static volatile @Nullable Handler handler;

    private SpatialStorageTransactions() {}

    /** Install before loading managed worlds. Do not detach while the host has unresolved operations. */
    public static void setHandler(@Nullable Handler replacement) {
        handler = replacement;
    }

    public static @Nullable Handler handler(WorldServer level) {
        var current = handler;
        if (current == null) return null;
        var server = level.getMinecraftServer();
        return server != null && current.manages(server, level.provider.getDimension()) ? current : null;
    }

    public static @Nullable Handler handler(@Nullable MinecraftServer server, int dimension) {
        var current = handler;
        return current != null && server != null && current.manages(server, dimension) ? current : null;
    }

    /** Rebind a port on the owner thread. A missing or unloading chunk is never provided or retained. */
    public static @Nullable Port loadedPort(WorldServer level, BlockPos pos) {
        var server = level.getMinecraftServer();
        if (server == null || !server.isCallingFromMinecraftThread() || handler(level) == null) return null;
        var chunk = level.getChunkProvider().loadedChunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
        if (chunk == null || chunk.unloadQueued) return null;
        return chunk.getTileEntityMap().get(pos) instanceof TileSpatialIOPort port ? port.transactionPort() : null;
    }

    public interface Handler {
        /** Selection must be cheap and must not open a world or load a chunk. */
        boolean manages(MinecraftServer server, int dimension);

        /**
         * Resolve an existing plot or reserve one unused ID for this intent. Never clear blocks, open a dimension
         * implicitly, mutate AE plot data, or invoke the legacy allocator. The host serializes reservations and
         * must not reuse a managed ID after free. Returning null declines this intent without accepting an operation.
         */
        @Nullable Plot resolvePlot(WorldServer level, Intent intent);

        /** Release an unsubmitted reservation if AE rejects a descriptor or owner revalidation fails. */
        void discardReservation(WorldServer level, Intent intent, Plot plot);

        /**
         * Take responsibility for the UUID and the reservation. Record the operation before returning or
         * return false only if no durable submission exists and the reservation has been released. On exceptions
         * the port retains the intent and recovery will ask the journal to decide. No operation permits fallback.
         */
        boolean submit(WorldServer level, Port port, Operation operation);

        /**
         * Reconcile a loaded port with the journal. An abandoned intent may be rejected only when the host can
         * prove no commit occurred. A committed post-image retains its operation until the live receipt.
         * Core must recover WAL before exposing persisted chunks. If the first identity was never saved in the
         * chunk, restore the committed post-image before constructing the tile. Never attach a stale commit to a
         * new port at the same address. Rebind after unload. Do not retain live Port or World handles on workers.
         * Return true when the host can accept a new operation at this port, or false while recovery is outstanding.
         */
        boolean recover(WorldServer level, Port port);

        /**
         * Return a detached canonical plot row ({@code SpatialStoragePlot.toTag()}) from the committed directory
         * without opening the storage world. Null means the ID is known to be absent. Throw
         * {@link IllegalStateException} if the directory is unavailable or has not been recovered.
         */
        @Nullable NBTTagCompound readPlot(MinecraftServer server, int plotId);

        /**
         * Return a detached snapshot of all committed canonical rows, subject to the same rules as
         * {@link #readPlot(MinecraftServer, int)}. Each plot ID appears once.
         */
        List<NBTTagCompound> plots(MinecraftServer server);

        /**
         * Accept a fixed plot deletion, with optional reset. The host checks the full expected row and schedules
         * any dimension preparation after accepting the request. This entry point receives no live storage world.
         */
        boolean submitFree(MinecraftServer server, Free operation);
    }

    public interface Port {
        PortKey key();

        @Nullable Operation pending();

        /**
         * Prepare the port and energy images on the owner thread after asynchronous preparation. A null result
         * forbids publishing. Hold the appropriate port and region fences through durable publication and the
         * live receipt. This does not fire the cancellable event again. The images apply only to the same live
         * tile and slot revision.
         */
        @Nullable Commit prepareCommit(Operation operation);

        /** Reserve the loaded port and its slots for this prepared commit on the owner thread. */
        default @Nullable PortLease tryAcquire(Operation operation, Commit commit) {
            return null;
        }

        /**
         * Deliver the host's durable decision on the owner thread. COMMITTED requires the port, both regions,
         * plot metadata, and the energy after-images to be durable. Install live energy after-images on the same
         * owner fence before delivering COMMITTED. REJECTED certifies that none of them was committed.
         * False leaves a receipt outstanding (for example after unload or before energy is settled).
         */
        boolean finish(Operation operation, Outcome outcome);
    }

    public interface PortLease extends AutoCloseable {
        /** Check the original port instance and before-image immediately before committing the WAL. */
        boolean matches();

        /** Apply the durable committed receipt while keeping the slots locked through {@link #close()}. */
        boolean finish();

        /** Release this reservation without reversing the receipt or cancelling the pending operation. */
        @Override
        void close();
    }

    public enum Outcome { COMMITTED, REJECTED }

    /** Dimension is relative to the MinecraftServer/save supplied to the owner hooks. */
    public record PortKey(UUID identity, int dimension, BlockPos position) {
        public PortKey {
            Objects.requireNonNull(identity);
            position = position.toImmutable();
        }
    }

    /**
     * Bounds include the pylons' boundary planes. The volume to swap is min+1 through max-1, inclusive.
     * input is the full serialized stack, including capabilities; input slot is always 0, output slot always 1.
     */
    public record Intent(UUID id, PortKey port, long revision, int world, String worldName, BlockPos min, BlockPos max,
                         int owner, long power, long time, int existingPlotId, NBTTagCompound input) {
        public Intent {
            Objects.requireNonNull(id);
            Objects.requireNonNull(port);
            if (worldName.isEmpty()) throw new IllegalArgumentException("Missing spatial world");
            min = min.toImmutable();
            max = max.toImmutable();
            size(min, max);
            if (revision < 0 || revision == Long.MAX_VALUE || power <= 0 || !(existingPlotId == -1 || existingPlotId > 0)
                || input.isEmpty()) throw new IllegalArgumentException("Invalid spatial intent");
            input = input.copy();
        }

        @Override public NBTTagCompound input() { return input.copy(); }
        public BlockPos size() { return size(min, max); }

        private static BlockPos size(BlockPos min, BlockPos max) {
            return new BlockPos(axisSize(min.getX(), max.getX()), axisSize(min.getY(), max.getY()),
                axisSize(min.getZ(), max.getZ()));
        }

        private static int axisSize(int a, int b) {
            long size = (long) b - a - 1;
            if (size < 1 || size > 128) throw new IllegalArgumentException("Invalid spatial axis size");
            return (int) size;
        }
    }

    public record Plot(int dimension, int id, BlockPos origin, BlockPos size, int owner, boolean fresh) {
        public Plot {
            origin = origin.toImmutable();
            size = size.toImmutable();
            if (id <= 0 || size.getX() < 1 || size.getY() < 1 || size.getZ() < 1
                || size.getX() > 128 || size.getY() > 128 || size.getZ() > 128)
                throw new IllegalArgumentException("Invalid spatial plot");
        }
    }

    public record Operation(Intent intent, Plot plot) {
        public Operation {
            Objects.requireNonNull(intent);
            Objects.requireNonNull(plot);
            if (intent.world() == plot.dimension() || !intent.size().equals(plot.size())
                || (intent.existingPlotId() == -1) != plot.fresh()
                || (plot.fresh() ? intent.owner() != plot.owner() : intent.existingPlotId() != plot.id()))
                throw new IllegalArgumentException("Plot does not match spatial intent");
        }

        public UUID id() { return intent.id(); }
        public long committedRevision() { return intent.revision() + 1; }

        public NBTTagCompound write() {
            var tag = new NBTTagCompound();
            tag.setInteger("format", 1);
            tag.setUniqueId("operation", id());
            tag.setUniqueId("port", intent.port().identity());
            tag.setInteger("portWorld", intent.port().dimension());
            writePos(tag, "portPos", intent.port().position());
            tag.setLong("revision", intent.revision());
            tag.setInteger("world", intent.world());
            tag.setString("worldName", intent.worldName());
            writePos(tag, "min", intent.min());
            writePos(tag, "max", intent.max());
            tag.setInteger("owner", intent.owner());
            tag.setLong("power", intent.power());
            tag.setLong("time", intent.time());
            tag.setInteger("existing", intent.existingPlotId());
            tag.setTag("input", intent.input());
            tag.setInteger("plotWorld", plot.dimension());
            tag.setInteger("plotId", plot.id());
            writePos(tag, "origin", plot.origin());
            writePos(tag, "size", plot.size());
            tag.setInteger("plotOwner", plot.owner());
            tag.setBoolean("fresh", plot.fresh());
            return tag;
        }

        public static Operation read(NBTTagCompound tag) {
            if (tag.getInteger("format") != 1 || !tag.hasUniqueId("operation") || !tag.hasUniqueId("port")
                || !tag.hasKey("revision", TAG_LONG) || !tag.hasKey("power", TAG_LONG)
                || !tag.hasKey("time", TAG_LONG) || !tag.hasKey("existing", TAG_INT) || !tag.hasKey("input", TAG_COMPOUND))
                throw new IllegalArgumentException("Invalid spatial operation");
            var port = new PortKey(tag.getUniqueId("port"), tag.getInteger("portWorld"), readPos(tag, "portPos"));
            var intent = new Intent(tag.getUniqueId("operation"), port, tag.getLong("revision"), tag.getInteger("world"),
                tag.getString("worldName"), readPos(tag, "min"), readPos(tag, "max"), tag.getInteger("owner"), tag.getLong("power"),
                tag.getLong("time"), tag.getInteger("existing"), tag.getCompoundTag("input"));
            var plot = new Plot(tag.getInteger("plotWorld"), tag.getInteger("plotId"), readPos(tag, "origin"),
                readPos(tag, "size"), tag.getInteger("plotOwner"), tag.getBoolean("fresh"));
            var operation = new Operation(intent, plot);
            if (!operation.write().equals(tag)) throw new IllegalArgumentException("Malformed spatial operation");
            return operation;
        }
    }

    public record Commit(Operation operation, NBTTagCompound before, NBTTagCompound after, PowerPlan power) {
        public Commit {
            Objects.requireNonNull(operation);
            if (!operation.id().equals(power.id()) || operation.intent().power() != power.cost())
                throw new IllegalArgumentException("Power plan does not match spatial operation");
            before = before.copy();
            after = after.copy();
        }

        @Override public NBTTagCompound before() { return before.copy(); }
        @Override public NBTTagCompound after() { return after.copy(); }
    }

    /**
     * Fixed owner-prepared debit in the same provider order as a normal AE extraction.
     * The host must fence every address from validation through publication. WAL recovery must use the recorded
     * changes. It must not simulate the current grid to find replacement providers or call extract again.
     */
    public record PowerPlan(UUID id, long cost, double multiplier, boolean creative, List<Change> changes) {
        private record Address(int dimension, BlockPos position) {}

        public PowerPlan {
            Objects.requireNonNull(id);
            changes = new ObjectImmutableList<>(changes);
            if (cost <= 0 || !Double.isFinite(multiplier) || multiplier <= 0
                || !Double.isFinite(cost * multiplier) || creative != changes.isEmpty())
                throw new IllegalArgumentException("Invalid spatial power plan");
            if (!creative) {
                var addresses = new ObjectOpenHashSet<Address>();
                double taken = 0;
                for (var change : changes) {
                    if (!change.operationId().equals(id)
                        || !addresses.add(new Address(change.dimension(), change.position())))
                        throw new IllegalArgumentException("Invalid spatial energy source");
                    taken += change.extracted();
                }
                if (!Double.isFinite(taken) || Math.abs(taken / multiplier - cost) >= cost * 0.001)
                    throw new IllegalArgumentException("Insufficient spatial energy");
            }
        }

        public NBTTagCompound write() {
            var tag = new NBTTagCompound();
            tag.setInteger("format", 1);
            tag.setUniqueId("operation", id);
            tag.setLong("cost", cost);
            tag.setDouble("multiplier", multiplier);
            tag.setBoolean("creative", creative);
            var rows = new NBTTagList();
            for (var change : changes) rows.appendTag(change.write());
            tag.setTag("changes", rows);
            return tag;
        }

        public static PowerPlan read(NBTTagCompound tag) {
            if (!tag.hasUniqueId("operation") || tag.getInteger("format") != 1)
                throw new IllegalArgumentException("Invalid spatial power plan");
            var rows = tag.getTagList("changes", TAG_COMPOUND);
            var changes = new ObjectArrayList<Change>(rows.tagCount());
            for (int i = 0; i < rows.tagCount(); i++) changes.add(Change.read(rows.getCompoundTagAt(i)));
            var plan = new PowerPlan(tag.getUniqueId("operation"), tag.getLong("cost"), tag.getDouble("multiplier"),
                tag.getBoolean("creative"), changes);
            if (!plan.write().equals(tag)) throw new IllegalArgumentException("Malformed spatial power plan");
            return plan;
        }
    }

    public record Free(UUID id, Plot plot, NBTTagCompound expected, boolean resetBlocks) {
        public Free {
            Objects.requireNonNull(id);
            Objects.requireNonNull(plot);
            if (plot.fresh() || expected.isEmpty()) throw new IllegalArgumentException("Missing spatial plot");
            expected = expected.copy();
        }

        @Override public NBTTagCompound expected() { return expected.copy(); }

        public NBTTagCompound write() {
            var tag = new NBTTagCompound();
            tag.setInteger("format", 1);
            tag.setUniqueId("operation", id);
            tag.setInteger("dimension", plot.dimension());
            tag.setInteger("plotId", plot.id());
            writePos(tag, "origin", plot.origin());
            writePos(tag, "size", plot.size());
            tag.setInteger("owner", plot.owner());
            tag.setTag("expected", expected());
            tag.setBoolean("reset", resetBlocks);
            return tag;
        }

        public static Free read(NBTTagCompound tag) {
            if (!tag.hasUniqueId("operation") || tag.getInteger("format") != 1)
                throw new IllegalArgumentException("Invalid spatial free operation");
            var plot = new Plot(tag.getInteger("dimension"), tag.getInteger("plotId"), readPos(tag, "origin"),
                readPos(tag, "size"), tag.getInteger("owner"), false);
            var operation = new Free(tag.getUniqueId("operation"), plot, tag.getCompoundTag("expected"),
                tag.getBoolean("reset"));
            if (!operation.write().equals(tag)) throw new IllegalArgumentException("Malformed spatial free operation");
            return operation;
        }
    }

    private static void writePos(NBTTagCompound tag, String name, BlockPos pos) {
        tag.setIntArray(name, new int[] {pos.getX(), pos.getY(), pos.getZ()});
    }

    private static BlockPos readPos(NBTTagCompound tag, String name) {
        var xyz = tag.getIntArray(name);
        if (xyz.length != 3) throw new IllegalArgumentException("Missing spatial position " + name);
        return new BlockPos(xyz[0], xyz[1], xyz[2]);
    }
}
