package ae2.api.networking.energy;

import ae2.me.energy.StoredEnergyAmount;
import ae2.tile.networking.TileController;
import ae2.tile.networking.TileEnergyCell;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

import static net.minecraftforge.common.util.Constants.NBT.TAG_COMPOUND;
import static net.minecraftforge.common.util.Constants.NBT.TAG_DOUBLE;
import static net.minecraftforge.common.util.Constants.NBT.TAG_INT;
import static net.minecraftforge.common.util.Constants.NBT.TAG_STRING;

/**
 * Durable energy images for spatial operations. The host must fence each identified tile and
 * include every image in the same commit as the dimensional writes. No source other than an
 * audited built-in energy cell or controller is inspected by this adapter.
 */
public final class SpatialEnergyStorage {
    public static final String MARKER_TAG = "ae2SpatialEnergy";
    private static final String AMOUNT_TAG = "internalCurrentPower";
    private static final String MAXIMUM_TAG = "internalMaxPower";
    private static final String PENDING_NEIGHBOR_TAG = "neighborChangePending";
    private static final double CONTROLLER_CAPACITY = 8000;

    private SpatialEnergyStorage() {}

    /** Owner only. Inspect the exact, still-loaded provider without loading a chunk or touching its energy. */
    public static @Nullable Change prepare(UUID operationId, IAEPowerStorage storage, double request) {
        Objects.requireNonNull(operationId);
        if (!finite(request) || request < StoredEnergyAmount.MIN_AMOUNT || !(storage instanceof TileEntity tile)
            || !(tile.getWorld() instanceof WorldServer level)) return null;
        var kind = Kind.of(tile);
        if (kind == null) return null;
        var pos = tile.getPos();
        var chunk = resident(level, pos);
        if (chunk == null || chunk.getTileEntityMap().get(pos) != tile || tile.isInvalid()
            || guard(kind, tile).isLocked() || !storage.isAEPublicPowerStorage()
            || !storage.getPowerFlow().isAllowExtraction()) return null;
        var type = TileEntity.getKey(tile.getClass());
        var marker = marker(kind, tile);
        var previous = readMarker(marker);
        if (type == null || marker != null && previous == null) return null;
        double before = storage.getAECurrentPower(), capacity = storage.getAEMaxPower();
        if (!finite(before) || !kind.matchesCapacity(capacity) || before > capacity
            || previous != null && previous.operation().equals(operationId)) return null;
        double extracted = Math.min(before, request);
        if (extracted == 0) return null;
        double remaining = before - extracted;
        double after = remaining < StoredEnergyAmount.MIN_AMOUNT ? 0 : remaining;
        return new Change(operationId, level.provider.getDimension(), pos, type.toString(), kind, previous,
            capacity, before, after, extracted);
    }

    /** Owner-only compare for a fresh commit. The provider must still be loaded and retain its precise before-image. */
    public static boolean matches(WorldServer level, Change change) {
        var target = find(level, change);
        return target != null && matches(target.tile(), change, false);
    }

    /** Owner-only compare for replay preflight when a live source may already hold its committed image. */
    public static boolean matchesApplied(WorldServer level, Change change) {
        var target = find(level, change);
        return target != null && matches(target.tile(), change, true);
    }

    /**
     * Reserve the exact loaded instance on the owner thread. A fresh before-image or an already applied image can
     * be reserved. The host must protect the chunk and tile identity until it closes the lease on that thread.
     */
    public static @Nullable Lease tryAcquire(WorldServer level, Change change) {
        var target = find(level, change);
        if (target == null) return null;
        var guard = guard(change.kind, target.tile());
        if (guard.isLocked() || !(matches(target.tile(), change, false) || matches(target.tile(), change, true))) return null;

        var lease = new Lease(level, target, change, guard);
        guard.lease = lease;
        lease.notifying = true;
        try {
            notifyChanged(change.kind, target.tile());
        } catch (RuntimeException | Error failure) {
            lease.notifying = false;
            try {
                lease.close();
            } catch (RuntimeException | Error releaseFailure) {
                if (releaseFailure != failure) failure.addSuppressed(releaseFailure);
            }
            throw failure;
        } finally {
            lease.notifying = false;
        }
        if (lease.matches() || lease.matchesApplied()) return lease;
        lease.close();
        return null;
    }

    @ApiStatus.Internal
    public static final class Guard {
        private volatile @Nullable Lease lease;

        public boolean isLocked() {
            return lease != null;
        }

