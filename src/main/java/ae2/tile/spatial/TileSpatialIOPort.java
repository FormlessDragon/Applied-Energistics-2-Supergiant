/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2014, AlgorithmX2, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.tile.spatial;

import ae2.api.config.Actionable;
import ae2.api.config.PowerMultiplier;
import ae2.api.config.YesNo;
import ae2.api.implementations.items.ISpatialStorageCell;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.GridFlags;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IGridNodeListener;
import ae2.api.networking.energy.IEnergyService;
import ae2.api.networking.energy.SpatialEnergyStorage.Route;
import ae2.api.networking.events.GridSpatialEvent;
import ae2.api.networking.spatial.ISpatialService;
import ae2.api.networking.spatial.SpatialStorageTransactions;
import ae2.api.networking.spatial.SpatialStorageTransactions.Commit;
import ae2.api.networking.spatial.SpatialStorageTransactions.Handler;
import ae2.api.networking.spatial.SpatialStorageTransactions.Intent;
import ae2.api.networking.spatial.SpatialStorageTransactions.Operation;
import ae2.api.networking.spatial.SpatialStorageTransactions.Outcome;
import ae2.api.networking.spatial.SpatialStorageTransactions.Plot;
import ae2.api.networking.spatial.SpatialStorageTransactions.Port;
import ae2.api.networking.spatial.SpatialStorageTransactions.PortKey;
import ae2.api.networking.spatial.SpatialStorageTransactions.PortLease;
import ae2.api.util.AECableType;
import ae2.core.AELog;
import ae2.core.definitions.AEBlocks;
import ae2.hooks.ticking.TickHandler;
import ae2.items.storage.SpatialStorageCellItem;
import ae2.me.service.EnergyService;
import ae2.spatial.SpatialStoragePlotManager;
import ae2.tile.grid.AENetworkedInvTile;
import ae2.util.ILevelRunnable;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.FilteredInternalInventory;
import ae2.util.inv.filter.IAEItemFilter;
import io.netty.buffer.ByteBuf;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

import static net.minecraftforge.common.util.Constants.NBT.TAG_COMPOUND;

public class TileSpatialIOPort extends AENetworkedInvTile {
    private static final YesNo[] YES_NO_VALUES = YesNo.values();
    private static final String TRANSACTION = "spatialTransaction";
    private static final String PORT_ID = "spatialPort";
    private static final String REVISION = "spatialRevision";
    private static final String COMMITTED = "spatialCommitted";
    private static final String REJECTED = "spatialRejected";
    private static final int STREAM_VERSION = 1;

    private final PortInventory inv = new PortInventory();
    private final InternalInventory invExt = new FilteredInternalInventory(this.inv, new SpatialIOFilter());
    private final ILevelRunnable transitionCallback = level -> transition();
    private final ManagedPort managedPort = new ManagedPort();
    private YesNo lastRedstoneState = YesNo.UNDECIDED;
    private boolean active;
    private @Nullable UUID portId;
    private @Nullable UUID lastCommitted;
    private @Nullable UUID lastRejected;
    private @Nullable Operation pending;
    private @Nullable NBTTagCompound unreadableTransaction;
    private long revision;
    private boolean callingHost;
    private boolean finishing;
    private @Nullable CommitLease commitLease;
    private boolean reconciled;
    private @Nullable UUID clientPortId;
    private long clientRevision = -1;

    public TileSpatialIOPort() {
        this.getMainNode().setFlags(GridFlags.REQUIRE_CHANNEL);
    }

