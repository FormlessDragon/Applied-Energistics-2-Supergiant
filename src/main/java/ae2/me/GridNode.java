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

import ae2.api.features.IPlayerRegistry;
import ae2.api.networking.GridFlags;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridConnection;
import ae2.api.networking.IGridConnectionVisitor;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IGridNodeListener;
import ae2.api.networking.IGridNodeService;
import ae2.api.networking.IGridVisitor;
import ae2.api.networking.events.GridPowerIdleChange;
import ae2.api.networking.pathing.ChannelMode;
import ae2.api.parts.IPart;
import ae2.api.stacks.AEItemKey;
import ae2.api.util.AEColor;
import ae2.core.AELog;
import ae2.me.pathfinding.IPathItem;
import ae2.util.IDebugExportable;
import ae2.util.JsonStreamUtil;
import com.google.common.base.Preconditions;
import com.google.common.collect.ClassToInstanceMap;
import com.google.common.collect.MutableClassToInstanceMap;
import com.google.gson.stream.JsonWriter;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import net.minecraft.crash.CrashReportCategory;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public class GridNode implements IGridNode, IPathItem, IDebugExportable {
    private static final Logger LOG = LoggerFactory.getLogger(GridNode.class);
    protected final IGridNodeListener<?> listener;
    protected final Reference2ObjectLinkedOpenHashMap<GridNode, GridConnection> connections =
        new Reference2ObjectLinkedOpenHashMap<>(2);
    private final ObjectList<GridConnection> pathConnections = new ObjectArrayList<>();
    private final WorldServer level;
    /**
     * This is the logical host of the node, which could be any object. In many cases this will be a tile entity or
     * part.
     */

    private final Object owner;
    private final EnumSet<GridFlags> flags;
    /**
     * Will be modified during pathing and should not be exposed outside of that purpose.
     */
    int usedChannels = 0;
    private List<IGridConnection> connectionSnapshot;
    private boolean pathConnectionsDirty = true;
    /**
     * Indicates whether this node will be available for connections or will attempt to make connections.
     */
    private boolean ready;
    // old power draw, used to diff
    private double previousDraw = 0.0;
    // idle power usage per tick in AE
    private double idlePowerUsage = 1.0;
    @Nullable
    private AEItemKey visualRepresentation = null;
    private AEColor gridColor = AEColor.TRANSPARENT;
    private int owningPlayerId = -1;
    private Grid myGrid;
    private Object visitorIterationNumber = null;
    /**
     * Finalized version of {@link #usedChannels} once pathing is done.
     */
    private int lastUsedChannels = 0;
    /**
     * The nearest ancestor of this node which restricts the number of maximum available channels for its subtree. It is
     * {@code null} if the next node is a controller.
     * <p>
     * Used to quickly walk the path to the controller when checking channel assignability, based on the observation
     * that the max channel count increases as we get to the controller, and that we only need to check the highest node
     * of each max channel count.
     * <p>
     * For example, on the following path:
     * {@code controller - dense cable 1 - dense cable 2 - dense cable 3 - cable 1 - cable 2 - cable 3 - device}, we
     * need to check that {@code dense cable 1} can accept the additional channel. If this is true then dense cables
     * {@code 2} and {@code 3} can always accept it. Same for regular cables, so it is enough to check that
     * {@code dense cable 1} and {@code cable 1} can accept it, massively speeding up the assignment for large trees.
     */
    @Nullable
    private GridNode highestSimilarAncestor = null;
    private boolean controllerRouteRoot;
    private int subtreeMaxChannels;
    private boolean subtreeAllowsCompressedChannels;
    private ClassToInstanceMap<IGridNodeService> services;

    /**
     * Loaded from NBT and used when the node joins the grid.
     */
    @Nullable
    private NBTTagCompound savedData;

    public <T> GridNode(WorldServer level,
                        T owner,
                        IGridNodeListener<T> listener,
                        Set<GridFlags> flags) {
        this.level = level;
        this.owner = owner;
        this.listener = listener;
        this.flags = EnumSet.noneOf(GridFlags.class);
        this.flags.addAll(flags);
        this.services = null;
    }

    Grid getMyGrid() {
        return this.myGrid;
    }

    // The unchecked cast is safe because the constructor is correctly typed and ties logicalHost and listener together
    @SuppressWarnings("unchecked")
    public <T> void callListener(ListenerCallback<T> callback) {
        var typedOwner = (T) this.owner;
        var typedListener = (IGridNodeListener<T>) listener;
        callback.call(typedListener, typedOwner, this);
    }

    /**
     * Notifies the grid node's listener about a potential change in the grid node's status.
     */
    public void notifyStatusChange(IGridNodeListener.State reason) {
        var notifiedGrid = this.myGrid;
        if (notifiedGrid != null) {
            notifiedGrid.onNodeStateChanged(this);
        }
        callListener((nodeListener, nodeOwner, node) -> nodeListener.onStateChanged(nodeOwner, node, reason));
    }

    void addConnection(IGridConnection gridConnection) {
        GridConnection.topologyChanged();
        var other = (GridNode) gridConnection.getOtherSide(this);
        Preconditions.checkState(!connections.containsKey(other), "Nodes are already connected");
        connections.put(other, (GridConnection) gridConnection);
        connectionSnapshot = null;
        invalidatePathConnections();
        if (gridConnection.isInWorld()) {
            GridTopology.afterChange(() -> {
                if (connections.get(other) == gridConnection) {
                    callListener(IGridNodeListener::onInWorldConnectionChanged);
                }
            });
        }
    }

    void removeConnection(IGridConnection gridConnection) {
        detachConnection(gridConnection);
        notifyConnectionRemoved(gridConnection);
    }

    void detachConnection(IGridConnection gridConnection) {
        var other = (GridNode) gridConnection.getOtherSide(this);
        Preconditions.checkState(connections.get(other) == gridConnection, "Connection is not attached to this node");
        connections.remove(other);
        connectionSnapshot = null;
        GridConnection.topologyChanged();
        invalidatePathConnections();
    }

    void notifyConnectionRemoved(IGridConnection gridConnection) {
        if (gridConnection.isInWorld()) {
            callListener(IGridNodeListener::onInWorldConnectionChanged);
        }
    }

    boolean isReady() {
        return this.ready;
    }

    /** Check a remote endpoint without creating a grid for an unready or destroyed node. */
    public boolean isReadyOnCurrentThread() {
        return ready && myGrid != null && myGrid.isOnOwnerThread();
    }

    boolean hasConnection(IGridNode otherSide) {
        return this.connections.containsKey(otherSide);
    }

    void validateGrid() {
        if (!ready) {
            // We're in the process of being destroyed
            return;
        }

        if (!GridSplitDetector.isConnected(this, (GridNode) this.getInternalGrid().getPivot())) {
            var gp = new GridPropagator(Grid.create(this));
            this.beginVisit(gp);
        }
    }

    public Grid getInternalGrid() {
        if (this.myGrid == null) {
            Grid.create(this);
            // Note that the node can be moved immediately to a new grid when
            // it triggers adjacent connections due to block updates emitted while it joins the grid.
            // That means the return Value of Grid.create is not necessarily the new grid,
            // but myGrid will already have been updated by the Grid calling setGrid on this node.
            return Objects.requireNonNull(this.myGrid);
        }

        return this.myGrid;
    }

    @Override
    public void beginVisit(IGridVisitor g) {
        final Object tracker = new Object();
        Deque<GridNode> currentRun = new ArrayDeque<>();
        Deque<GridNode> nextRun = new ArrayDeque<>();
        currentRun.add(this);

        this.visitorIterationNumber = tracker;

        if (g instanceof IGridConnectionVisitor gcv) {
            final Deque<IGridConnection> nextConn = new ArrayDeque<>();

            while (!currentRun.isEmpty()) {
                while (!nextConn.isEmpty()) {
                    gcv.visitConnection(nextConn.poll());
                }

                while (!currentRun.isEmpty()) {
                    currentRun.poll().visitorConnection(tracker, g, nextRun, nextConn);
                }

                var swap = currentRun;
                currentRun = nextRun;
                nextRun = swap;
            }

            // A connection that closes a cycle can be discovered from the final node level without adding another
            // node. It still belongs to the visited graph and must be reported.
            while (!nextConn.isEmpty()) {
                gcv.visitConnection(nextConn.poll());
            }
        } else {
            while (!currentRun.isEmpty()) {
                while (!currentRun.isEmpty()) {
                    currentRun.poll().visitorNode(tracker, g, nextRun);
                }

                var swap = currentRun;
                currentRun = nextRun;
                nextRun = swap;
            }
        }
    }

    protected final void updateState() {
        if (ready) {
            this.findInWorldConnections();
            this.getInternalGrid();
        }
    }

    @Override
    public IGrid grid() {
        if (this.myGrid == null) {
            throw new IllegalStateException("A node is being used after it has been destroyed.");
        }
        return this.myGrid;
    }

    void setGrid(Grid grid) {
        if (this.myGrid == grid) {
            return;
        }
        GridTopology.change(() -> moveToGrid(grid));
    }

    private void moveToGrid(Grid grid) {
        GridConnection.topologyChanged();

        // Save any data from the old grid to move it over to the new grid
        if (this.myGrid != null) {
            this.savedData = new NBTTagCompound();
            this.myGrid.saveNodeData(this, savedData);
            this.myGrid.remove(this);
        }

        boolean wasPowered = isPowered();
        this.myGrid = grid;
        this.myGrid.add(this, savedData);

        GridTopology.afterChange(() -> {
            if (myGrid != grid) return;
            callListener(IGridNodeListener::onGridChanged);
            if (myGrid == grid && wasPowered != isPowered()) {
                notifyStatusChange(IGridNodeListener.State.POWER);
            }
        });
    }

    public void destroy() {
        GridTopology.change(this::destroyNode);
    }

    private void destroyNode() {
        // Allows connection destroy logic to know that this node is
        // no longer available.
        this.ready = false;
        GridConnection.topologyChanged();
        if (this.connections.size() == 1) {
            var connection = this.connections.get(this.connections.firstKey());
            if (myGrid != null) {
                myGrid.setPivot(connection.getOtherSide(this));
            }
            // A leaf cannot split the surviving network. The single-edge search stops at this pivot.
            connection.destroy();
        } else if (!this.connections.isEmpty()) {
            boolean movedPivot = false;
            var detached = new ObjectArrayList<>(this.connections.values());
            // Keep the controller side's grid identity when choosing a replacement pivot.
            for (int i = 0; i < detached.size(); i++) {
                var connection = detached.get(i);
                if (!movedPivot && connection.a() != this && myGrid != null) {
                    myGrid.setPivot(connection.a());
                    movedPivot = true;
                }
            }
            if (!movedPivot && myGrid != null && myGrid.getPivot() == this) {
                myGrid.setPivot(detached.getFirst().getOtherSide(this));
            }
            GridConnection.destroyConnections(detached);
        }

        AELog.grid("Destroyed node %s in grid %s", this, this.myGrid);
        if (this.myGrid != null) {
            this.myGrid.remove(this);
            this.myGrid = null;
        }
    }

    void markReady() {
        Preconditions.checkState(!ready);
        ready = true;
        updateState();
    }

    @Override
    public EnumSet<EnumFacing> getConnectedSides() {
        var result = EnumSet.noneOf(EnumFacing.class);
        for (var connection : this.connections.values()) {
            if (connection.isInWorld()) {
                result.add(connection.getDirection(this));
            }
        }
        return result;
    }

    @Override
    public Map<EnumFacing, IGridConnection> getInWorldConnections() {
        var result = new EnumMap<EnumFacing, IGridConnection>(EnumFacing.class);
        for (var connection : this.connections.values()) {
            var direction = connection.getDirection(this);
            if (direction != null) {
                result.put(direction, connection);
            }
        }
        return result;
    }

    @Override
    public List<IGridConnection> getConnections() {
        if (connectionSnapshot == null) {
            connectionSnapshot = List.copyOf(this.connections.values());
        }
        return connectionSnapshot;
    }

    public boolean hasNoConnections() {
        return this.connections.isEmpty();
    }

    @Override
    public boolean hasGridBooted() {
        if (myGrid == null) {
            return false;
        }
        return !myGrid.getPathingService().isNetworkBooting();
    }

    @Override
    public boolean isPowered() {
        if (myGrid == null) {
            return false;
        }
        return myGrid.getEnergyService().isNetworkPowered();
    }

    public void loadFromNBT(String name, NBTTagCompound nodeDataContainer) {
        this.owningPlayerId = -1;

        var oldNodeData = this.savedData;
        if (nodeDataContainer.hasKey(name, 10)) {
            var newNodeData = nodeDataContainer.getCompoundTag(name);
            this.savedData = newNodeData;
            if (newNodeData.hasKey("p", 3)) {
                this.owningPlayerId = newNodeData.getInteger("p");
            }
        } else {
            this.savedData = null;
        }

        // When we're already part of the grid, we kinda need to leave and rejoin if the data changed...
        if (ready && this.myGrid != null && !areTagsEqualIgnoringPlayerId(this.savedData, oldNodeData)) {
            AELog.debug("Resetting grid node %s to reload NBT", this);
            this.destroy();
            markReady();
        }
    }

    private boolean areTagsEqualIgnoringPlayerId(NBTTagCompound newData, NBTTagCompound oldData) {
        Set<String> newKeys = newData != null ? newData.getKeySet() : Set.of();
        Set<String> oldKeys = oldData != null ? oldData.getKeySet() : Set.of();
        for (var newKey : newKeys) {
            if ("p".equals(newKey)) {
                continue; // Ignore player ID
            }
            NBTBase newTag = newData.getTag(newKey);
            NBTBase oldTag = oldData != null ? oldData.getTag(newKey) : null;
            if (!Objects.equals(newTag, oldTag)) {
                return false;
            }
        }
        // Check for missing keys
        for (var oldKey : oldKeys) {
            if (!"p".equals(oldKey) && !newKeys.contains(oldKey)) {
                return false;
            }
        }
        return true;
    }

    public void saveToNBT(String name, NBTTagCompound nodeData) {
        if (this.myGrid != null) {

            var node = new NBTTagCompound();
            node.setInteger("p", this.owningPlayerId);
            this.myGrid.saveNodeData(this, node);

            nodeData.setTag(name, node);
        } else {
            nodeData.removeTag(name);
        }
    }

    @Override
    public boolean meetsChannelRequirements() {
        return !flags.contains(GridFlags.REQUIRE_CHANNEL) || this.getUsedChannels() > 0;
    }

    @Override
    public boolean hasFlag(GridFlags flag) {
        return flags.contains(flag);
    }

    @Override
    public double getIdlePowerUsage() {
        return idlePowerUsage;
    }

    /**
     * @param usagePerTick The power in AE/t that will be drained by this node.
     */
    public void setIdlePowerUsage(double usagePerTick) {
        this.idlePowerUsage = usagePerTick;
        if (myGrid != null && ready) {
            myGrid.postEvent(new GridPowerIdleChange(this));
        }
    }

    @Nullable
    @Override
    public AEItemKey getVisualRepresentation() {
        return visualRepresentation;
    }

    /**
     * Sets an itemstack that will only be used to represent this grid node in user interfaces. Can be set to
     * <code>null</code> to hide the node from UIs.
     */
    public void setVisualRepresentation(@Nullable AEItemKey visualRepresentation) {
        this.visualRepresentation = visualRepresentation;
    }

    @Override
    public AEColor getGridColor() {
        return gridColor;
    }

    /**
     * Colors can be used to prevent adjacent grid nodes from connecting. {@link AEColor#TRANSPARENT} indicates that the
     * node will connect to nodes of any color.
     */
    public void setGridColor(AEColor color) {
        this.gridColor = Objects.requireNonNull(color);
        this.updateState();
    }

    @Override
    public int getOwningPlayerId() {
        return this.owningPlayerId;
    }

    /**
     * tell the node who was responsible for placing it, failure to do this may result in in-compatibility with the
     * security system. Called instead of loadFromNBT when initially placed, once set never required again, the Value is
     * saved with the Node NBT.
     *
     * @param ownerPlayerId ME player id of the owner. See {@link IPlayerRegistry}.
     */
    public void setOwningPlayerId(int ownerPlayerId) {
        if (ownerPlayerId >= 0 && this.owningPlayerId != ownerPlayerId) {
            this.owningPlayerId = ownerPlayerId;
            if (ready) {
                callListener(IGridNodeListener::onOwnerChanged);
            }
        }
    }

    @Override
    public UUID getOwningPlayerProfileId() {
        if (owningPlayerId == -1) {
            return null;
        }
        IPlayerRegistry mapping = IPlayerRegistry.getMapping(level);
        return mapping != null ? mapping.getProfileId(owningPlayerId) : null;
    }

    protected void findInWorldConnections() {
    }

    private void visitorConnection(Object tracker, IGridVisitor g, Deque<GridNode> nextRun,
                                   Deque<IGridConnection> nextConnections) {
        if (g.visitNode(this)) {
            for (var gc : this.connections.values()) {
                final GridNode gn = gc.getOtherSide(this);

                if (gc.getVisitorIterationNumber() != tracker) {
                    gc.setVisitorIterationNumber(tracker);
                    nextConnections.add(gc);
                }

                if (tracker == gn.visitorIterationNumber) {
                    continue;
                }

                gn.visitorIterationNumber = tracker;

                nextRun.add(gn);
            }
        }
    }

    private void visitorNode(Object tracker, IGridVisitor g, Deque<GridNode> nextRun) {
        if (g.visitNode(this)) {
            for (var gc : this.connections.values()) {
                var gn = gc.getOtherSide(this);

                if (tracker == gn.visitorIterationNumber) {
                    continue;
                }

                gn.visitorIterationNumber = tracker;

                nextRun.add(gn);
            }
        }
    }

    @Override
    public void setAdHocChannels(int channels) {
        this.usedChannels = channels;
    }

    @Override
    public IPathItem getControllerRoute() {
        if (this.connections.isEmpty()) {
            throw new IllegalStateException(
                "Node %s has no connections, cannot have a controller route!".formatted(this));
        }

        return this.connections.get(this.connections.firstKey());
    }

    @Override
    public void setControllerRoute(IPathItem fast) {
        this.usedChannels = 0;

        var nodeParent = (GridNode) fast.getControllerRoute();
        if (nodeParent.controllerRouteRoot) {
            this.highestSimilarAncestor = null;
            this.subtreeMaxChannels = getMaxChannels();
            this.subtreeAllowsCompressedChannels = !hasFlag(GridFlags.CANNOT_CARRY_COMPRESSED);
        } else {
            if (nodeParent.highestSimilarAncestor == null) {
                // Parent is connected to a controller, it is the bottleneck.
                this.highestSimilarAncestor = nodeParent;
            } else if (nodeParent.subtreeMaxChannels == nodeParent.highestSimilarAncestor.subtreeMaxChannels) {
                // Parent is not restricting the number of channels, go as high as possible.
                this.highestSimilarAncestor = nodeParent.highestSimilarAncestor;
            } else {
                // Parent is restricting the number of channels, link to it directly.
                this.highestSimilarAncestor = nodeParent;
            }
            this.subtreeMaxChannels = Math.min(nodeParent.subtreeMaxChannels, getMaxChannels());
            this.subtreeAllowsCompressedChannels = nodeParent.subtreeAllowsCompressedChannels
                && !hasFlag(GridFlags.CANNOT_CARRY_COMPRESSED);
        }

        GridConnection connection = (GridConnection) fast;

        var other = connection.getOtherSide(this);
        Preconditions.checkState(this.connections.get(other) == connection, "Controller route is not attached");
        if (this.connections.firstKey() != other) {
            this.connections.getAndMoveToFirst(other);
            invalidatePathConnections();
        }
    }

    public @Nullable GridNode getHighestSimilarAncestor() {
        return highestSimilarAncestor;
    }

    public void prepareControllerRouteRoot() {
        this.usedChannels = 0;
        this.highestSimilarAncestor = null;
        this.controllerRouteRoot = true;
    }

    public boolean getSubtreeAllowsCompressedChannels() {
        return subtreeAllowsCompressedChannels;
    }

    @Override
    public int getUsedChannels() {
        return this.lastUsedChannels;
    }

    @Override
    public int getMaxChannels() {
        if (flags.contains(GridFlags.CANNOT_CARRY)) {
            return 0;
        }

        var channelMode = myGrid.getPathingService().channelMode();
        if (channelMode == ChannelMode.INFINITE) {
            return Integer.MAX_VALUE;
        }

        if (!flags.contains(GridFlags.DENSE_CAPACITY)) {
            return 8 * channelMode.getCableCapacityFactor();
        } else {
            return 32 * channelMode.getCableCapacityFactor();
        }
    }

    @Override
    public int getPossibleOptionCount() {
        if (this.pathConnectionsDirty) {
            this.pathConnections.addAll(this.connections.values());
            this.pathConnectionsDirty = false;
        }
        return this.connections.size();
    }

    @Override
    public IPathItem getPossibleOption(int index) {
        getPossibleOptionCount();
        return this.pathConnections.get(index);
    }

    private void invalidatePathConnections() {
        if (!this.pathConnectionsDirty) {
            this.pathConnections.clear();
            this.pathConnectionsDirty = true;
        }
    }

    public int propagateChannelsUpwards(boolean consumesChannel) {
        // Child connections have already added their contribution during the reverse BFS pass.
        if (consumesChannel) {
            this.usedChannels++;
        }

        if (this.usedChannels > getMaxChannels()) {
            LOG.error(
                "Internal channel assignment error. Grid node {} has {} channels passing through it but it only supports up to {}. Please open an issue on the AE2 repository.",
                this, this.usedChannels, getMaxChannels());
        }

        return this.usedChannels;
    }

    public void incrementChannelCount(int usedChannels) {
        this.usedChannels += usedChannels;
    }

    @Override
    public boolean finalizeChannels() {
        this.highestSimilarAncestor = null;
        this.controllerRouteRoot = false;

        if (hasFlag(GridFlags.CANNOT_CARRY)) {
            return false;
        }

        if (this.lastUsedChannels != this.usedChannels) {
            this.lastUsedChannels = this.usedChannels;

            if (this.myGrid != null) {
                this.myGrid.markMachineStateChanged();
            }
            return true;
        }
        return false;
    }

    public boolean isAttachedToGrid(IGrid grid) {
        return this.myGrid == grid;
    }

    boolean markVisited(Object marker) {
        if (visitorIterationNumber == marker) {
            return false;
        }
        visitorIterationNumber = marker;
        return true;
    }

    public double getPreviousDraw() {
        return this.previousDraw;
    }

    public void setPreviousDraw(double previousDraw) {
        this.previousDraw = previousDraw;
    }

    @Nullable
    @Override
    public <T extends IGridNodeService> T getService(Class<T> serviceClass) {
        return services != null ? services.getInstance(serviceClass) : null;
    }

    public <T extends IGridNodeService> void addService(Class<T> serviceClass, T service) {
        if (services == null) {
            services = MutableClassToInstanceMap.create();
        }
        services.putInstance(serviceClass, service);
    }

    @Override
    public Object getOwner() {
        return owner;
    }

    @Override
    public WorldServer getLevel() {
        return level;
    }

    @Override
    public String toString() {
        if (getOwner() instanceof TileEntity blockEntity) {
            var beType = blockEntity.getBlockType().getRegistryName();
            return "node@" + Integer.toHexString(hashCode()) + " hosted by " + beType;
        } else {
            return "node@" + Integer.toHexString(hashCode()) + " hosted by " + getOwner().getClass().getName();
        }
    }

    @Override
    public void fillCrashReportCategory(CrashReportCategory category) {
        category.addCrashSection("Node", toString());
        if (getOwner() instanceof IPart part) {
            part.addEntityCrashInfo(category);
        } else if (getOwner() instanceof TileEntity blockEntity) {
            blockEntity.addInfoToCrashReport(category);
            World level = blockEntity.getWorld();
            if (level != null) {
                category.addCrashSection("Level", level.provider.getDimension());
            }
        }
    }

    @Override
    public final void debugExport(JsonWriter writer, Reference2IntMap<Object> machineIds,
                                  Reference2IntMap<IGridNode> nodeIds) throws IOException {
        writer.beginObject();
        exportProperties(writer, machineIds, nodeIds);
        writer.endObject();
    }

    protected void exportProperties(JsonWriter writer, Reference2IntMap<Object> machineIds,
                                    Reference2IntMap<IGridNode> nodeIds)
        throws IOException {
        var id = nodeIds.getInt(this);
        var machineId = machineIds.getInt(owner);
        JsonStreamUtil.writeProperties(Map.of(
            "id", id, "owner", machineId), writer);

        writer.name("level");
        writer.value(Integer.toString(level.provider.getDimension()));
    }

    @FunctionalInterface
    public interface ListenerCallback<T> {
        void call(IGridNodeListener<T> listener, T owner, IGridNode node);
    }
}