        public void invalidate() {
            var active = lease;
            if (active != null) active.invalidated = true;
        }

        /** Only the active lease may install a reserved image. Null is for the legacy owner-thread API. */
        public void requireAccess(@Nullable Lease token) {
            if (lease != token || token != null && (token.notifying || !token.isCurrent())) {
                throw new IllegalStateException("Spatial energy storage is reserved or unavailable");
            }
        }
    }

    public static final class Lease implements AutoCloseable {
        private final WorldServer level;
        private final Target target;
        private final Change change;
        private final Guard guard;
        private boolean notifying;
        private boolean published;
        private boolean closed;
        private boolean invalidated;

        private Lease(WorldServer level, Target target, Change change, Guard guard) {
            this.level = level;
            this.target = target;
            this.change = change;
            this.guard = guard;
        }

        public boolean matches() {
            return isCurrent() && SpatialEnergyStorage.matches(target.tile(), change, false);
        }

        public boolean matchesApplied() {
            return isCurrent() && SpatialEnergyStorage.matches(target.tile(), change, true);
        }

        /** Install the already durable amount and marker. Repeated application of that image is a no-op. */
        public void apply() {
            if (notifying) throw new IllegalStateException("Reentrant spatial energy application");
            if (matchesApplied()) return;
            if (!matches()) throw new IllegalStateException("Spatial energy lease no longer matches its before-image");
            install(target, change, this);
        }

        /** Publish after all sources have been applied. The source remains unavailable through notification. */
        public void publish() {
            if (!matchesApplied() || notifying) throw new IllegalStateException("Spatial energy image is not ready to publish");
            if (published) return;
            notifying = true;
            try {
                notifyChanged(change.kind, target.tile());
                published = true;
            } finally {
                notifying = false;
            }
        }

        /** Release availability without rolling back committed values. */
        @Override
        public void close() {
            if (closed) return;
            if (!isOwner(level) || notifying) throw new IllegalStateException("Cannot release spatial energy lease here");
            boolean resident = isSameInstance();
            closed = true;
            guard.lease = null;
            if (resident) notifyChanged(change.kind, target.tile());
        }

        private boolean isCurrent() {
            if (closed || invalidated || guard.lease != this) return false;
            var current = find(level, change);
            return current != null && current.tile() == target.tile() && current.chunk() == target.chunk();
        }

        private boolean isSameInstance() {
            var pos = change.position;
            var chunk = level.getChunkProvider().loadedChunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
            return chunk == target.chunk() && !target.tile().isInvalid() && target.tile().getWorld() == level
                && pos.equals(target.tile().getPos()) && chunk.getTileEntityMap().get(pos) == target.tile();
        }
    }

    /**
     * Pure transformation of detached tile NBT. Returns null for a conflicting image. The exact after-image
     * is already successful, so replay can use either the old or the installed durable chunk image.
     */
    public static @Nullable NBTTagCompound patch(NBTTagCompound tile, Change change) {
        if (!tile.hasKey("id", TAG_STRING) || !change.tileType.equals(tile.getString("id"))
            || !tile.hasKey("x", TAG_INT) || !tile.hasKey("y", TAG_INT) || !tile.hasKey("z", TAG_INT)
            || tile.getInteger("x") != change.position.getX() || tile.getInteger("y") != change.position.getY()
            || tile.getInteger("z") != change.position.getZ() || !tile.hasKey(AMOUNT_TAG, TAG_DOUBLE)
            || (change.kind == Kind.CELL
                ? !tile.hasKey(MAXIMUM_TAG, TAG_DOUBLE) || !same(tile.getDouble(MAXIMUM_TAG), change.capacity)
                : tile.hasKey(MAXIMUM_TAG))) return null;

        var marker = tile.getTag(MARKER_TAG);
        double amount = tile.getDouble(AMOUNT_TAG);
        if (same(amount, change.after) && markerMatches(marker, change.markerAfter())) return tile.copy();
        if (!same(amount, change.before) || !markerMatches(marker, change.previous)) return null;
        var next = tile.copy();
        next.setDouble(AMOUNT_TAG, change.after);
        next.setTag(MARKER_TAG, change.markerAfter().write());
        if (change.kind == Kind.CELL) next.setBoolean(PENDING_NEIGHBOR_TAG, true);
        return next;
    }

