package ae2.api.networking.energy;

import ae2.me.energy.StoredEnergyAmount;
import ae2.tile.AEBaseTile;
import ae2.tile.networking.TileController;
import ae2.tile.networking.TileEnergyCell;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static net.minecraftforge.common.util.Constants.NBT.TAG_COMPOUND;
import static net.minecraftforge.common.util.Constants.NBT.TAG_DOUBLE;
import static net.minecraftforge.common.util.Constants.NBT.TAG_INT;
import static net.minecraftforge.common.util.Constants.NBT.TAG_STRING;

/**
 * Durable energy images for spatial operations. The host must fence each identified tile and
 * include every image in the same commit as the dimensional writes. Composite hosts also fence
 * the channel, controller and full ordered membership until all physical leases have closed.
 */
public final class SpatialEnergyStorage {
    public static final String MARKER_TAG = "ae2SpatialEnergy";
    private static final String AMOUNT_TAG = "internalCurrentPower";
    private static final String MAXIMUM_TAG = "internalMaxPower";
    private static final String PENDING_NEIGHBOR_TAG = "neighborChangePending";
    private static final double CONTROLLER_CAPACITY = 8000;
    private static final Object2ObjectOpenHashMap<String, Layout> BY_ID = new Object2ObjectOpenHashMap<>();
    private static final Reference2ObjectOpenHashMap<Class<?>, Layout> BY_TYPE = new Reference2ObjectOpenHashMap<>();

    private SpatialEnergyStorage() {}

    /** A linear, same-world AE store. Return null unless assembled and bound to this controller. */
    public interface Composite extends IAEPowerStorage {
        /** Side-effect free, including while locked. Include empty cells and the unused tail in extraction order. */
        @Nullable Members spatialMembers();
    }

    public record Members(TileEntity controller, List<? extends TileEntity> cells) {
        public Members {
            Objects.requireNonNull(controller);
            cells = new ObjectImmutableList<>(cells);
        }
    }

    /**
     * Opt-in physical tile. Amounts are doubles in AE units, with no transfer limit or remainder rounding.
     * Persist MARKER_TAG verbatim and use a permanent per-instance guard. Block ordinary writes, simulations
     * and display changes while locked. Invalidate the guard on removal and unload.
     */
    public interface Participant {
        Guard spatialEnergyGuard();
        double spatialAmount();
        double spatialCapacity();
        @Nullable NBTBase spatialEnergyMarker();
        /** Check guard.requireAccess(lease), then install both fields silently. Never call normal extraction. */
        void installSpatialEnergy(double amount, NBTTagCompound marker, Lease lease);
        /** Refresh routing on reservation, publication and release. Defer visual updates while locked. */
        void publishSpatialEnergy();
    }

    private record Layout(String id, String tileType, String amount, String capacity) {}

    /**
     * Register after tile registration and before WAL recovery. The names identify top-level double tags.
     * Kind IDs are durable schema IDs. A different schema needs a new ID. No live adapter runs during patching.
     */
    public static synchronized void registerParticipant(String kind, Class<? extends TileEntity> type,
                                                        String amountTag, String capacityTag) {
        var key = TileEntity.getKey(type);
        if (key == null || !Participant.class.isAssignableFrom(type) || !kind.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
            || !validField(amountTag) || !validField(capacityTag) || amountTag.equals(capacityTag)
            || BY_ID.containsKey(kind) || BY_TYPE.containsKey(type)) {
            throw new IllegalArgumentException("Invalid or duplicate spatial energy layout " + kind);
        }
        var layout = new Layout(kind, key.toString(), amountTag, capacityTag);
        BY_ID.put(kind, layout);
        BY_TYPE.put(type, layout);
    }

    private static boolean validField(String name) {
        return !name.isBlank() && switch (name) {
            case "id", "x", "y", "z", "ForgeData", "ForgeCaps", MARKER_TAG -> false;
            default -> true;
        };
    }

    private static synchronized @Nullable Layout layout(Class<?> type) { return BY_TYPE.get(type); }
    private static synchronized @Nullable Layout layout(String id) { return BY_ID.get(id); }