    @Override
    public void loadTag(NBTTagCompound data) {
        if (commitLease != null) return;
        super.loadTag(data);
        if (data.hasKey("lastRedstoneState")) {
            int state = data.getInteger("lastRedstoneState");
            this.lastRedstoneState = state >= 0 && state < YES_NO_VALUES.length
                ? YES_NO_VALUES[state]
                : YesNo.UNDECIDED;
        }
        portId = data.hasUniqueId(PORT_ID) ? data.getUniqueId(PORT_ID) : null;
        lastCommitted = data.hasUniqueId(COMMITTED) ? data.getUniqueId(COMMITTED) : null;
        lastRejected = data.hasUniqueId(REJECTED) ? data.getUniqueId(REJECTED) : null;
        revision = data.getLong(REVISION);
        pending = null;
        reconciled = false;
        unreadableTransaction = null;
        if (data.hasKey(TRANSACTION)) {
            try {
                if (!data.hasKey(TRANSACTION, TAG_COMPOUND)) throw new IllegalArgumentException("Invalid tag type");
                var operation = Operation.read(data.getCompoundTag(TRANSACTION));
                if (portId == null || !portId.equals(operation.intent().port().identity())
                    || !(revision == operation.intent().revision()
                        || revision == operation.committedRevision() && operation.id().equals(lastCommitted))) {
                    throw new IllegalArgumentException("Invalid port transaction revision");
                }
                pending = operation;
            } catch (IllegalArgumentException ex) {
                unreadableTransaction = new NBTTagCompound();
                unreadableTransaction.setTag(TRANSACTION, data.getTag(TRANSACTION).copy());
                AELog.warn(ex, "Unrecognized spatial transaction. The port will remain locked at " + this.pos);
            }
        }
    }

    @Override
    public void saveAdditional(NBTTagCompound data) {
        super.saveAdditional(data);
        data.setInteger("lastRedstoneState", this.lastRedstoneState.ordinal());
        if (portId != null) data.setUniqueId(PORT_ID, portId);
        if (revision != 0) data.setLong(REVISION, revision);
        if (lastCommitted != null) data.setUniqueId(COMMITTED, lastCommitted);
        if (lastRejected != null) data.setUniqueId(REJECTED, lastRejected);
        if (pending != null) data.setTag(TRANSACTION, pending.write());
        else if (unreadableTransaction != null)
            data.setTag(TRANSACTION, unreadableTransaction.getTag(TRANSACTION).copy());
        else data.removeTag(TRANSACTION);
    }

    @Override
    protected void writeToStream(ByteBuf data) {
        super.writeToStream(data);
        data.writeBoolean(this.isActive());
        if (portId != null) {
            data.writeByte(STREAM_VERSION);
            data.writeLong(portId.getMostSignificantBits());
            data.writeLong(portId.getLeastSignificantBits());
            data.writeLong(revision);
        }
    }

    @Override
    protected boolean readFromStream(ByteBuf data) {
        boolean changed = super.readFromStream(data);
        if (data.readableBytes() < 1) {
            AELog.error("Malformed spatial IO port update payload at %s: missing active state byte", this.pos);
            return changed;
        }
        boolean nextActive = data.readBoolean();
        if (data.isReadable()) {
            if (data.readableBytes() < 25 || data.readUnsignedByte() != STREAM_VERSION) return changed;
            var incomingPort = new UUID(data.readLong(), data.readLong());
            long incomingRevision = data.readLong();
            if (incomingPort.equals(clientPortId) && incomingRevision < clientRevision) return changed;
            changed |= !incomingPort.equals(clientPortId) || incomingRevision != clientRevision;
            clientPortId = incomingPort;
            clientRevision = incomingRevision;
        }
        changed = changed || this.active != nextActive;
        this.active = nextActive;
        return changed;
    }

    public void updateRedstoneState() {
        if (this.world == null) {
            return;
        }

        YesNo currentState = this.world.isBlockPowered(this.pos) ? YesNo.YES : YesNo.NO;
        if (this.lastRedstoneState != currentState) {
            this.lastRedstoneState = currentState;
            if (currentState == YesNo.YES) {
                this.triggerTransition();
            }
            this.saveChanges();
        }
    }

