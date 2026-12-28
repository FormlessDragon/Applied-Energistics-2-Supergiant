/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2015, AlgorithmX2, All rights reserved.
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

package ae2.me;

import ae2.api.networking.GridServicesInternal;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IGridNodeListener;
import ae2.api.networking.IGridService;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.networking.energy.IEnergyService;
import ae2.api.networking.events.GridEvent;
import ae2.api.networking.pathing.IPathingService;
import ae2.api.networking.spatial.ISpatialService;
import ae2.api.networking.storage.IStorageService;
import ae2.api.networking.ticking.ITickManager;
import ae2.core.AELog;
import ae2.hooks.ticking.TickHandler;
import ae2.me.helpers.GridServiceContainer;
import ae2.me.service.ActivePatternProviderDirectory;
import ae2.me.service.P2PService;
import ae2.me.service.SpatialPylonService;
import ae2.parts.AEBasePart;
import ae2.tile.spatial.TileSpatialPylon;
import ae2.util.IDebugExportable;
import ae2.util.JsonStreamUtil;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.SetMultimap;
import com.google.gson.stream.JsonWriter;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.crash.CrashReportCategory;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class Grid implements IGrid {
    /**
     * We use this to copy the list of grid nodes we'll notify. Avoids a potential ConcurrentModificationException.
     */
    private static final ObjectArrayList<IGridNode> ITERATION_BUFFER = new ObjectArrayList<>();
    private static int nextSerial = 0;

    private final SetMultimap<Class<?>, IGridNode> machines = MultimapBuilder.hashKeys().hashSetValues().build();
    private Reference2ObjectOpenHashMap<Class<?>, List<?>> machineSnapshots;
    private final GridServiceContainer services;
    // Services, including the crafting pattern registry, are constructed synchronously on this thread.
    private final Thread ownerThread = Thread.currentThread();
    private final int serialNumber = nextSerial++; // useful to keep track of grids in toString() for debugging purposes
    // Becomes null after the last node has left the grid.
    @Nullable
    private GridNode pivot;
    private int priority; // how import is this network?
    private long activeMachineSetRevision;

    private Grid(GridNode center) {
        this.pivot = Objects.requireNonNull(center);
        this.services = GridServicesInternal.createServices(this);
    }

    /**
     * Creates a new grid, sends the necessary events, and registers it to the tickhandler or other objects.
     *
     * @param center the pivot point of the new grid
     */
    public static Grid create(GridNode center) {
        Grid grid = new Grid(center);

        TickHandler.instance().addNetwork(grid);
        center.setGrid(grid);

        AELog.grid("Created grid %s with center %s", grid, center);

        return grid;
    }

    private static String getServiceExportKey(Class<?> service) {
        if (service == IEnergyService.class) {
            return "energyService";
        } else if (service == ISpatialService.class) {
            return "spatialService";
        } else if (service == IPathingService.class) {
            return "pathingService";
        } else if (service == IStorageService.class) {
            return "storageService";
        } else if (service == ITickManager.class) {
            return "tickManager";
        } else if (service == P2PService.class) {
            return "p2pService";
        } else if (service == ICraftingService.class) {
            return "craftingService";
        } else {
            return service.getName();
        }
    }

    int getPriority() {
        return this.priority;
    }

    boolean isOnOwnerThread() {
        return ownerThread == Thread.currentThread();
    }

    @Override
    public int size() {
        return this.machines.size();
    }

    @Override
    public long getActiveMachineSetRevision() {
        return this.activeMachineSetRevision;
    }

    void remove(GridNode gridNode) {
        for (var c : services.services().values()) {
            c.removeNode(gridNode);
        }

        var machineClass = gridNode.getOwner().getClass();
        this.machines.remove(machineClass, gridNode);
        invalidateMachineSnapshots(machineClass);
        this.activeMachineSetRevision++;

        if (this.pivot == gridNode) {
            var nodesIt = machines.values().iterator();
            if (nodesIt.hasNext()) {
                this.pivot = (GridNode) nodesIt.next();
            } else {
                this.pivot = null;
                TickHandler.instance().removeNetwork(this);

                AELog.grid("Removed grid %s", this);
            }
        }
    }

    void add(GridNode gridNode, @Nullable NBTTagCompound savedData) {
        // track node.
        var machineClass = gridNode.getOwner().getClass();
        this.machines.put(machineClass, gridNode);
        invalidateMachineSnapshots(machineClass);
        this.activeMachineSetRevision++;

        for (var service : services.services().values()) {
            service.addNode(gridNode, savedData);
        }
    }

    void saveNodeData(GridNode gridNode, NBTTagCompound savedData) {
        for (var service : services.services().values()) {
            service.saveNodeData(gridNode, savedData);
        }
    }

    @SuppressWarnings("unchecked")
    @Override
    public <C extends IGridService> C getService(Class<C> iface) {
        var service = this.services.services().get(iface);
        if (service == null) {
            throw new IllegalArgumentException("Service " + iface + " is not registered");
        }
        return (C) service;
    }

    @Override
    public <T extends GridEvent> T postEvent(T ev) {
        GridEventBus.postEvent(this, ev);
        return ev;
    }

    @Override
    public Iterable<Class<?>> getMachineClasses() {
        return this.machines.keySet();
    }

    @Override
    public Iterable<IGridNode> getMachineNodes(Class<?> machineClass) {
        return this.machines.get(machineClass);
    }

    @Override
    public <T> Set<T> getMachines(Class<T> machineClass) {
        Set<IGridNode> nodes = this.machines.get(machineClass);
        var resultBuilder = ImmutableSet.<T>builder();
        for (IGridNode node : nodes) {
            var logicalHost = node.getOwner();
            if (machineClass.isInstance(logicalHost)) {
                resultBuilder.add(machineClass.cast(logicalHost));
            }
        }
        return resultBuilder.build();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> List<T> getMachinesAssignableTo(Class<T> type) {
        if (machineSnapshots == null) {
            machineSnapshots = new Reference2ObjectOpenHashMap<>(2);
        }
        var snapshot = machineSnapshots.get(type);
        if (snapshot == null) {
            snapshot = IGrid.super.getMachinesAssignableTo(type);
            machineSnapshots.put(type, snapshot);
        }
        return (List<T>) snapshot;
    }

    private void invalidateMachineSnapshots(Class<?> machineClass) {
        if (machineSnapshots == null || machineSnapshots.isEmpty()) {
            return;
        }
        var iterator = Reference2ObjectMaps.fastIterator(machineSnapshots);
        while (iterator.hasNext()) {
            if (iterator.next().getKey().isAssignableFrom(machineClass)) {
                iterator.remove();
            }
        }
    }

    @Override
    public <T> Set<T> getActiveMachines(Class<T> machineClass) {
        Set<IGridNode> nodes = this.machines.get(machineClass);
        var resultBuilder = ImmutableSet.<T>builder();
        for (IGridNode node : nodes) {
            var logicalHost = node.getOwner();
            if (machineClass.isInstance(logicalHost) && node.isActive()) {
                resultBuilder.add(machineClass.cast(logicalHost));
            }
        }
        return resultBuilder.build();
    }

    @Override
    public Collection<IGridNode> getNodes() {
        return this.machines.values();
    }

    @Override
    public boolean isEmpty() {
        return this.pivot == null;
    }

    @Override
    public IGridNode getPivot() {
        return this.pivot;
    }

    void setPivot(@Nullable GridNode pivot) {
        this.pivot = pivot;
    }

    public void onServerStartTick() {
        if (this.pivot == null) {
            return;
        }

        for (var gc : this.services.serverStartTickServices()) {
            gc.onServerStartTick();
        }
    }

    public void onWorldStartTick(World world) {
        if (this.pivot == null) {
            return;
        }

        for (var gc : this.services.levelStartTickServices()) {
            gc.onLevelStartTick(world);
        }
    }

    public void onWorldEndTick(World world) {
        if (this.pivot == null) {
            return;
        }

        for (var gc : this.services.levelEndTickServices()) {
            gc.onLevelEndTick(world);
        }
    }

    public void onServerEndTick() {
        if (this.pivot == null) {
            return;
        }

        for (var gc : this.services.serverEndTickServices()) {
            gc.onServerEndTick();
        }
    }

    public void setImportantFlag(int i, boolean publicHasPower) {
        final int flag = 1 << i;
        this.priority = this.priority & ~flag | (publicHasPower ? flag : 0);
    }

    public void notifyAllNodes(IGridNodeListener.State state) {
        if (!ITERATION_BUFFER.isEmpty()) {
            throw new IllegalStateException("Recursively trying to notify all nodes is not allowed");
        }

        // Power and grid-boot notifications can change the result of IGridNode.isActive().
        markMachineStateChanged();

        try {
            // We're copying the nodes to a temporary buffer here because changing the power state of a node
            // may actually cause adjacent nodes to suddenly boot (i.e. QNBs) and modify the grid while
            // we're iterating over it.
            ITERATION_BUFFER.ensureCapacity(this.machines.size());
            ITERATION_BUFFER.addAll(getNodes());

            Object[] nodes = ITERATION_BUFFER.elements();
            for (int i = 0, size = ITERATION_BUFFER.size(); i < size; i++) {
                var node = (GridNode) nodes[i];
                if (node.isAttachedToGrid(this)) {
                    node.notifyStatusChange(state);
                }
            }
        } finally {
            ITERATION_BUFFER.clear();
        }
    }

    void markMachineStateChanged() {
        this.activeMachineSetRevision++;
    }

    void onNodeStateChanged(GridNode node) {
        if (node.getMyGrid() != this) {
            return;
        }
        if (node.getOwner() instanceof TileSpatialPylon
            && this.services.services().get(ISpatialService.class) instanceof SpatialPylonService pylons) {
            pylons.onNodeStateChanged(node);
        }
        var service = this.services.services().get(ActivePatternProviderDirectory.class);
        if (service instanceof ActivePatternProviderDirectory directory) {
            directory.onNodeStateChanged(node);
        }
    }

    public void fillCrashReportCategory(CrashReportCategory category) {
        category.addCrashSection("Nodes", this.machines.size());
        category.addCrashSection("Serial number", this.serialNumber);
        if (AELog.isGridLogEnabled()) {
            StringBuilder nodes = new StringBuilder();
            boolean first = true;
            for (var node : this.machines.values()) {
                if (!first) {
                    nodes.append(';');
                }
                nodes.append(node);
                first = false;
            }
            category.addCrashSection("All GridNodes", nodes.toString());
        }
        if (this.pivot != null) {
            this.pivot.fillCrashReportCategory(category);
        }
    }

    @Override
    public String toString() {
        return "Grid #" + serialNumber;
    }

    @Override
    public void export(JsonWriter jsonWriter) throws IOException {
        jsonWriter.beginObject();
        JsonStreamUtil.writeProperties(Map.of(
            "id", serialNumber,
            "disposed", pivot == null), jsonWriter);

        var machineIdMap = new Reference2IntOpenHashMap<>(machines.size());
        for (var node : machines.values()) {
            machineIdMap.put(node.getOwner(), machineIdMap.size());
            if (node.getOwner() instanceof AEBasePart part) {
                machineIdMap.put(part.getTileEntity(), machineIdMap.size());
            }
        }

        var nodeIdMap = new Reference2IntOpenHashMap<IGridNode>(machines.size());
        for (var node : machines.values()) {
            nodeIdMap.put(node, nodeIdMap.size());
        }

        jsonWriter.name("machines");
        exportMachines(jsonWriter, machineIdMap, nodeIdMap);

        jsonWriter.name("nodes");
        exportNodes(jsonWriter, machineIdMap, nodeIdMap);

        jsonWriter.name("services");
        jsonWriter.beginObject();
        for (var entry : services.services().entrySet()) {
            jsonWriter.name(getServiceExportKey(entry.getKey()));
            jsonWriter.beginObject();
            entry.getValue().debugDump(jsonWriter);
            jsonWriter.endObject();
        }
        jsonWriter.endObject();
        jsonWriter.endObject();
    }

    private void exportMachines(JsonWriter jsonWriter,
                                Reference2IntMap<Object> machineIds,
                                Reference2IntMap<IGridNode> nodeIds) throws IOException {
        jsonWriter.beginArray();
        for (var entry : machineIds.reference2IntEntrySet()) {
            jsonWriter.beginObject();
            JsonStreamUtil.writeProperties(Map.of(
                "id", entry.getIntValue()), jsonWriter);
            if (entry.getKey() instanceof IDebugExportable exportable) {
                exportable.debugExport(jsonWriter, machineIds, nodeIds);
            }
            jsonWriter.endObject();
        }
        jsonWriter.endArray();
    }

    private void exportNodes(JsonWriter jsonWriter,
                             Reference2IntMap<Object> machineIds,
                             Reference2IntMap<IGridNode> nodeIds) throws IOException {
        jsonWriter.beginArray();
        for (var entry : nodeIds.reference2IntEntrySet()) {
            var node = entry.getKey();
            ((GridNode) node).debugExport(jsonWriter, machineIds, nodeIds);
        }
        jsonWriter.endArray();
    }

    public int getSerialNumber() {
        return serialNumber;
    }
}
