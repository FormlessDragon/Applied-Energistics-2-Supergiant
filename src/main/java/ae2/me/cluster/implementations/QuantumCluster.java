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

package ae2.me.cluster.implementations;

import ae2.api.features.Locatables;
import ae2.api.networking.GridHelper;
import ae2.api.networking.IGridConnection;
import ae2.api.networking.IGridNode;
import ae2.api.networking.security.IActionHost;
import ae2.me.GridNode;
import ae2.me.cluster.IAECluster;
import ae2.me.cluster.MBCalculator;
import ae2.me.service.helpers.ConnectionWrapper;
import ae2.tile.qnb.TileQuantumBridge;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import org.jetbrains.annotations.Nullable;

import java.util.Iterator;

public class QuantumCluster implements IAECluster, IActionHost {

    private final BlockPos boundsMin;
    private final BlockPos boundsMax;
    private boolean destroyed;
    private boolean updateStatus = true;
    private TileQuantumBridge[] ring = new TileQuantumBridge[8];
    private ConnectionWrapper connection;
    private long thisSide;
    private TileQuantumBridge center;

    public QuantumCluster(BlockPos min, BlockPos max) {
        this.boundsMin = min;
        this.boundsMax = max;
    }

    @Override
    public BlockPos getBoundsMin() {
        return this.boundsMin;
    }

    @Override
    public BlockPos getBoundsMax() {
        return this.boundsMax;
    }

    @Override
    public void updateStatus(boolean updateGrid) {
        var local = currentNode();
        if (local == null) {
            return;
        }

        var level = local.getLevel();
        var bridges = Locatables.quantumNetworkBridges();
        final long qe = this.center.getQEFrequency();
        if (thisSide != 0 && (!matchesFrequency(qe) || bridges.get(level, thisSide) != this)) {
            unregister();
            disconnect();
            if (currentNode() != local || center.getQEFrequency() != qe || thisSide != 0) return;
        }
        if (qe == 0 || qe == Long.MIN_VALUE) return;
        if (thisSide == 0) {
            if (findBridge(level, -qe) == null) {
                thisSide = -qe;
            } else if (findBridge(level, qe) == null) {
                thisSide = qe;
            } else {
                return;
            }
            bridges.register(level, thisSide, this);
        }

        var peer = findBridge(level, -thisSide);
        if (peer == null || peer == this) {
            disconnect();
            return;
        }
        var remote = peer.center.getGridNode();
        IGridConnection existing = connection == null ? null : connection.getConnection();
        if (existing != null && ((existing.a() == local && existing.b() == remote)
            || (existing.a() == remote && existing.b() == local))) {
            return;
        }

        disconnect();
        peer.disconnect();
        // Disconnecting may split grids and run callbacks. Revalidate before the first merge mutation.
        if (getActionableNode() != local || peer.getActionableNode() != remote || peer.thisSide != -thisSide
            || connection != null || peer.connection != null) return;
        connection = new ConnectionWrapper(GridHelper.createConnection(local, remote));
        peer.connection = connection;
    }

    private boolean matchesFrequency(long frequency) {
        return thisSide != 0 && (thisSide == frequency || thisSide == -frequency);
    }

    @Nullable
    private static QuantumCluster findBridge(WorldServer level, long key) {
        var bridges = Locatables.quantumNetworkBridges();
        if (!(bridges.get(level, key) instanceof QuantumCluster peer)) return null;
        var peerLevel = peer.center == null ? null : peer.center.getWorld();
        if (peerLevel == null || peerLevel.getMinecraftServer() != level.getMinecraftServer()) return null;
        if (peer.thisSide != key || peer.currentNode() == null || !peer.matchesFrequency(peer.center.getQEFrequency())) {
            bridges.unregister(peerLevel, key, peer);
            return null;
        }
        return peer;
    }

    @Nullable
    private GridNode currentNode() {
        if (destroyed || center == null || !(center.getWorld() instanceof WorldServer level)) return null;
        MinecraftServer server = level.getMinecraftServer();
        if (server == null || !server.isCallingFromMinecraftThread() || server.worlds == null
            || center.isInvalid() || center.getCluster() != this) return null;

        // Never call server.getWorld or provideChunk to validate a possibly unloaded remote endpoint.
        for (var loaded : server.worlds) {
            if (loaded != level) continue;
            var pos = center.getPos();
            var chunk = level.getChunkProvider().loadedChunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
            if (chunk == null || chunk.getTileEntityMap().get(pos) != center) return null;
            return center.getGridNode() instanceof GridNode node && node.getLevel() == level
                && node.getOwner() == center && node.isReadyOnCurrentThread() ? node : null;
        }
        return null;
    }

    private void unregister() {
        if (thisSide != 0 && center != null) {
            Locatables.quantumNetworkBridges().unregister(center.getWorld(), thisSide, this);
        }
        thisSide = 0;
    }

    private void disconnect() {
        var wrapper = connection;
        connection = null;
        if (wrapper != null && wrapper.getConnection() != null) {
            var previous = wrapper.getConnection();
            wrapper.setConnection(null);
            previous.destroy();
        }
    }

    @Override
    public void destroy() {
        if (this.destroyed) {
            return;
        }

        this.destroyed = true;

        MBCalculator.setModificationInProgress(this);
        try {
            unregister();
            disconnect();

            if (this.center != null && this.center.getCluster() == this) {
                this.center.updateStatus(null, (byte) -1, this.isUpdateStatus());
            }

            for (TileQuantumBridge bridge : this.ring) {
                if (bridge != null && bridge.getCluster() == this) {
                    bridge.updateStatus(null, (byte) -1, this.isUpdateStatus());
                }
            }

            this.center = null;
            this.ring = new TileQuantumBridge[8];
        } finally {
            MBCalculator.setModificationInProgress(null);
        }
    }

    @Override
    public boolean isDestroyed() {
        return this.destroyed;
    }

    @Override
    public Iterator<TileQuantumBridge> getBlockEntities() {
        final ObjectList<TileQuantumBridge> result = new ObjectArrayList<>(9);
        for (TileQuantumBridge bridge : this.ring) {
            if (bridge != null) {
                result.add(bridge);
            }
        }
        if (this.center != null) {
            result.add(this.center);
        }
        return result.iterator();
    }

    public TileQuantumBridge getCenter() {
        return this.center;
    }

    void setCenter(TileQuantumBridge center) {
        this.center = center;
    }

    @Nullable
    public TileQuantumBridge getLinkedCenter() {
        var local = getActionableNode();
        var peer = local == null ? null : findBridge(local.getLevel(), -thisSide);
        return peer == null ? null : peer.center;
    }

    boolean isUpdateStatus() {
        return this.updateStatus;
    }

    public void setUpdateStatus(boolean updateStatus) {
        this.updateStatus = updateStatus;
    }

    TileQuantumBridge[] getRing() {
        return this.ring;
    }

    @Override
    public String toString() {
        if (this.center == null) {
            return "QuantumCluster{no-center}";
        }

        return "QuantumCluster{" + this.center.getWorld() + "," + this.center.getPos() + "}";
    }

    @Nullable
    @Override
    public IGridNode getActionableNode() {
        var node = currentNode();
        return node != null && matchesFrequency(center.getQEFrequency())
            && Locatables.quantumNetworkBridges().get(node.getLevel(), thisSide) == this ? node : null;
    }
}
