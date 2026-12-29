package ae2.me;

import ae2.api.features.Locatables;
import ae2.api.networking.GridFlags;
import ae2.hooks.ticking.TickHandler;
import ae2.me.cluster.implementations.QuantumCalculator;
import ae2.me.cluster.implementations.QuantumCluster;
import ae2.tile.qnb.TileQuantumBridge;
import ae2.util.HeightTestWorld;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraftforge.event.world.WorldEvent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.concurrent.FutureTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuantumBridgeTest {
    private static final long FREQUENCY = 179817248046106L;
    private static final BlockPos CENTER = new BlockPos(292, 85, 302);
    private static AutoCloseable bootstrap;
    private final ObjectArrayList<GridNode> nodes = new ObjectArrayList<>();
    @TempDir Path directory;

    @BeforeAll
    static void setup() throws Exception {
        bootstrap = HeightTestWorld.bootstrap();
        GridPathingTest.registerGridService();
    }

    @AfterEach
    void tearDown() {
        Locatables.quantumNetworkBridges().clear();
        Object[] all = nodes.elements();
        for (int i = nodes.size() - 1; i >= 0; i--) ((GridNode) all[i]).destroy();
    }

    @AfterAll
    static void close() throws Exception {
        bootstrap.close();
    }

    @Test
    void reopeningSaveCannotMergeWithPreviousServerEvenWithoutUnload() throws Exception {
        var previousSession = new FutureTask<>(() -> {
            var old = world();
            var first = bridge(old, CENTER);
            bridge(old, CENTER.add(16, 0, 0));
            return first;
        });
        Thread.ofPlatform().start(previousSession);
        var previous = previousSession.get();
        var world = world();
        var first = bridge(world, CENTER);
        assertNull(first.getCluster().getLinkedCenter());
        assertTrue(first.node.getConnections().isEmpty());
        var second = bridge(world, CENTER.add(16, 0, 0));
        assertSame(first, second.getCluster().getLinkedCenter());
        assertSame(first.node.grid(), second.node.grid());
        assertNotSame(previous.node.grid(), first.node.grid());
        assertEquals(1, previous.node.getConnections().size());
        assertSame(previous.getCluster(), Locatables.quantumNetworkBridges().get(previous.getWorld(), -FREQUENCY));
        assertSame(first.getCluster(), Locatables.quantumNetworkBridges().get(world, -FREQUENCY));
    }

    @Test
    void earlyFormationWaitsForCenterAndOffThreadLookupCannotEvictIt() throws Exception {
        var world = world();
        var first = bridge(world, CENTER);
        var second = bridge(world, CENTER.add(16, 0, 0), false);
        assertNull(first.getCluster().getLinkedCenter());
        second.node.markReady();
        second.getCluster().updateStatus(true);
        var lookup = new FutureTask<>(() -> {
            first.getCluster().updateStatus(true);
            return first.getCluster().getLinkedCenter();
        });
        Thread.ofPlatform().start(lookup);
        assertNull(lookup.get());
        assertSame(second, first.getCluster().getLinkedCenter());
        assertEquals(1, first.node.getConnections().size());
    }

    @Test
    void sameServerLinksAcrossDimensionsAndDropsOnlyUnloadedWorld() throws Exception {
        var world = world();
        var other = world.createDimension(7, directory);
        world.getMinecraftServer().worlds = new WorldServer[]{world, other};
        var first = bridge(world, CENTER);
        var second = bridge(other, CENTER);
        second.getCluster().updateStatus(true);
        assertSame(second, first.getCluster().getLinkedCenter());
        assertEquals(1, first.node.getConnections().size());

        TickHandler.instance().onUnloadWorld(new WorldEvent.Unload(other));
        assertNull(Locatables.quantumNetworkBridges().get(world, FREQUENCY));
        assertSame(first.getCluster(), Locatables.quantumNetworkBridges().get(world, -FREQUENCY));
        assertNull(first.getCluster().getLinkedCenter());
        var replacement = world.createDimension(7, directory);
        world.getMinecraftServer().worlds = new WorldServer[]{world, replacement};
        var third = bridge(replacement, CENTER);
        second.getCluster().destroy();
        assertSame(third, first.getCluster().getLinkedCenter());
        assertSame(first.node.grid(), third.node.grid());
    }

    @Test
    void staleSameDimensionAndReplacedCenterCannotStealFrequency() throws Exception {
        var old = world();
        var stale = bridge(old, CENTER);
        var current = old.createDimension(0, directory);
        old.getMinecraftServer().worlds = new WorldServer[]{current};
        var first = bridge(current, CENTER);
        assertNull(stale.getCluster().getActionableNode());
        assertNull(first.getCluster().getLinkedCenter());
        var replacement = bridge(current, CENTER);
        first.getCluster().destroy();
        Locatables.quantumNetworkBridges().clear(old);
        var second = bridge(current, CENTER.add(16, 0, 0));
        assertSame(replacement, second.getCluster().getLinkedCenter());
        assertSame(replacement.node.grid(), second.node.grid());
        assertTrue(stale.node.getConnections().isEmpty());
    }

    @Test
    void unloadedChunkIsNeverProvidedByPeerLookup() throws Exception {
        var world = world();
        var first = bridge(world, CENTER);
        var second = bridge(world, CENTER.add(16, 0, 0));
        long key = ChunkPos.asLong(18, 18);
        var loaded = world.getChunkProvider().loadedChunks;
        assertNotNull(loaded.remove(key));
        assertNull(first.getCluster().getActionableNode());
        assertNull(second.getCluster().getLinkedCenter());
        second.getCluster().updateStatus(true);
        assertTrue(second.node.getConnections().isEmpty());
        assertFalse(loaded.containsKey(key));
    }

    @Test
    void rejectsWrongThreadGridAndDestroyedNodeBeforeMovingAnyNodes() throws Exception {
        var world = world();
        var first = bridge(world, CENTER);
        var original = first.node;
        var wrongThread = new FutureTask<>(() -> node(world, first, true));
        Thread.ofPlatform().start(wrongThread);
        first.node = wrongThread.get();
        assertNull(first.getCluster().getActionableNode());
        var second = bridge(world, CENTER.add(16, 0, 0));
        assertNull(first.getCluster().getActionableNode());
        assertTrue(second.node.getConnections().isEmpty());
        assertTrue(first.node.getConnections().isEmpty());
        first.node = original;
        first.getCluster().updateStatus(true);
        assertSame(second.node.grid(), original.grid());
        original.destroy();
        assertNull(first.getCluster().getActionableNode());
        second.getCluster().updateStatus(true);
        assertNull(original.getMyGrid());
        assertTrue(second.node.getConnections().isEmpty());
    }

    @Test
    void frequencyChangesDisconnectAndReconnectWithoutDuplicates() throws Exception {
        var world = world();
        var first = bridge(world, CENTER);
        var second = bridge(world, CENTER.add(16, 0, 0));
        var extra = bridge(world, CENTER.add(32, 0, 0));
        assertNull(extra.getCluster().getLinkedCenter());
        first.frequency = 0;
        first.getCluster().updateStatus(true);
        assertTrue(second.node.getConnections().isEmpty());
        assertNull(first.getCluster().getActionableNode());
        extra.getCluster().updateStatus(true);
        assertSame(extra, second.getCluster().getLinkedCenter());
        assertEquals(1, second.node.getConnections().size());
        Locatables.quantumNetworkBridges().clear();
        assertNull(extra.getCluster().getActionableNode());
        assertNull(second.getCluster().getLinkedCenter());
    }

    private HeightTestWorld world() throws Exception {
        var world = HeightTestWorld.createOwner(directory);
        world.getMinecraftServer().worlds = new WorldServer[]{world};
        return world;
    }

    private GridNode node(HeightTestWorld world, Bridge owner, boolean ready) {
        var node = new GridNode(world, owner, (_, _) -> {}, EnumSet.noneOf(GridFlags.class));
        nodes.add(node);
        if (ready) node.markReady();
        return node;
    }

    private Bridge bridge(HeightTestWorld world, BlockPos center) throws Exception {
        return bridge(world, center, true);
    }

    private Bridge bridge(HeightTestWorld world, BlockPos center, boolean ready) throws Exception {
        var min = center.add(-1, -1, 0);
        var max = center.add(1, 1, 0);
        for (var pos : BlockPos.getAllInBox(min, max)) {
            var tile = HeightTestWorld.allocate(Bridge.class);
            tile.setWorld(world);
            tile.setPos(pos);
            world.tiles.put(pos, tile);
            world.getChunk(pos.getX() >> 4, pos.getZ() >> 4).getTileEntityMap().put(pos, tile);
        }
        var tile = (Bridge) world.tiles.get(center);
        tile.frequency = FREQUENCY;
        tile.node = node(world, tile, ready);
        var cluster = new QuantumCluster(min, max);
        new QuantumCalculator(tile).updateBlockEntities(cluster, world, min, max);
        cluster.updateStatus(true);
        return tile;
    }

    private static final class Bridge extends TileQuantumBridge {
        private GridNode node;
        private long frequency;

        @Override public long getQEFrequency() { return frequency; }
        @Override public GridNode getGridNode() { return node; }
        @Override public void updateStatus(QuantumCluster cluster, byte flags, boolean affectWorld) {
            super.updateStatus(cluster, flags, false);
        }
    }
}