    /**
     * Apply the already-durable difference to its still-loaded live tile, or recognize its exact after-image.
     * This never invokes energy listeners. The host must install all entries in its commit fence, then call
     * {@link #publish} before exposing the new state to ordinary grid activity.
     */
    public static boolean apply(WorldServer level, Change change) {
        var target = find(level, change);
        if (target == null || guard(change.kind, target.tile()).isLocked()) return false;
        var tile = target.tile();
        if (matches(tile, change, true)) return true;
        if (!matches(tile, change, false)) return false;
        install(target, change, null);
        return true;
    }

    private static void install(Target target, Change change, @Nullable Lease lease) {
        var tile = target.tile();
        var marker = change.markerAfter().write();
        switch (change.kind) {
            case CELL -> ((TileEnergyCell) tile).installSpatialEnergy(change.after, marker, lease);
            case CONTROLLER -> ((TileController) tile).installSpatialEnergy(change.after, marker, lease);
        }
        target.chunk().markDirty();
    }

    /** Refresh routing and scheduled display updates after all live images have been installed. */
    public static boolean publish(WorldServer level, Change change) {
        var target = find(level, change);
        if (target == null) return false;
        var guard = guard(change.kind, target.tile());
        if (guard.isLocked() || !matches(target.tile(), change, true)) return false;
        try (var lease = new Lease(level, target, change, guard)) {
            guard.lease = lease;
            lease.publish();
        }
        return true;
    }

    private static void notifyChanged(Kind kind, TileEntity tile) {
        switch (kind) {
            case CELL -> ((TileEnergyCell) tile).publishSpatialEnergy();
            case CONTROLLER -> ((TileController) tile).publishSpatialEnergy();
        }
    }

    private static boolean isOwner(WorldServer level) {
        var server = level.getMinecraftServer();
        return server != null && server.isCallingFromMinecraftThread() && !level.isRemote;
    }

    private static @Nullable Chunk resident(WorldServer level, BlockPos pos) {
        if (!isOwner(level)) return null;
        var chunk = level.getChunkProvider().loadedChunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
        return chunk != null && !chunk.unloadQueued ? chunk : null;
    }

    private static @Nullable Target find(WorldServer level, Change change) {
        if (level.provider.getDimension() != change.dimension) return null;
        var chunk = resident(level, change.position);
        if (chunk == null) return null;
        var tile = chunk.getTileEntityMap().get(change.position);
        if (tile == null || tile.isInvalid() || tile.getWorld() != level || !change.position.equals(tile.getPos())
            || Kind.of(tile) != change.kind) return null;
        var type = TileEntity.getKey(tile.getClass());
        return type != null && type.toString().equals(change.tileType) ? new Target(chunk, tile) : null;
    }

    private static boolean matches(TileEntity tile, Change change, boolean after) {
        var storage = (IAEPowerStorage) tile;
        return same(storage.getAEMaxPower(), change.capacity)
            && same(storage.getAECurrentPower(), after ? change.after : change.before)
            && markerMatches(marker(change.kind, tile), after ? change.markerAfter() : change.previous);
    }

    private static @Nullable NBTBase marker(Kind kind, TileEntity tile) {
        return switch (kind) {
            case CELL -> ((TileEnergyCell) tile).spatialEnergyMarker();
            case CONTROLLER -> ((TileController) tile).spatialEnergyMarker();
        };
    }

    private static Guard guard(Kind kind, TileEntity tile) {
        return switch (kind) {
            case CELL -> ((TileEnergyCell) tile).spatialEnergyGuard();
            case CONTROLLER -> ((TileController) tile).spatialEnergyGuard();
        };
    }

    private static @Nullable Marker readMarker(@Nullable NBTBase tag) {
        if (!(tag instanceof NBTTagCompound marker) || !marker.hasUniqueId("identity")
            || !marker.hasUniqueId("operation")) return null;
        var value = new Marker(marker.getUniqueId("identity"), marker.getUniqueId("operation"));
        return value.write().equals(marker) ? value : null;
    }

    private static boolean markerMatches(@Nullable NBTBase tag, @Nullable Marker expected) {
        return expected == null ? tag == null : expected.equals(readMarker(tag));
    }

    private static boolean finite(double value) {
        return Double.isFinite(value) && value >= 0;
    }

    private static boolean same(double first, double second) {
        return Double.compare(first, second) == 0;
    }

    private enum Kind {
        CELL, CONTROLLER;

        static @Nullable Kind of(TileEntity tile) {
            var type = tile.getClass();
            if (type == TileEnergyCell.class) return CELL;
            if (type == TileController.class) return CONTROLLER;
            return null;
        }

        boolean matchesCapacity(double capacity) {
            return finite(capacity) && (this == CELL || same(capacity, CONTROLLER_CAPACITY));
        }
    }

