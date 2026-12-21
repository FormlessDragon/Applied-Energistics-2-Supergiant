package ae2.worldgen.meteorite;

import ae2.util.HeightTestWorld;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoriteTerrainScanTest {
    private static AutoCloseable environment;

    @BeforeAll
    static void setup() throws Exception {
        environment = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void cleanup() throws Exception {
        environment.close();
    }

    @Test
    void dryRimVisitsExactlyTheOriginalColumnsInOrder() throws Exception {
        var world = TerrainWorld.create(63);
        for (float radius : new float[]{2.0f, 4.375f, Math.nextDown(8.0f)}) {
            for (int y = 20; y <= 71; y++) {
                var center = new BlockPos(-17, y, 15);
                var expected = new ArrayList<BlockPos>();
                for (int x = center.getX() - 32; x <= center.getX() + 32; x++) {
                    for (int z = center.getZ() - 32; z <= center.getZ() + 32; z++) {
                        double dx = x - center.getX();
                        double dz = z - center.getZ();
                        double h = y - radius + 1;
                        double distance = dx * dx + dz * dz;
                        if (62 > h + distance * 0.0175 && 62 < h + distance * 0.02) {
                            expected.add(new BlockPos(x, 63, z));
                        }
                    }
                }
                world.reads.clear();
                assertFalse(MeteoriteStructure.locateWaterAroundTheCrater(world, center, radius));
                assertEquals(expected, world.reads);
            }
        }
    }

    @Test
    void deepWaterStopsAtTheFirstCandidateButEmptyAndHighSectionsDoNotCount() throws Exception {
        var world = TerrainWorld.create(-32);
        var center = new BlockPos(-17, 59, 15);
        assertTrue(MeteoriteStructure.locateWaterAroundTheCrater(world, center, 4));
        assertEquals(1, world.reads.size());
        assertEquals(63, world.reads.getFirst().getY());
        world.reads.clear();
        world.chunks.clear();
        world.bottom = null;
        assertFalse(MeteoriteStructure.locateWaterAroundTheCrater(world, center, 4));
        world.chunks.clear();
        world.bottom = section(64);
        assertFalse(MeteoriteStructure.locateWaterAroundTheCrater(world, center, 4));
        assertTrue(world.reads.isEmpty());
    }

    @Test
    void oceanCenterUsesFullDepthAndScansSectionsOncePerContiguousChunkRun() throws Exception {
        var world = TerrainWorld.create(-32);
        assertEquals(-35, MeteoriteStructure.getMeteoriteCenterY(world, -16, -16, 2, 3, Biomes.OCEAN));
        assertEquals(9 * 9 * (63 - (-32) + 1), world.reads.size());
        assertEquals(9 * 2 + 1, world.chunkRequests);
    }

    @Test
    void returningToAChunkSeesSectionsAddedByNeighborPopulation() throws Exception {
        var world = TerrainWorld.create(-32);
        world.bottom = null;
        world.populatePrevious = true;
        MeteoriteStructure.getMeteoriteCenterY(world, 8, 0, 2, 3, Biomes.OCEAN);
        // The first row sees an empty chunk at z < 0. Visiting z = 0 adds its lower section.
        assertEquals(new BlockPos(5, 63, -4), world.reads.getFirst());
    }

    @Test
    void landCenterUsesTheWorldSurfaceOverrideInOrder() throws Exception {
        var world = TerrainWorld.create(301);
        assertEquals(299, MeteoriteStructure.getMeteoriteCenterY(world, -16, 0, 2, 3, Biomes.PLAINS));
        var expected = new ArrayList<BlockPos>();
        for (int x = -20; x <= -12; x++) {
            for (int z = -4; z <= 4; z++) {
                expected.add(new BlockPos(x, 0, z));
            }
        }
        assertEquals(expected, world.reads);
    }

    private static ExtendedBlockStorage section(int y) {
        var section = new ExtendedBlockStorage(y, false);
        section.set(0, 0, 0, Blocks.STONE.getDefaultState());
        return section;
    }

    private static final class TerrainWorld extends WorldServer {
        private List<BlockPos> reads;
        private Map<ChunkPos, Chunk> chunks;
        private int groundY;
        private int chunkRequests;
        private ExtendedBlockStorage bottom;
        private boolean populatePrevious;

        private TerrainWorld() {
            super(null, null, null, 0, null);
        }

        static TerrainWorld create(int groundY) throws Exception {
            var world = HeightTestWorld.allocate(TerrainWorld.class);
            world.reads = new ArrayList<>();
            world.chunks = new HashMap<>();
            world.groundY = groundY;
            world.bottom = section(-64);
            return world;
        }

        @Override
        public int getSeaLevel() {
            return 63;
        }

        @Override
        public Chunk getChunk(int x, int z) {
            chunkRequests++;
            return chunks.computeIfAbsent(new ChunkPos(x, z), _ -> {
                var chunk = new Chunk(this, x, z);
                chunk.getBlockStorageArray()[0] = bottom;
                if (populatePrevious && z == 0) {
                    chunks.get(new ChunkPos(x, -1)).getBlockStorageArray()[0] = section(-64);
                }
                return chunk;
            });
        }

        @Override
        public IBlockState getBlockState(BlockPos pos) {
            reads.add(pos.toImmutable());
            return (pos.getY() <= groundY ? Blocks.STONE : Blocks.WATER).getDefaultState();
        }

        @Override
        public BlockPos getTopSolidOrLiquidBlock(BlockPos pos) {
            reads.add(pos.toImmutable());
            return new BlockPos(pos.getX(), groundY + 1, pos.getZ());
        }
    }
}
