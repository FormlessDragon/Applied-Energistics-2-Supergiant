package ae2.worldgen.meteorite;

import ae2.util.HeightTestWorld;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoritePlacementTest {
    private static AutoCloseable environment;
    @TempDir
    Path directory;

    @BeforeAll
    static void setup() throws Exception {
        environment = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void cleanup() throws Exception {
        environment.close();
    }

    private RecordingWorld createWorld(int ground) throws Exception {
        var world = HeightTestWorld.allocate(RecordingWorld.class);
        world.terrain = HeightTestWorld.create(-64, 319, ground, directory);
        world.events = new ArrayList<>();
        return world;
    }

    @Test
    void craterPreservesLayerOrderAndBedrockAndReadsEachCellOncePerPass() throws Exception {
        var world = createWorld(-64);
        world.captureBlockSnapshots = true;
        var center = new BlockPos(-40, -15, -20);
        var settings = new PlacedMeteoriteSettings(center, 4, CraterType.NORMAL, FalloutMode.DEFAULT, true, false);
        var bounds = new StructureBoundingBox(-30, -64, -24, -15, 319, -15);
        var bedrock = new BlockPos(-30, 15, -20);
        world.terrain.setBlockState(bedrock, Blocks.BEDROCK.getDefaultState(), 3);
        var random = new Random(17);

        MeteoritePlacer.place(world, settings, bounds, random);

        // The clipped area is outside the stone core. A pure normal crater skips air during decay.
        var expected = new ArrayList<Write>();
        int reads = 16 * 10 * 39;
        for (int y = -20; y <= 15; y++) {
            for (int x = -30; x <= -15; x++) {
                for (int z = -24; z <= -15; z++) {
                    if (y > -18 + ((x + 40) * (x + 40) + (z + 20) * (z + 20)) * 0.02) {
                        reads++;
                        var pos = new BlockPos(x, y, z);
                        if (!bedrock.equals(pos)) expected.add(new Write(pos, Blocks.AIR, 3));
                    }
                }
            }
        }
        assertEquals(expected, world.events);
        assertEquals(reads, world.reads);
        assertEquals(new Random(17).nextLong(), random.nextLong());
    }

    @Test
    void emptyRimOmitsOnlyRedundantAirWritesAndHonorsForgeSnapshots() throws Exception {
        var world = createWorld(-64);
        var snapshots = createWorld(-64);
        snapshots.captureBlockSnapshots = true;
        var center = new BlockPos(7758, 47, 71);
        var settings = new PlacedMeteoriteSettings(center, 7.1276407f, CraterType.NORMAL,
            FalloutMode.DEFAULT, true, false);
        var piece = new StructureBoundingBox(7792, -64, 80, 7807, 319, 95);
        var source = new BlockPos(7794, 71, 84);
        var reference = new Random(17);
        var actual = new Random(17);
        for (var level : List.of(world, snapshots)) {
            level.terrain.setBlockState(source, Blocks.STONE.getDefaultState(), 0);
        }
        MeteoritePlacer.place(world, settings, piece, actual);
        MeteoritePlacer.place(snapshots, settings, piece, reference);
        assertEquals(List.of(new Write(source, Blocks.AIR, 3)), world.events);
        assertTrue(snapshots.events.size() > 100);
        assertEquals(snapshots.reads, world.reads);
        assertEquals(reference.nextLong(), actual.nextLong());
        for (var event : snapshots.events) {
            var pos = ((Write) event).pos;
            assertEquals(snapshots.terrain.getBlockState(pos), world.terrain.getBlockState(pos));
        }
    }

    @Test
    void lakeWithoutCraterPreservesSlopeRandomnessAndSchedulesOnlySurfaceWater() throws Exception {
        var world = createWorld(51);
        var center = new BlockPos(-8, 57, -6);
        var settings = new PlacedMeteoriteSettings(center, 6, CraterType.NONE, FalloutMode.DEFAULT, false, true);
        var bounds = new StructureBoundingBox(-48, -64, -6, -18, 319, 4);
        var random = new Random(73);

        MeteoritePlacer.place(world, settings, bounds, random);

        // Evaluate both original inequalities at every height, including exact ties at the slope and waterline.
        var expected = new ArrayList<Object>();
        var reference = new Random(73);
        int reads = 0;
        for (int x = -48; x <= -18; x++) {
            for (int z = -6; z <= 4; z++) {
                double floor = 52 + ((x + 8) * (x + 8) + (z + 6) * (z + 6)) * 0.02;
                for (int y = 52; y <= 62; y++) {
                    var pos = new BlockPos(x, y, z);
                    if (y > floor) {
                        reads++;
                        expected.add(new Write(pos, Blocks.WATER, 3));
                        if (y == 62) expected.add(new Tick(pos, Blocks.WATER, 0));
                    } else if (62 + (62 - y) * 2 + 2 > floor) {
                        // The first cell is checked and placed. The solid one below also calls Block.isReplaceable,
                        // which performs its own world lookup.
                        reads += 4;
                        expected.add(new Write(pos, nextFallout(reference), 3));
                    }
                }
            }
        }
        assertEquals(expected, world.events);
        assertEquals(reads, world.reads);
        assertEquals(reference.nextLong(), random.nextLong());
    }

    @Test
    void lavaRimStopsAtTwentyBlocksAndKeepsBothRandomSequences() throws Exception {
        var world = createWorld(-64);
        var field = World.class.getDeclaredField("rand");
        field.setAccessible(true);
        field.set(world, new Random(17));
        var center = new BlockPos(-8, 57, -6);
        var settings = new PlacedMeteoriteSettings(center, 6, CraterType.LAVA, FalloutMode.DEFAULT, false, true);
        var bounds = new StructureBoundingBox(-47, -64, -6, -47, 319, -6);
        var random = new Random(73);

        MeteoritePlacer.place(world, settings, bounds, random);

        // Floor 82.42 crosses five already-air cells. Only the lowest lake layer reaches this far out.
        var expected = new ArrayList<Write>();
        var worldRandom = new Random(17);
        var chunkRandom = new Random(73);
        for (int y = 52; y > 32; y--) {
            Block block = worldRandom.nextFloat() < 0.075f ? Blocks.MAGMA : nextFallout(chunkRandom);
            expected.add(new Write(new BlockPos(-47, y, -6), block, 3));
        }
        assertEquals(expected, world.events);
        assertEquals(worldRandom.nextLong(), world.rand.nextLong());
        assertEquals(chunkRandom.nextLong(), random.nextLong());
    }

    private static Block nextFallout(Random random) {
        float roll = random.nextFloat();
        return roll > 0.9f ? Blocks.STONE : roll > 0.8f ? Blocks.COBBLESTONE
            : roll > 0.7f ? Blocks.DIRT : Blocks.GRAVEL;
    }

    private record Write(BlockPos pos, Block block, int flags) {}

    private record Tick(BlockPos pos, Block block, int delay) {}

    private static final class RecordingWorld extends WorldServer {
        private HeightTestWorld terrain;
        private List<Object> events;
        private int reads;

        private RecordingWorld() {
            super(null, null, null, 0, null);
        }

        @Override
        public int getSeaLevel() {
            return terrain.getSeaLevel();
        }

        @Override
        public Chunk getChunk(int x, int z) {
            return terrain.getChunk(x, z);
        }

        @Override
        public IBlockState getBlockState(BlockPos pos) {
            reads++;
            return terrain.getBlockState(pos);
        }

        @Override
        public boolean setBlockState(BlockPos pos, IBlockState state, int flags) {
            events.add(new Write(pos.toImmutable(), state.getBlock(), flags));
            return terrain.setBlockState(pos, state, flags);
        }

        @Override
        public void scheduleUpdate(BlockPos pos, Block block, int delay) {
            events.add(new Tick(pos.toImmutable(), block, delay));
        }

        @Override
        public <T extends Entity> List<T> getEntitiesWithinAABB(Class<? extends T> type, AxisAlignedBB box) {
            return List.of();
        }
    }
}
