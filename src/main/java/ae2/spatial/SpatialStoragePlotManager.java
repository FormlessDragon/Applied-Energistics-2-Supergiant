/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2017, AlgorithmX2, All rights reserved.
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

package ae2.spatial;

import ae2.api.networking.spatial.SpatialStorageTransactions;
import ae2.api.networking.spatial.SpatialStorageTransactions.Free;
import ae2.api.networking.spatial.SpatialStorageTransactions.Handler;
import ae2.api.networking.spatial.SpatialStorageTransactions.Operation;
import ae2.api.networking.spatial.SpatialStorageTransactions.Plot;
import ae2.core.AELog;
import ae2.core.definitions.AEBlocks;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.block.state.IBlockState;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.storage.MapStorage;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.fml.common.FMLCommonHandler;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class SpatialStoragePlotManager {

    public static final SpatialStoragePlotManager INSTANCE = new SpatialStoragePlotManager();

    private SpatialStoragePlotManager() {
    }

    public WorldServer getLevel() {
        MinecraftServer server = requireServer();
        int dimensionId = SpatialStorageDimensionIds.getDimensionId();
        if (SpatialStorageTransactions.handler(server, dimensionId) != null) {
            return requirePreparedLevel(dimensionId);
        }
        SpatialStorageDimensionIds.init();
        WorldServer level = DimensionManager.getWorld(dimensionId);
        if (level == null) {
            DimensionManager.initDimension(dimensionId);
            level = DimensionManager.getWorld(dimensionId);
        }
        if (level == null) {
            throw new IllegalStateException("The storage cell level is missing.");
        }
        return level;
    }

    private static MinecraftServer requireServer() {
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) throw new IllegalStateException("No server is currently running.");
        return server;
    }

    private static WorldServer requirePreparedLevel(int dimensionId) {
        WorldServer level = DimensionManager.getWorld(dimensionId);
        if (level == null) {
            throw new IllegalStateException("The transaction host has not prepared the spatial storage dimension.");
        }
        return level;
    }

    private static void requireOwner(WorldServer storage) {
        var server = storage.getMinecraftServer();
        if (server == null || !server.isCallingFromMinecraftThread()
            || !(storage.provider instanceof WorldProviderSpatial)
            || storage.provider.getDimension() != SpatialStorageDimensionIds.getDimensionId()
            || DimensionManager.getWorld(storage.provider.getDimension()) != storage) {
            throw new IllegalStateException("Spatial metadata requires the current spatial world on its owner thread.");
        }
    }

    private static @Nullable SpatialStorageWorldData getWorldData(WorldServer level, boolean writable) {
        MapStorage storage = level.getPerWorldStorage();
        SpatialStorageWorldData result = (SpatialStorageWorldData) storage.getOrLoadData(
            SpatialStorageWorldData.class, SpatialStorageWorldData.ID);
        if (result == null) {
            SpatialStorageWorldData legacy = (SpatialStorageWorldData) storage.getOrLoadData(
                SpatialStorageWorldData.class, SpatialStorageWorldData.LEGACY_ID);
            if (!writable) return legacy;
            result = new SpatialStorageWorldData(SpatialStorageWorldData.ID);
            if (legacy != null) {
                result.copyFrom(legacy);
                result.markDirty();
            }
            storage.setData(SpatialStorageWorldData.ID, result);
        }
        return result;
    }

    private static SpatialStorageWorldData writableData(WorldServer level) {
        return Objects.requireNonNull(getWorldData(level, true));
    }

    private WorldServer legacyLevel() {
        if (SpatialStorageTransactions.handler(requireServer(), SpatialStorageDimensionIds.getDimensionId()) != null) {
            throw new IllegalStateException("Managed spatial storage requires a committed transaction.");
        }
        return getLevel();
    }

    public boolean isTransactionManaged(WorldServer level) {
        return isTransactionManaged(level.getMinecraftServer());
    }

    public boolean isTransactionManaged(MinecraftServer server) {
        return SpatialStorageTransactions.handler(server, SpatialStorageDimensionIds.getDimensionId()) != null;
    }

    public boolean matchesTransactionPlot(WorldServer level, Plot plot) {
        int dimension = SpatialStorageDimensionIds.getDimensionId();
        var host = SpatialStorageTransactions.handler(level);
        return host != null && host == SpatialStorageTransactions.handler(level.getMinecraftServer(), dimension)
            && plot.equals(describePlot(plot.id(), plot.size(), plot.owner(), plot.fresh()));
    }

    @Nullable
    public SpatialStoragePlot getPlot(int plotId) {
        if (plotId < 1) return null;
        var server = requireServer();
        var host = SpatialStorageTransactions.handler(server, SpatialStorageDimensionIds.getDimensionId());
        if (host != null) {
            var row = host.readPlot(server, plotId);
            return row == null ? null : decodeDirectoryRow(plotId, row);
        }
        return writableData(getLevel()).getPlotById(plotId);
    }

    public SpatialStoragePlot allocatePlot(BlockPos size, int ownerId) {
        SpatialStoragePlot plot = writableData(legacyLevel()).allocatePlot(size, ownerId);
        AELog.info("Allocating storage cell plot %d with size %s for %d", plot.getId(), size, ownerId);
        return plot;
    }

    public void setLastTransition(int plotId, TransitionInfo info) {
        writableData(legacyLevel()).setLastTransition(plotId, info);
    }

    public List<SpatialStoragePlot> getPlots() {
        var server = requireServer();
        var host = SpatialStorageTransactions.handler(server, SpatialStorageDimensionIds.getDimensionId());
        if (host == null) return writableData(getLevel()).getPlots();
        var rows = host.plots(server);
        if (rows == null) throw new IllegalStateException("The managed spatial plot directory returned no snapshot.");
        var result = new ObjectArrayList<SpatialStoragePlot>(rows.size());
        var seen = new IntOpenHashSet(rows.size());
        for (var row : rows) {
            if (row == null) throw new IllegalStateException("The managed spatial plot directory contains an empty row.");
            int id = row.getInteger("id");
            if (!seen.add(id)) throw new IllegalStateException("Duplicate spatial plot in the managed directory: " + id);
            result.add(decodeDirectoryRow(id, row));
        }
        return ObjectLists.unmodifiable(result);
    }

    /**
     * Read the loaded storage world's local MapStorage projection on its owner thread. Recovery can see rows
     * whose deletion has already been committed in the host directory but not yet applied to this projection.
     * This does not consult the host, open a dimension, migrate the table, or mark it dirty.
     */
    public List<SpatialStoragePlot> loadedPlots(WorldServer storage) {
        requireOwner(storage);
        var data = getWorldData(storage, false);
        return data == null ? ObjectLists.emptyList() : data.getPlots();
    }

    /** Read a detached, canonical row from an already prepared storage dimension without migrating or modifying the table. */
    public @Nullable NBTTagCompound readPlot(WorldServer storage, int plotId) {
        requireOwner(storage);
        if (plotId < 1) throw new IllegalArgumentException("Invalid plot ID.");
        var data = getWorldData(storage, false);
        var plot = data == null ? null : data.getPlotById(plotId);
        return plot == null ? null : plot.toTag();
    }

    /** Hint only. The transaction host must allocate uniquely against its own pending, committed and retired IDs. */
    public int suggestPlotId(WorldServer storage) {
        requireOwner(storage);
        var data = getWorldData(storage, false);
        return data == null ? 1 : data.suggestPlotId();
    }

    /** Descriptor for a reserved or existing ID, with the same fixed address used by standalone AE2. */
    public Plot describePlot(int plotId, BlockPos size, int owner, boolean fresh) {
        return describe(new SpatialStoragePlot(plotId, size, owner), fresh);
    }

    /** Build the descriptor for an existing row returned by {@link #readPlot}. */
    public Plot describePlot(int plotId, NBTTagCompound row) {
        return describe(decodeRow(plotId, row), false);
    }

    private static Plot describe(SpatialStoragePlot plot, boolean fresh) {
        return new Plot(SpatialStorageDimensionIds.getDimensionId(), plot.getId(), plot.getOrigin(), plot.getSize(),
            plot.getOwner(), fresh);
    }

    /** Pure construction of the new canonical row to include in the host's durable transaction. */
    public NBTTagCompound withTransition(Plot plot, @Nullable NBTTagCompound expected, TransitionInfo transition,
                                         UUID operationId) {
        if (plot.fresh() != (expected == null)) throw new IllegalArgumentException("Wrong plot expectation.");
        var updated = expected == null ? new SpatialStoragePlot(plot.id(), plot.size(), plot.owner())
            : decodeRow(plot.id(), expected);
        if (!updated.getOrigin().equals(plot.origin()) || !updated.getSize().equals(plot.size())
            || updated.getOwner() != plot.owner()) {
            throw new IllegalArgumentException("Wrong plot descriptor.");
        }
        updated.setTransaction(Objects.requireNonNull(transition, "transition"),
            Objects.requireNonNull(operationId, "operationId"));
        return updated.toTag();
    }

    /** Construct the exact plot row for the already captured operation, including its original timestamp. */
    public NBTTagCompound withTransition(Operation operation, @Nullable NBTTagCompound expected) {
        var intent = operation.intent();
        return withTransition(operation.plot(), expected,
            new TransitionInfo(intent.worldName(), intent.world(), intent.min(), intent.max(),
                Instant.ofEpochMilli(intent.time())), operation.id());
    }

    /** Check the full before-image, including absence, while holding the host's lease. */
    public boolean isExpectedPlot(WorldServer storage, int plotId, @Nullable NBTTagCompound expected) {
        if (expected != null) decodeRow(plotId, expected);
        return Objects.equals(readPlot(storage, plotId), expected);
    }

    /**
     * Publish one already committed row change into AE2's live table or replay it after restart.
     * The host owns the durable record, excludes competing operations, and calls this on the storage owner.
     * Null is absence. A conflict leaves the table unchanged and an already-published after-image succeeds.
     * This method never clears blocks. A reset must be included in the host's transaction.
     */
    public boolean applyCommittedPlot(WorldServer storage, int plotId, @Nullable NBTTagCompound expected,
                                      @Nullable NBTTagCompound updated) {
        if (expected == null && updated == null) throw new IllegalArgumentException("Missing plot change.");
        var previous = expected == null ? null : decodeRow(plotId, expected);
        var next = updated == null ? null : decodeRow(plotId, updated);
        if (next != null && (next.getTransaction() == null || next.getLastTransition() == null
            || previous != null && (next.getOwner() != previous.getOwner() || !next.getSize().equals(previous.getSize())))) {
            throw new IllegalArgumentException("Invalid committed plot row.");
        }
        var current = readPlot(storage, plotId);
        if (Objects.equals(current, updated)) return true;
        if (!Objects.equals(current, expected)) return false;
        writableData(storage).storePlot(plotId, next);
        return true;
    }

    private static SpatialStoragePlot decodeRow(int plotId, NBTTagCompound row) {
        var plot = SpatialStoragePlot.fromTag(row);
        if (plot == null || plot.getId() != plotId || !plot.toTag().equals(row)) {
            throw new IllegalArgumentException("Invalid spatial plot row.");
        }
        return plot;
    }

    private static SpatialStoragePlot decodeDirectoryRow(int plotId, NBTTagCompound row) {
        try {
            return decodeRow(plotId, row);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid plot row in the managed spatial directory: " + plotId, ex);
        }
    }

    public void freePlot(int plotId, boolean resetBlocks) {
        if (plotId == -1) return;
        var server = requireServer();
        int dimension = SpatialStorageDimensionIds.getDimensionId();
        var handler = SpatialStorageTransactions.handler(server, dimension);
        if (handler == null) {
            freeLegacyPlot(getLevel(), plotId, resetBlocks);
            return;
        }
        if (plotId < 1) return;
        var operation = prepareFree(server, handler, plotId, resetBlocks);
        if (operation != null && !handler.submitFree(server, operation)) {
            throw new IllegalStateException("The transaction host rejected the spatial plot operation.");
        }
    }

    /**
     * Submit a managed administrative operation and return its ID when accepted.
     * Reset clears the fixed volume and deletes the row. Otherwise only the row is deleted.
     */
    public @Nullable UUID submitFree(WorldServer storage, int plotId, boolean resetBlocks) {
        requireOwner(storage);
        return submitFree(storage.getMinecraftServer(), plotId, resetBlocks);
    }

    /** Submit from the server owner without requiring an active storage dimension. */
    public @Nullable UUID submitFree(MinecraftServer server, int plotId, boolean resetBlocks) {
        var handler = SpatialStorageTransactions.handler(server, SpatialStorageDimensionIds.getDimensionId());
        if (handler == null || plotId < 1) return null;
        var operation = prepareFree(server, handler, plotId, resetBlocks);
        return operation != null && handler.submitFree(server, operation) ? operation.id() : null;
    }

    private @Nullable Free prepareFree(MinecraftServer server, Handler handler, int plotId, boolean resetBlocks) {
        if (!server.isCallingFromMinecraftThread()) {
            throw new IllegalStateException("Spatial administration requires the server owner thread.");
        }
        var expected = handler.readPlot(server, plotId);
        if (expected == null) return null;
        var plot = decodeDirectoryRow(plotId, expected);
        return new Free(UUID.randomUUID(), describe(plot, false), expected, resetBlocks);
    }

    /** Clean up an allocation that failed in the standalone synchronous transition. */
    public void rollbackLegacyPlot(int plotId) {
        freeLegacyPlot(legacyLevel(), plotId, true);
    }

    private static void freeLegacyPlot(WorldServer level, int plotId, boolean resetBlocks) {
        if (plotId < 1) return;
        var data = writableData(level);
        SpatialStoragePlot plot = data.getPlotById(plotId);
        if (plot == null) {
            return;
        }

        if (resetBlocks) {
            BlockPos from = plot.getOrigin();
            BlockPos to = from.add(plot.getSize()).add(-1, -1, -1);

            AELog.info("Clearing spatial storage plot %s (%s -> %s)", plotId, from, to);

            IBlockState matrixFrame = AEBlocks.MATRIX_FRAME.block().getDefaultState();
            for (BlockPos blockPos : BlockPos.getAllInBoxMutable(from, to)) {
                level.setBlockState(blockPos, matrixFrame, 2);
            }
        }

        data.removePlot(plotId);
    }
}