    private void triggerTransition() {
        if (this.world != null && !this.world.isRemote) {
            ItemStack cell = this.inv.raw(0);
            if (pending != null || this.isSpatialCell(cell)) {
                TickHandler.instance().addCallable(null, this.transitionCallback);
            }
        }
    }

    private boolean isSpatialCell(ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof ISpatialStorageCell spatialStorageCell)) {
            return false;
        }
        return spatialStorageCell.isSpatialStorage(stack);
    }

    private void transition() {
        if (!(this.world instanceof WorldServer level)) {
            return;
        }
        if (unreadableTransaction != null || callingHost || finishing || commitLease != null) return;
        var boundHost = SpatialStorageTransactions.handler(level);
        if (pending != null) {
            if (boundHost != null) recoverManagedPort(level);
            return;
        }
        if (boundHost != null && !reconciled) {
            recoverManagedPort(level);
            if (!reconciled || pending != null) return;
        }

        ItemStack cell = this.inv.raw(0);
        if (!this.isSpatialCell(cell) || !this.inv.raw(1).isEmpty()) {
            return;
        }

        if (!this.getMainNode().isActive()) {
            return;
        }

        ISpatialStorageCell spatialCell = (ISpatialStorageCell) cell.getItem();
        this.getMainNode().ifPresent((grid, node) -> {
            ISpatialService spatial = grid.getSpatialService();
            if (!spatial.isValidRegion() || !(spatial.getLevel() instanceof WorldServer regionLevel)) {
                return;
            }

            IEnergyService energy = grid.getEnergyService();
            long requiredPower = spatial.requiredPower();
            double extracted = energy.extractAEPower(requiredPower, Actionable.SIMULATE, PowerMultiplier.CONFIG);
            if (Math.abs(extracted - requiredPower) >= requiredPower * 0.001) {
                return;
            }

            Handler host = SpatialStorageTransactions.handler(level);
            Handler regionHost = SpatialStorageTransactions.handler(regionLevel);
            if (host != null || regionHost != null || SpatialStoragePlotManager.INSTANCE.isTransactionManaged(level)) {
                if (host != null && host == regionHost && SpatialStoragePlotManager.INSTANCE.isTransactionManaged(level)) {
                    submitManaged(level, host, grid, node, spatial, regionLevel, cell, requiredPower);
                }
                return;
            }

            GridSpatialEvent event = grid.postEvent(new GridSpatialEvent(this.getWorld(), this.getPos(), requiredPower));
            if (event.isTransitionPrevented()) {
                return;
            }

            int playerId = node.getOwningPlayerId();
            if (spatialCell.doSpatialTransition(cell, regionLevel, spatial.getMin(), spatial.getMax(), playerId)) {
                energy.extractAEPower(requiredPower, Actionable.MODULATE, PowerMultiplier.CONFIG);
                this.inv.setItemDirect(0, ItemStack.EMPTY);
                this.inv.setItemDirect(1, cell);
            }
        });
    }

    @Override
    public void onReady() {
        super.onReady();
        if (world instanceof WorldServer level) recoverManagedPort(level);
    }

    @Override
    public void onChunkUnloaded() {
        reconciled = false;
        if (commitLease != null) commitLease.invalidated = true;
        super.onChunkUnloaded();
    }

    @Override
    public void setRemoved() {
        if (commitLease != null) commitLease.invalidated = true;
        super.setRemoved();
    }

    private void recoverManagedPort(WorldServer level) {
        Handler host = SpatialStorageTransactions.handler(level);
        if (host == null || callingHost || finishing || commitLease != null || unreadableTransaction != null
            || !isCurrent(level)) return;
        if (portId == null) {
            portId = UUID.randomUUID();
            saveChanges();
        }
        callingHost = true;
        try {
            reconciled = host.recover(level, managedPort);
        } finally {
            callingHost = false;
        }
    }

    private void submitManaged(WorldServer level, Handler host, IGrid grid, IGridNode node, ISpatialService spatial,
                               WorldServer region, ItemStack cell, long power) {
        if (!isCurrent(level) || power <= 0 || cell.getCount() != 1
            || cell.getItem().getClass() != SpatialStorageCellItem.class) return;
        var min = spatial.getMin();
        var max = spatial.getMax();
        if (min == null || max == null || inside(level.provider.getDimension(), pos, region.provider.getDimension(),
            min, max)) return;
        var nativeCell = (SpatialStorageCellItem) cell.getItem();
        int existing = nativeCell.getStoredPlotId(cell);
        var identity = portId != null ? portId : UUID.randomUUID();
        Intent intent;
        try {
            intent = new Intent(UUID.randomUUID(), new PortKey(identity, level.provider.getDimension(), pos), revision,
                region.provider.getDimension(), region.provider.getDimensionType().getName(), min, max,
                node.getOwningPlayerId(), power, System.currentTimeMillis(), existing, cell.writeToNBT(new NBTTagCompound()));
        } catch (IllegalArgumentException ex) {
            return;
        }
        var size = intent.size();
        int capacity = nativeCell.getMaxStoredDim(cell);
        if (size.getX() > capacity || size.getY() > capacity || size.getZ() > capacity) return;

        callingHost = true;
        try {
            var event = grid.postEvent(new GridSpatialEvent(level, pos, power));
            if (event.isTransitionPrevented() || !isCurrent(level) || inv.raw(0) != cell || revision != intent.revision()
                || !matchesInput(intent) || matchingEnergy(intent) == null) return;
            var plot = host.resolvePlot(level, intent);
            if (plot == null) return;
            Operation operation;
            try {
                operation = new Operation(intent, plot);
            } catch (IllegalArgumentException ex) {
                host.discardReservation(level, intent, plot);
                return;
            }
            if (!isCurrent(level) || inv.raw(0) != cell || revision != intent.revision() || !matchesInput(intent)
                || matchingEnergy(intent) == null
                || !SpatialStoragePlotManager.INSTANCE.matchesTransactionPlot(level, plot)
                || plot.dimension() == intent.world()
                || insidePlotWithFrame(plot, level.provider.getDimension(), pos)) {
                host.discardReservation(level, intent, plot);
                return;
            }
            portId = identity;
            pending = operation;
            saveChanges();
            if (!host.submit(level, managedPort, operation) && pending == operation) {
                pending = null;
                saveChanges();
            }
        } finally {
            callingHost = false;
        }
    }

    private static boolean inside(int dimension, BlockPos pos, int world, BlockPos min, BlockPos max) {
        return dimension == world && pos.getX() > min.getX() && pos.getX() < max.getX()
            && pos.getY() > min.getY() && pos.getY() < max.getY() && pos.getZ() > min.getZ() && pos.getZ() < max.getZ();
    }

    private static boolean insidePlotWithFrame(SpatialStorageTransactions.Plot plot, int dimension, BlockPos pos) {
        var origin = plot.origin();
        var size = plot.size();
        return dimension == plot.dimension() && (long) pos.getX() - origin.getX() >= -1
            && (long) pos.getX() - origin.getX() <= size.getX() && (long) pos.getY() - origin.getY() >= -1
            && (long) pos.getY() - origin.getY() <= size.getY() && (long) pos.getZ() - origin.getZ() >= -1
            && (long) pos.getZ() - origin.getZ() <= size.getZ();
    }

    private boolean isCurrent(WorldServer level) {
        return currentChunk(level) != null;
    }

    private @Nullable Chunk currentChunk(WorldServer level) {
        var server = level.getMinecraftServer();
        if (server == null || !server.isCallingFromMinecraftThread() || isInvalid() || this.world != level) return null;
        var chunk = level.getChunkProvider().loadedChunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
        return chunk != null && !chunk.unloadQueued && chunk.getTileEntityMap().get(pos) == this ? chunk : null;
    }

    /** Owner-side rebind used by SpatialStorageTransactions.loadedPort. */
    public @Nullable Port transactionPort() {
        return portId != null && unreadableTransaction == null && world instanceof WorldServer level && isCurrent(level)
            ? managedPort : null;
    }

    private boolean matchesInput(Intent intent) {
        var cell = inv.raw(0);
        return !cell.isEmpty() && inv.raw(1).isEmpty() && intent.input().equals(cell.writeToNBT(new NBTTagCompound()));
    }

    private @Nullable IEnergyService matchingEnergy(Intent intent) {
        if (!(world instanceof WorldServer owner) || !getMainNode().isActive()) return null;
        var main = getMainNode().getNode();
        var grid = main != null ? main.grid() : null;
        if (grid == null || main.getOwningPlayerId() != intent.owner()) return null;
        var spatial = grid.getSpatialService();
        if (!spatial.isValidRegion() || !(spatial.getLevel() instanceof WorldServer region)
            || region.getMinecraftServer() != owner.getMinecraftServer() || region.provider.getDimension() != intent.world()
            || !intent.worldName().equals(region.provider.getDimensionType().getName())
            || !intent.min().equals(spatial.getMin()) || !intent.max().equals(spatial.getMax())
            || spatial.requiredPower() != intent.power()) return null;
        var energy = grid.getEnergyService();
        return Math.abs(energy.extractAEPower(intent.power(), Actionable.SIMULATE, PowerMultiplier.CONFIG)
            - intent.power()) < intent.power() * 0.001 ? energy : null;
    }

    private static NBTTagCompound output(Operation operation) {
        return SpatialStorageCellItem.withStoredDimension(operation.intent().input(), operation.plot().id(), operation.plot().size());
    }

    private static NBTTagCompound portAfterImage(Operation operation, NBTTagCompound before) {
        var after = before.copy();
        var items = new NBTTagList();
        var stored = output(operation);
        stored.setInteger("Slot", 1);
        items.appendTag(stored);
        after.setTag("inv", items);
        after.setLong(REVISION, operation.committedRevision());
        after.setUniqueId(COMMITTED, operation.id());
        return after;
    }

    private class ManagedPort implements Port {
        @Override
        public PortKey key() {
            if (portId == null || !(world instanceof WorldServer level) || !isCurrent(level))
                throw new IllegalStateException("Spatial port is unavailable");
            return new PortKey(portId, level.provider.getDimension(), pos);
        }

        @Override
        public @Nullable Operation pending() {
            key();
            return TileSpatialIOPort.this.pending;
        }

        @Override
        public @Nullable Commit prepareCommit(Operation operation) {
            if (!(world instanceof WorldServer level) || !isCurrent(level) || finishing || commitLease != null
                || !operation.equals(pending) || !operation.intent().port().equals(key())
                || revision != operation.intent().revision() || !matchesInput(operation.intent())) return null;
            var intent = operation.intent();
            var plot = operation.plot();
            var host = SpatialStorageTransactions.handler(level);
            if (host == null || !SpatialStoragePlotManager.INSTANCE.matchesTransactionPlot(level, plot)
                || host != SpatialStorageTransactions.handler(level.getMinecraftServer(), intent.world())
                || !(matchingEnergy(intent) instanceof EnergyService energy)) return null;
            var power = energy.prepareSpatialPower(operation.id(), intent.power());
            if (power == null) return null;
            Route previous = null;
            for (var change : power.changes()) {
                int dimension = change.dimension();
                var location = change.position();
                if (host != SpatialStorageTransactions.handler(level.getMinecraftServer(), dimension)
                    || overlapsSwap(intent, plot, dimension, location)) return null;
                var route = change.route();
                if (route != null && route != previous) {
                    if (overlapsSwap(intent, plot, dimension, route.channel())
                        || overlapsSwap(intent, plot, dimension, route.controller())) return null;
                    for (var pos : route.cells()) if (overlapsSwap(intent, plot, dimension, pos)) return null;
                }
                previous = route;
            }
            var before = writeToNBT(new NBTTagCompound());
            return new Commit(operation, before, portAfterImage(operation, before), power);
        }

        private static boolean overlapsSwap(Intent intent, Plot plot, int dimension, BlockPos location) {
            return inside(dimension, location, intent.world(), intent.min(), intent.max())
                || insidePlotWithFrame(plot, dimension, location);
        }

        @Override
        public @Nullable PortLease tryAcquire(Operation operation, Commit commit) {
            if (!(world instanceof WorldServer level) || commitLease != null || finishing || portId == null
                || !operation.equals(commit.operation()) || !operation.equals(pending)
                || SpatialStorageTransactions.handler(level) == null) return null;
            var chunk = currentChunk(level);
            if (chunk == null || !operation.intent().port().equals(key())) return null;

            var before = commit.before();
            if (!portAfterImage(operation, before).equals(commit.after())) return null;
            var lease = new CommitLease(level, chunk, operation, before);
            commitLease = lease;
            boolean acquired = false;
            try {
                if (!lease.matches()) return null;
                inv.detachInput();
                acquired = lease.matches();
                return acquired ? lease : null;
            } finally {
                if (!acquired) lease.close();
            }
        }

        @Override
        public boolean finish(Operation operation, Outcome outcome) {
            if (commitLease != null) return false;
            return finishReceipt(operation, outcome);
        }

        private boolean finishReceipt(Operation operation, Outcome outcome) {
            if (outcome == null) throw new IllegalArgumentException("Missing spatial outcome");
            if (!(world instanceof WorldServer level) || !isCurrent(level) || finishing || portId == null
                || unreadableTransaction != null || !operation.intent().port().equals(key())) return false;
            var host = SpatialStorageTransactions.handler(level);
            if (host == null) return false;
            if (pending == null) return outcome == Outcome.COMMITTED
                ? revision >= operation.committedRevision() && operation.id().equals(lastCommitted)
                : revision >= operation.intent().revision() && operation.id().equals(lastRejected);
            if (!operation.equals(pending)) return false;
            if (outcome == Outcome.REJECTED) {
                if (revision != operation.intent().revision()) return false;
                lastRejected = operation.id();
                pending = null;
                reconciled = false;
                saveChanges();
                return true;
            }

            finishing = true;
            try {
                if (revision == operation.intent().revision()) {
                    if (!matchesInput(operation.intent())) return false;
                    var cell = inv.raw(0);
                    if (!(cell.getItem() instanceof SpatialStorageCellItem nativeCell)
                        || cell.getItem().getClass() != SpatialStorageCellItem.class) return false;
                    nativeCell.setStoredDimension(cell, operation.plot().id(), operation.plot().size());
                    inv.install(cell);
                    revision = operation.committedRevision();
                    lastCommitted = operation.id();
                    if (commitLease == null) saveChanges();
                } else if (revision != operation.committedRevision() || !operation.id().equals(lastCommitted)
                    || !inv.raw(0).isEmpty() || inv.raw(1).isEmpty()
                    || !output(operation).equals(inv.raw(1).writeToNBT(new NBTTagCompound()))) {
                    return false;
                }

                pending = null;
                reconciled = false;
                if (commitLease != null) {
                    commitLease.chunk.markDirty();
                } else {
                    saveChanges();
                }
                markForClientUpdate();
                return true;
            } finally {
                finishing = false;
            }
        }
    }

    private final class CommitLease implements PortLease {
        private final WorldServer level;
        private final Chunk chunk;
        private final Operation operation;
        private final NBTTagCompound before;
        private boolean finished;
        private boolean closed;
        private boolean invalidated;

        private CommitLease(WorldServer level, Chunk chunk, Operation operation, NBTTagCompound before) {
            this.level = level;
            this.chunk = chunk;
            this.operation = operation;
            this.before = before;
        }

        private boolean isCurrent() {
            return !closed && !invalidated && commitLease == this && currentChunk(level) == chunk
                && operation.intent().port().equals(managedPort.key());
        }

        @Override
        public boolean matches() {
            return isCurrent() && !finished && revision == operation.intent().revision() && operation.equals(pending)
                && matchesInput(operation.intent()) && before.equals(writeToNBT(new NBTTagCompound()));
        }

        @Override
        public boolean finish() {
            if (!isCurrent() || finishing) return false;
            if (!finished) finished = managedPort.finishReceipt(operation, Outcome.COMMITTED);
            return finished;
        }

        @Override
        public void close() {
            if (closed) return;
            var server = level.getMinecraftServer();
            if (server == null || !server.isCallingFromMinecraftThread() || finishing) {
                throw new IllegalStateException("Cannot close a spatial port lease here");
            }
            closed = true;
            if (commitLease == this) commitLease = null;
        }
    }

    private boolean slotsLocked() {
        return pending != null || unreadableTransaction != null || commitLease != null;
    }

    public boolean isSpatialTransactionPending() {
        return slotsLocked();
    }

    private final class PortInventory extends AppEngInternalInventory {
        private boolean installing;

        private PortInventory() {
            super(TileSpatialIOPort.this, 2);
        }

        private ItemStack raw(int slot) {
            return super.getStackInSlot(slot);
        }

        private void detachInput() {
            var detached = raw(0).copy();
            installing = true;
            try {
                super.setItemDirect(0, detached);
            } finally {
                installing = false;
            }
        }

        @Override
        public void readFromNBT(NBTTagCompound data, String name) {
            if (commitLease == null) super.readFromNBT(data, name);
        }

        private void install(ItemStack cell) {
            installing = true;
            try {
                super.setItemDirect(0, ItemStack.EMPTY);
                super.setItemDirect(1, cell);
            } finally {
                installing = false;
            }
        }

        @Override
        protected void onContentsChanged(int slot) {
            if (!installing) {
                if (portId != null && revision < Long.MAX_VALUE) revision++;
                super.onContentsChanged(slot);
            }
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            var stack = raw(slot);
            return slotsLocked() ? stack.copy() : stack;
        }

        @Override
        public void setItemDirect(int slot, ItemStack stack) {
            if (!slotsLocked()) super.setItemDirect(slot, stack);
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            return slotsLocked() ? stack : super.insertItem(slot, stack, simulate);
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            return slotsLocked() ? ItemStack.EMPTY : super.extractItem(slot, amount, simulate);
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return !slotsLocked() && super.isItemValid(slot, stack);
        }
    }

    public boolean isActive() {
        if (this.world != null && !this.world.isRemote) {
            return this.getMainNode().isOnline();
        }
        return this.active;
    }

    @Override
    public void onMainNodeStateChanged(IGridNodeListener.State reason) {
        if (reason != IGridNodeListener.State.GRID_BOOT) {
            this.markForUpdate();
        }
    }

    @Override
    public ItemStack getItemFromTile() {
        return AEBlocks.SPATIAL_IO_PORT.stack();
    }

    @Override
    public AECableType getCableConnectionType(EnumFacing dir) {
        return super.getCableConnectionType(dir);
    }

    @Override
    protected InternalInventory getExposedInventoryForSide(EnumFacing side) {
        return this.invExt;
    }

    @Override
    public InternalInventory getInternalInventory() {
        return this.inv;
    }

    private class SpatialIOFilter implements IAEItemFilter {
        @Override
        public boolean allowExtract(InternalInventory inv, int slot, int amount) {
            return slot == 1;
        }

        @Override
        public boolean allowInsert(InternalInventory inv, int slot, ItemStack stack) {
            return slot == 0 && TileSpatialIOPort.this.isSpatialCell(stack);
        }
    }
}