    /** Immutable fence addresses in the change's dimension. One route is shared by the whole debit group. */
    public record Route(BlockPos channel, BlockPos controller, List<BlockPos> cells) {
        public Route {
            channel = channel.toImmutable();
            controller = controller.toImmutable();
            var seen = new ObjectOpenHashSet<BlockPos>();
            seen.add(channel);
            if (!seen.add(controller) || cells.isEmpty()) throw new IllegalArgumentException("Invalid energy route");
            var copy = new ObjectArrayList<BlockPos>(cells.size());
            for (var cell : cells) {
                var pos = cell.toImmutable();
                if (!seen.add(pos)) throw new IllegalArgumentException("Duplicate energy route member");
                copy.add(pos);
            }
            cells = new ObjectImmutableList<>(copy);
        }

        private int[] encode() {
            var data = new int[Math.multiplyExact(3, Math.addExact(2, cells.size()))];
            put(data, 0, channel);
            put(data, 3, controller);
            for (int i = 0; i < cells.size(); i++) put(data, 6 + 3 * i, cells.get(i));
            return data;
        }

        private static void put(int[] data, int index, BlockPos pos) {
            data[index] = pos.getX();
            data[index + 1] = pos.getY();
            data[index + 2] = pos.getZ();
        }

        private static Route decode(int[] data) {
            if (data.length < 9 || data.length % 3 != 0) throw new IllegalArgumentException("Invalid energy route");
            var cells = new ObjectArrayList<BlockPos>(data.length / 3 - 2);
            for (int i = 6; i < data.length; i += 3) cells.add(new BlockPos(data[i], data[i + 1], data[i + 2]));
            return new Route(new BlockPos(data[0], data[1], data[2]), new BlockPos(data[3], data[4], data[5]), cells);
        }
    }

