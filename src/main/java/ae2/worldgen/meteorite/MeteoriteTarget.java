package ae2.worldgen.meteorite;

import ae2.util.ChunkSections;
import ae2.worldgen.meteorite.fallout.Fallout;
import ae2.worldgen.meteorite.fallout.FalloutCopy;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import ae2.worldgen.meteorite.fallout.FalloutSand;
import ae2.worldgen.meteorite.fallout.FalloutSnow;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.Random;

/** The same ordered geometry runs against the live game or an isolated target overlay. */
interface MeteoriteTarget {
    int seaLevel();
    int craterTop(int chunkX, int chunkZ, int fallback);
    IBlockState get(BlockPos pos);
    boolean isAir(BlockPos pos);
    boolean isAir(BlockPos pos, IBlockState state);
    boolean replaceable(BlockPos pos, IBlockState state);
    boolean protectedBlock(BlockPos pos, IBlockState state);
    boolean snapshots();
    boolean magma();
    void waterTick(BlockPos pos);
    void fall(BlockPos pos);
    void inset(BlockPos pos);
    void put(BlockPos pos, IBlockState before, IBlockState after);
    void copy(BlockPos pos, IBlockState before, IBlockState after);

    default void put(BlockPos pos, IBlockState after) {
        put(pos, get(pos), after);
    }

    default @Nullable MeteoriteCraterDrops drops() {
        return null;
    }

    default void carve(@Nullable MeteoriteCraterDrops drops, BlockPos pos, IBlockState before, IBlockState after) {
        put(pos, before, after);
    }

    final class Live implements MeteoriteTarget {
        private final World world;
        private final MeteoriteBlockPutter putter;
        private final Fallout fallout;

        Live(World world, boolean delayed, BlockPos sample, FalloutMode mode, IBlockState skyStone, Random random) {
            this.world = world;
            putter = new MeteoriteBlockPutter(delayed);
            fallout = switch (mode) {
                case SAND -> new FalloutSand(world, sample, putter, skyStone, random);
                case TERRACOTTA -> new FalloutCopy(world, sample, putter, skyStone, random);
                case ICE_SNOW -> new FalloutSnow(world, sample, putter, skyStone, random);
                default -> new Fallout(putter, skyStone, random);
            };
        }

        @Override
        public int seaLevel() {
            return world.getSeaLevel();
        }

        @Override
        public int craterTop(int chunkX, int chunkZ, int fallback) {
            return ChunkSections.maxBlockY(world.getChunk(chunkX, chunkZ), fallback);
        }

        @Override
        public IBlockState get(BlockPos pos) {
            return world.getBlockState(pos);
        }

        @Override
        public boolean isAir(BlockPos pos) {
            return world.isAirBlock(pos);
        }

        @Override
        public boolean isAir(BlockPos pos, IBlockState state) {
            return state.getBlock().isAir(state, world, pos);
        }

        @Override
        public boolean replaceable(BlockPos pos, IBlockState state) {
            return state.getBlock().isReplaceable(world, pos);
        }

        @Override
        public boolean protectedBlock(BlockPos pos, IBlockState state) {
            return putter.protectedTile(state);
        }

        @Override
        public boolean snapshots() {
            return world.captureBlockSnapshots || world.restoringBlockSnapshots;
        }

        @Override
        public boolean magma() {
            return world.rand.nextFloat() < 0.075f;
        }

        @Override
        public void waterTick(BlockPos pos) {
            world.scheduleUpdate(pos, Blocks.WATER, 0);
        }

        @Override
        public void fall(BlockPos pos) {
            fallout.getRandomFall(world, pos);
        }

        @Override
        public void inset(BlockPos pos) {
            fallout.getRandomInset(world, pos);
        }

        @Override
        public void put(BlockPos pos, IBlockState before, IBlockState after) {
            putter.put(world, pos, before, after);
        }

        @Override
        public void copy(BlockPos pos, IBlockState before, IBlockState after) {
            world.setBlockState(pos, after, 3);
        }

        @Override
        public MeteoriteCraterDrops drops() {
            return new MeteoriteCraterDrops(world);
        }

        @Override
        public void carve(MeteoriteCraterDrops drops, BlockPos pos, IBlockState before, IBlockState after) {
            drops.put(putter, pos, before, after);
        }
    }
}