    private record Marker(UUID identity, UUID operation) {
        NBTTagCompound write() {
            var tag = new NBTTagCompound();
            tag.setUniqueId("identity", identity);
            tag.setUniqueId("operation", operation);
            return tag;
        }
    }

    private record Target(Chunk chunk, TileEntity tile) {}

    /**
     * One provider's fixed address, exact values in AE storage units, and version markers for both images.
     * An old source without a marker gets a stable identity from this operation and address on first commit.
     */
    public static final class Change {
        private final UUID operationId;
        private final int dimension;
        private final BlockPos position;
        private final String tileType;
        private final Kind kind;
        private final @Nullable Marker previous;
        private final Marker applied;
        private final double capacity;
        private final double before;
        private final double after;
        private final double extracted;

        private Change(UUID operationId, int dimension, BlockPos position, String tileType, Kind kind,
                       @Nullable Marker previous, double capacity, double before, double after, double extracted) {
            if (tileType.isEmpty() || !kind.matchesCapacity(capacity) || !finite(before) || before > capacity
                || !finite(extracted) || extracted <= 0 || extracted > before
                || !same(after, before - extracted < StoredEnergyAmount.MIN_AMOUNT ? 0 : before - extracted)
                || (previous != null && operationId.equals(previous.operation()))) {
                throw new IllegalArgumentException("Invalid spatial energy change");
            }
            this.operationId = operationId;
            this.dimension = dimension;
            this.position = position.toImmutable();
            this.tileType = tileType;
            this.kind = kind;
            this.previous = previous;
            this.capacity = capacity;
            this.before = before;
            this.after = after;
            this.extracted = extracted;
            UUID identity = previous != null ? previous.identity() : UUID.nameUUIDFromBytes(
                ("ae2/spatial-energy/" + operationId + "/" + dimension + "/" + position.getX()
                    + "/" + position.getY() + "/" + position.getZ()).getBytes(StandardCharsets.UTF_8));
            this.applied = new Marker(identity, operationId);
        }

        public UUID operationId() { return operationId; }
        public int dimension() { return dimension; }
        public BlockPos position() { return position; }
        public String tileType() { return tileType; }
        public double before() { return before; }
        public double after() { return after; }
        public double capacity() { return capacity; }
        /** The value the ordinary extraction reports, excluding any subthreshold remainder rounded to zero. */
        public double extracted() { return extracted; }

        private Marker markerAfter() { return applied; }

        public NBTTagCompound write() {
            var tag = new NBTTagCompound();
            tag.setInteger("format", 1);
            tag.setUniqueId("operation", operationId);
            tag.setInteger("dimension", dimension);
            tag.setIntArray("position", new int[]{position.getX(), position.getY(), position.getZ()});
            tag.setString("tile", tileType);
            tag.setString("kind", kind.name());
            tag.setDouble("capacity", capacity);
            tag.setDouble("before", before);
            tag.setDouble("after", after);
            tag.setDouble("extracted", extracted);
            if (previous != null) tag.setTag("previous", previous.write());
            tag.setTag("applied", applied.write());
            return tag;
        }

        public static Change read(NBTTagCompound tag) {
            var pos = tag.getIntArray("position");
            if (tag.getInteger("format") != 1 || !tag.hasUniqueId("operation") || pos.length != 3
                || !tag.hasKey("applied", TAG_COMPOUND)) {
                throw new IllegalArgumentException("Invalid spatial energy data");
            }
            var previous = readMarker(tag.getTag("previous"));
            var change = new Change(tag.getUniqueId("operation"), tag.getInteger("dimension"),
                new BlockPos(pos[0], pos[1], pos[2]), tag.getString("tile"), Kind.valueOf(tag.getString("kind")),
                previous, tag.getDouble("capacity"), tag.getDouble("before"), tag.getDouble("after"),
                tag.getDouble("extracted"));
            if (!change.write().equals(tag)) throw new IllegalArgumentException("Malformed spatial energy data");
            return change;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Change change && operationId.equals(change.operationId) && dimension == change.dimension
                && position.equals(change.position) && tileType.equals(change.tileType) && kind == change.kind
                && Objects.equals(previous, change.previous) && same(capacity, change.capacity)
                && same(before, change.before) && same(after, change.after) && same(extracted, change.extracted);
        }

        @Override
        public int hashCode() {
            return Objects.hash(operationId, dimension, position, tileType, kind, previous, capacity, before, after, extracted);
        }
    }
}