    /** Owner only. Inspect the exact, still-loaded provider without loading a chunk or touching its energy. */
    public static @Nullable Change prepare(UUID operationId, IAEPowerStorage storage, double request) {
        Objects.requireNonNull(operationId);
        if (!finite(request) || request < StoredEnergyAmount.MIN_AMOUNT || !(storage instanceof TileEntity tile)
            || !(tile.getWorld() instanceof WorldServer level)) return null;
        var kind = Kind.of(tile);
        if (kind == null || kind == Kind.PARTICIPANT) return null;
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
            capacity, before, after, extracted, null, null, -1, null);
    }

    /**
     * Expand one already multiplied overlay request. A composite uses the same running sum as a normal
     * extraction with PowerMultiplier.ONE. A failed provider must abort the route, never be skipped.
     */
    public static @Nullable List<Change> prepareChanges(UUID id, IAEPowerStorage storage, double request) {
        if (!(storage instanceof Composite composite)) {
            var change = prepare(id, storage, request);
            return change == null ? null : ObjectList.of(change);
        }
        Objects.requireNonNull(id);
        if (!finite(request) || request < StoredEnergyAmount.MIN_AMOUNT || !(storage instanceof TileEntity channel)
            || !(channel.getWorld() instanceof WorldServer level) || !current(level, channel, channel.getPos())
            || !storage.isAEPublicPowerStorage() || !storage.getPowerFlow().isAllowExtraction()) return null;
        var members = composite.spatialMembers();
        if (members == null || members.cells.isEmpty() || !current(level, members.controller, members.controller.getPos()))
            return null;
        var seen = new ObjectOpenHashSet<BlockPos>();
        seen.add(channel.getPos());
        if (!seen.add(members.controller.getPos())) return null;
        var guards = new ReferenceOpenHashSet<Guard>();
        var identities = new ObjectOpenHashSet<UUID>();
        var positions = new ObjectArrayList<BlockPos>(members.cells.size());
        var images = new ObjectArrayList<Image>(members.cells.size());
        double stored = 0, maximum = 0, taken = 0;
        for (var cell : members.cells) {
            if (!(cell instanceof Participant participant) || !seen.add(cell.getPos())
                || !current(level, cell, cell.getPos())) return null;
            var layout = layout(cell.getClass());
            if (layout == null) return null;
            var guard = participant.spatialEnergyGuard();
            if (guard == null || guard.isLocked() || !guards.add(guard)) return null;
            var tag = participant.spatialEnergyMarker();
            var previous = readMarker(tag);
            double before = participant.spatialAmount(), capacity = participant.spatialCapacity();
            if (!finite(before) || !finite(capacity) || before > capacity || tag != null && previous == null
                || previous != null && (id.equals(previous.operation) || !identities.add(previous.identity))) return null;
            double extracted = taken >= request ? 0 : Math.min(request - taken, before);
            if (extracted > 0 && same(before - extracted, before)) return null;
            positions.add(cell.getPos().toImmutable());
            images.add(new Image(new WeakReference<>(cell), new WeakReference<>(guard), layout, previous,
                capacity, before, extracted));
            stored += before;
            maximum += capacity;
            taken += extracted;
        }
        if (!finite(stored) || !finite(maximum) || !same(stored, storage.getAECurrentPower())
            || !same(maximum, storage.getAEMaxPower()) || !same(taken, request)
            || !same(taken, storage.getExtractableAEPower(request))) return null;
        var route = new Route(channel.getPos(), members.controller.getPos(), positions);
        var binding = new Binding(new WeakReference<>(channel), new WeakReference<>(members.controller), images);
        if (!binding.matches(level, route)) return null;
        var changes = new ObjectArrayList<Change>();
        for (int i = 0; i < images.size(); i++) {
            var image = images.get(i);
            if (image.extracted > 0) {
                changes.add(new Change(id, level.provider.getDimension(), positions.get(i), image.layout.tileType,
                    Kind.PARTICIPANT, image.previous, image.capacity, image.before, image.before - image.extracted,
                    image.extracted, image.layout, route, i, binding));
            }
        }
        return new ObjectImmutableList<>(changes);
    }

    private static boolean current(WorldServer level, @Nullable TileEntity tile, BlockPos pos) {
        if (tile == null || tile.isInvalid() || tile.getWorld() != level || !pos.equals(tile.getPos())
            || tile instanceof AEBaseTile base && base.isNativeSpatialLocked()) return false;
        var chunk = resident(level, pos);
        return chunk != null && chunk.getTileEntityMap().get(pos) == tile;
    }

    private record Image(WeakReference<TileEntity> tile, WeakReference<Guard> guard, Layout layout, @Nullable Marker previous,
                         double capacity, double before, double extracted) {}

    // Only the fresh plan binds object identities. A recovered WAL targets the recorded physical images
    // even if the controller is no longer assembled. Never keep a world alive through a retained plan.
    private record Binding(WeakReference<TileEntity> channel, WeakReference<TileEntity> controller, List<Image> images) {
        boolean matches(WorldServer level, Route route) {
            var source = channel.get();
            var owner = controller.get();
            if (!(source instanceof Composite composite) || !current(level, source, route.channel)
                || !current(level, owner, route.controller)) return false;
            var members = composite.spatialMembers();
            if (members == null || members.controller != owner || members.cells.size() != images.size()) return false;
            for (int i = 0; i < images.size(); i++) {
                var image = images.get(i);
                var cell = image.tile.get();
                if (!(cell instanceof Participant participant) || members.cells.get(i) != cell
                    || !current(level, cell, route.cells.get(i)) || image.guard.get() != participant.spatialEnergyGuard()
                    || !same(image.capacity, participant.spatialCapacity()))
                    return false;
                // Debited members have their own before/after leases. Empty and unused members do not.
                if (image.extracted == 0 && (participant.spatialEnergyGuard().isLocked()
                    || !same(image.before, participant.spatialAmount())
                    || !markerMatches(participant.spatialEnergyMarker(), image.previous))) return false;
            }
            return true;
        }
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
            if (target.tile() instanceof AEBaseTile base) base.detachSpatialEnergyData();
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
        boolean acquired = false;
        try {
            acquired = lease.matches() || lease.matchesApplied();
            return acquired ? lease : null;
        } finally {
            if (!acquired) lease.close();
        }
    }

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
            if (lease != token || token != null && (!token.installing || token.notifying || !token.isCurrent())) {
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
        private boolean installing;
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
            if (notifying || installing) throw new IllegalStateException("Reentrant spatial energy application");
            if (matchesApplied()) return;
            if (!matches()) throw new IllegalStateException("Spatial energy lease no longer matches its before-image");
            installing = true;
            try {
                install(target, change, this);
            } finally {
                installing = false;
            }
            if (!matchesApplied()) throw new IllegalStateException("Spatial energy installation failed");
        }

        /** Publish after all sources have been applied. The source remains unavailable through notification. */
        public void publish() {
            if (installing || notifying || !matchesApplied()) throw new IllegalStateException("Spatial energy image is not ready to publish");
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
            if (!isOwner(level) || notifying || installing) throw new IllegalStateException("Cannot release spatial energy lease here");
            boolean resident = isSameInstance();
            closed = true;
            guard.lease = null;
            if (resident) notifyChanged(change.kind, target.tile());
        }

        private boolean isCurrent() {
            if (closed || invalidated || guard.lease != this) return false;
            var current = find(level, change);
            return current != null && current.tile() == target.tile() && current.chunk() == target.chunk()
                && guard(change.kind, target.tile()) == guard;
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
        String amountTag = change.layout == null ? AMOUNT_TAG : change.layout.amount;
        String maximumTag = change.layout == null ? MAXIMUM_TAG : change.layout.capacity;
        if (!tile.hasKey("id", TAG_STRING) || !change.tileType.equals(tile.getString("id"))
            || !tile.hasKey("x", TAG_INT) || !tile.hasKey("y", TAG_INT) || !tile.hasKey("z", TAG_INT)
            || tile.getInteger("x") != change.position.getX() || tile.getInteger("y") != change.position.getY()
            || tile.getInteger("z") != change.position.getZ() || !tile.hasKey(amountTag, TAG_DOUBLE)
            || (change.kind == Kind.CONTROLLER ? tile.hasKey(maximumTag)
                : !tile.hasKey(maximumTag, TAG_DOUBLE) || !same(tile.getDouble(maximumTag), change.capacity))) return null;

        var marker = tile.getTag(MARKER_TAG);
        double amount = tile.getDouble(amountTag);
        if (same(amount, change.after) && markerMatches(marker, change.markerAfter())) return tile.copy();
        if (!same(amount, change.before) || !markerMatches(marker, change.previous)) return null;
        var next = tile.copy();
        next.setDouble(amountTag, change.after);
        next.setTag(MARKER_TAG, change.markerAfter().write());
        if (change.kind == Kind.CELL) next.setBoolean(PENDING_NEIGHBOR_TAG, true);
        return next;
    }

    /**
     * Apply the already-durable difference to its still-loaded live tile, or recognize its exact after-image.
     * This never invokes energy listeners. The host must install all entries in its commit fence, then call
     * {@link #publish} before exposing the new state to ordinary grid activity. External participants
     * require the explicit lease API throughout the transaction.
     */
    public static boolean apply(WorldServer level, Change change) {
        if (change.kind == Kind.PARTICIPANT) return false;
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
            case PARTICIPANT -> ((Participant) tile).installSpatialEnergy(change.after, marker, Objects.requireNonNull(lease));
        }
        target.chunk().markDirty();
    }

    /** Refresh routing and scheduled display updates after all live images have been installed. */
    public static boolean publish(WorldServer level, Change change) {
        if (change.kind == Kind.PARTICIPANT) return false;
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
            case PARTICIPANT -> ((Participant) tile).publishSpatialEnergy();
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
        if (level.provider.getDimension() != change.dimension
            || change.binding != null && !change.binding.matches(level, change.route)) return null;
        var chunk = resident(level, change.position);
        if (chunk == null) return null;
        var tile = chunk.getTileEntityMap().get(change.position);
        if (tile == null || tile.isInvalid() || tile.getWorld() != level || !change.position.equals(tile.getPos())
            || tile instanceof AEBaseTile base && base.isNativeSpatialLocked()
            || Kind.of(tile) != change.kind || change.layout != null && layout(tile.getClass()) != change.layout) return null;
        var type = TileEntity.getKey(tile.getClass());
        return type != null && type.toString().equals(change.tileType) ? new Target(chunk, tile) : null;
    }

    private static boolean matches(TileEntity tile, Change change, boolean after) {
        if (change.kind == Kind.PARTICIPANT) {
            var participant = (Participant) tile;
            return same(participant.spatialCapacity(), change.capacity)
                && same(participant.spatialAmount(), after ? change.after : change.before)
                && markerMatches(participant.spatialEnergyMarker(), after ? change.markerAfter() : change.previous);
        }
        var storage = (IAEPowerStorage) tile;
        return same(storage.getAEMaxPower(), change.capacity)
            && same(storage.getAECurrentPower(), after ? change.after : change.before)
            && markerMatches(marker(change.kind, tile), after ? change.markerAfter() : change.previous);
    }

    private static @Nullable NBTBase marker(Kind kind, TileEntity tile) {
        return switch (kind) {
            case CELL -> ((TileEnergyCell) tile).spatialEnergyMarker();
            case CONTROLLER -> ((TileController) tile).spatialEnergyMarker();
            case PARTICIPANT -> ((Participant) tile).spatialEnergyMarker();
        };
    }

    private static Guard guard(Kind kind, TileEntity tile) {
        return switch (kind) {
            case CELL -> ((TileEnergyCell) tile).spatialEnergyGuard();
            case CONTROLLER -> ((TileController) tile).spatialEnergyGuard();
            case PARTICIPANT -> ((Participant) tile).spatialEnergyGuard();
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
        CELL, CONTROLLER, PARTICIPANT;

        static @Nullable Kind of(TileEntity tile) {
            var type = tile.getClass();
            if (type == TileEnergyCell.class) return CELL;
            if (type == TileController.class) return CONTROLLER;
            if (tile instanceof Participant && layout(type) != null) return PARTICIPANT;
            return null;
        }

        boolean matchesCapacity(double capacity) {
            return finite(capacity) && (this != CONTROLLER || same(capacity, CONTROLLER_CAPACITY));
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
        private final @Nullable Layout layout;
        private final @Nullable Route route;
        private final int member;
        private final @Nullable Binding binding;

        private Change(UUID operationId, int dimension, BlockPos position, String tileType, Kind kind,
                       @Nullable Marker previous, double capacity, double before, double after, double extracted,
                       @Nullable Layout layout, @Nullable Route route, int member, @Nullable Binding binding) {
            double remainder = before - extracted;
            if (tileType.isEmpty() || !kind.matchesCapacity(capacity) || !finite(before) || before > capacity
                || !finite(extracted) || extracted <= 0 || extracted > before
                || !same(after, kind != Kind.PARTICIPANT && remainder < StoredEnergyAmount.MIN_AMOUNT ? 0 : remainder)
                || (kind == Kind.PARTICIPANT ? layout == null || !layout.tileType.equals(tileType) || route == null
                    || member < 0 || member >= route.cells.size() || !route.cells.get(member).equals(position)
                    || same(before, after) : layout != null || route != null || member != -1)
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
            this.layout = layout;
            this.route = route;
            this.member = member;
            this.binding = binding;
            UUID identity = previous != null ? previous.identity() : UUID.nameUUIDFromBytes(
                ("ae2/spatial-energy/" + operationId + "/" + dimension + "/" + position.getX()
                    + "/" + position.getY() + "/" + position.getZ()).getBytes(StandardCharsets.UTF_8));
            this.applied = new Marker(identity, operationId);
        }

        public UUID operationId() { return operationId; }
        public int dimension() { return dimension; }
        public BlockPos position() { return position; }
        public String tileType() { return tileType; }
        public String kindId() { return layout == null ? kind.name() : layout.id; }
        public @Nullable Route route() { return route; }
        public double before() { return before; }
        public double after() { return after; }
        public double capacity() { return capacity; }
        /** The value the ordinary extraction reports, excluding any subthreshold remainder rounded to zero. */
        public double extracted() { return extracted; }

        private Marker markerAfter() { return applied; }

        public NBTTagCompound write() {
            return write(null);
        }

        private NBTTagCompound write(@Nullable Route preceding) {
            var tag = new NBTTagCompound();
            tag.setInteger("format", route == null ? 1 : 2);
            tag.setUniqueId("operation", operationId);
            tag.setInteger("dimension", dimension);
            tag.setIntArray("position", new int[]{position.getX(), position.getY(), position.getZ()});
            tag.setString("tile", tileType);
            tag.setString("kind", kindId());
            if (route != null) {
                tag.setInteger("member", member);
                if (!route.equals(preceding)) tag.setIntArray("route", route.encode());
            }
            tag.setDouble("capacity", capacity);
            tag.setDouble("before", before);
            tag.setDouble("after", after);
            tag.setDouble("extracted", extracted);
            if (previous != null) tag.setTag("previous", previous.write());
            tag.setTag("applied", applied.write());
            return tag;
        }

        public static Change read(NBTTagCompound tag) {
            return read(tag, null);
        }

        private static Change read(NBTTagCompound tag, @Nullable Route preceding) {
            var pos = tag.getIntArray("position");
            int format = tag.getInteger("format");
            if ((format != 1 && format != 2) || !tag.hasUniqueId("operation") || pos.length != 3
                || !tag.hasKey("applied", TAG_COMPOUND)) {
                throw new IllegalArgumentException("Invalid spatial energy data");
            }
            var previous = readMarker(tag.getTag("previous"));
            var kind = tag.getString("kind");
            var route = format == 1 ? null : tag.hasKey("route") ? Route.decode(tag.getIntArray("route")) : preceding;
            var change = new Change(tag.getUniqueId("operation"), tag.getInteger("dimension"),
                new BlockPos(pos[0], pos[1], pos[2]), tag.getString("tile"), format == 1 ? Kind.valueOf(kind) : Kind.PARTICIPANT,
                previous, tag.getDouble("capacity"), tag.getDouble("before"), tag.getDouble("after"),
                tag.getDouble("extracted"), format == 1 ? null : layout(kind), route,
                format == 1 ? -1 : tag.getInteger("member"), null);
            if (!change.write(preceding).equals(tag)) throw new IllegalArgumentException("Malformed spatial energy data");
            return change;
        }

        /** Store a shared membership vector only once per consecutive group, keeping the WAL linear in cell count. */
        @ApiStatus.Internal
        public static NBTTagList writeRows(List<Change> changes) {
            var rows = new NBTTagList();
            Route preceding = null;
            for (var change : changes) {
                rows.appendTag(change.write(preceding));
                preceding = change.route;
            }
            return rows;
        }

        @ApiStatus.Internal
        public static List<Change> readRows(NBTTagList rows) {
            var changes = new ObjectArrayList<Change>(rows.tagCount());
            Route preceding = null;
            for (int i = 0; i < rows.tagCount(); i++) {
                var change = read(rows.getCompoundTagAt(i), preceding);
                changes.add(change);
                preceding = change.route;
            }
            return changes;
        }

        /** Reject aliases even in uncharged members, reversed debits, and split or overlapping routes. */
        @ApiStatus.Internal
        public static boolean validOrder(List<Change> changes) {
            record Address(int dimension, BlockPos pos) {}
            var seen = new ObjectOpenHashSet<Address>();
            var identities = new ObjectOpenHashSet<UUID>();
            Change last = null;
            for (var change : changes) {
                if (!identities.add(change.applied.identity)) return false;
                int dimension = change.dimension;
                var route = change.route;
                if (route == null) {
                    if (!seen.add(new Address(dimension, change.position))) return false;
                } else if (last != null && last.dimension == dimension && route.equals(last.route)) {
                    if (change.member <= last.member || last.after != 0) return false;
                } else {
                    if (!seen.add(new Address(dimension, route.channel))
                        || !seen.add(new Address(dimension, route.controller))) return false;
                    for (var pos : route.cells) if (!seen.add(new Address(dimension, pos))) return false;
                }
                last = change;
            }
            return true;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Change change && operationId.equals(change.operationId) && dimension == change.dimension
                && position.equals(change.position) && tileType.equals(change.tileType) && kind == change.kind
                && Objects.equals(layout, change.layout) && Objects.equals(route, change.route) && member == change.member
                && Objects.equals(previous, change.previous) && same(capacity, change.capacity)
                && same(before, change.before) && same(after, change.after) && same(extracted, change.extracted);
        }

        @Override
        public int hashCode() {
            return Objects.hash(operationId, dimension, position, tileType, kind, layout, route, member, previous,
                capacity, before, after, extracted);
        }
    }
}
