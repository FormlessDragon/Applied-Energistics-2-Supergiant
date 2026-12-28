package ae2.util;

import ae2.core.AEConfig;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Blocks;
import net.minecraft.init.Biomes;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.NextTickListEntry;
import net.minecraft.world.World;
import net.minecraft.world.WorldProviderSurface;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import net.minecraft.world.storage.ISaveHandler;
import net.minecraft.world.storage.MapStorage;
import net.minecraft.world.storage.WorldInfo;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import sun.misc.Unsafe;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;

/** In-memory server world with real section storage and configurable inclusive vertical bounds. */
public final class HeightTestWorld extends WorldServer {
    public int minY, maxY, groundY;
    public long seed;
    public Biome biome;
    public int worldDirectoryLookups;
    public Map<BlockPos, IBlockState> changes;
    public Map<BlockPos, TileEntity> tiles;
    private MapStorage storage;
    private ISaveHandler saves;
    private ChunkProviderServer chunkProvider;
    private Consumer<BlockPos> blockReads;

    private HeightTestWorld() {
        super(null, null, null, 0, null);
    }

    @SuppressWarnings("unchecked")
    public static <T> T allocate(Class<T> type) throws Exception {
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (T) ((Unsafe) field.get(null)).allocateInstance(type);
    }

    public static AutoCloseable bootstrap() throws Exception {
        var field = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        field.setAccessible(true);
        var previous = field.get(FMLCommonHandler.instance());
        if (previous == null) field.set(FMLCommonHandler.instance(), Proxy.newProxyInstance(
            IFMLSidedHandler.class.getClassLoader(), new Class<?>[]{IFMLSidedHandler.class},
            (_, method, _) -> method.getName().equals("getSide") ? Side.SERVER : null));
        Bootstrap.register();
        AEConfig.init();
        return () -> field.set(FMLCommonHandler.instance(), previous);
    }

    public static HeightTestWorld create(int minY, int maxY, int groundY, Path directory) throws Exception {
        var world = allocate(HeightTestWorld.class);
        world.minY = minY;
        world.maxY = maxY;
        world.groundY = groundY;
        world.seed = 17;
        world.biome = Biomes.PLAINS;
        world.changes = new Object2ObjectOpenHashMap<>();
        world.tiles = new Object2ObjectOpenHashMap<>();
        world.storage = new MapStorage(null);
        world.saves = (ISaveHandler) Proxy.newProxyInstance(ISaveHandler.class.getClassLoader(),
            new Class<?>[]{ISaveHandler.class}, (_, method, _) -> {
                if (method.getName().equals("getWorldDirectory")) {
                    world.worldDirectoryLookups++;
                    return directory.toFile();
                }
                return null;
            });
        world.chunkProvider = new ChunkProviderServer(world, null, null);
        set(World.class, world, "provider", new WorldProviderSurface());
        set(World.class, world, "rand", new Random(17));
        set(World.class, world, "playerEntities", new ObjectArrayList<>());
        return world;
    }

    public static HeightTestWorld createOwner(Path directory) throws Exception {
        var world = create(0, 255, 0, directory);
        var server = allocate(DedicatedServer.class);
        set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
        set(WorldServer.class, world, "server", server);
        return world;
    }

    public HeightTestWorld createDimension(int dimension, Path directory) throws Exception {
        var world = create(0, 255, 0, directory);
        set(WorldServer.class, world, "server", getMinecraftServer());
        world.provider.setDimension(dimension);
        return world;
    }

    private static void set(Class<?> type, Object target, String name, Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Override
    public int getHeight() {
        return minY == 0 && maxY == 255 ? super.getHeight() : maxY + 1;
    }

    @Override
    public int getActualHeight() {
        return minY == 0 && maxY == 255 ? super.getActualHeight() : maxY + 1;
    }

    @Override
    public int getSeaLevel() {
        return 63;
    }

    @Override
    public long getSeed() {
        return seed;
    }

    @Override
    public Biome getBiome(BlockPos pos) {
        return biome;
    }

    @Override
    public BlockPos getTopSolidOrLiquidBlock(BlockPos pos) {
        for (int y = maxY; y >= minY; y--) {
            var current = new BlockPos(pos.getX(), y, pos.getZ());
            if (getBlockState(current).getMaterial().blocksMovement()) return current.up();
        }
        return new BlockPos(pos.getX(), minY, pos.getZ());
    }

    /** Run vanilla neighbor and observer notifications, including their chunk-providing world reads. */
    public void enableBlockNotifications(Consumer<BlockPos> onRead) throws Exception {
        set(World.class, this, "worldInfo", new WorldInfo(new NBTTagCompound()));
        blockReads = onRead;
    }

    @Override
    public IBlockState getBlockState(BlockPos pos) {
        if (blockReads != null) {
            blockReads.accept(pos);
            return super.getBlockState(pos);
        }
        return storedState(pos);
    }

    private IBlockState storedState(BlockPos pos) {
        if (pos.getY() < minY || pos.getY() > maxY) return Blocks.AIR.getDefaultState();
        var chunk = chunkProvider.loadedChunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
        if (chunk != null) return chunk.getBlockStorageArray()[(pos.getY() - minY) >> 4]
            .get(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
        return changes.getOrDefault(pos, (pos.getY() <= groundY ? Blocks.STONE : Blocks.AIR).getDefaultState());
    }

    @Override
    public boolean isAirBlock(BlockPos pos) {
        return getBlockState(pos).getBlock() == Blocks.AIR;
    }

    @Override
    public boolean setBlockState(BlockPos pos, IBlockState state, int flags) {
        if (pos.getY() < minY || pos.getY() > maxY) return false;
        var previous = blockReads == null ? null : storedState(pos);
        if (!tiles.isEmpty() && storedState(pos).getBlock() != state.getBlock()) tiles.remove(pos);
        changes.put(pos.toImmutable(), state);
        var chunk = getChunk(pos.getX() >> 4, pos.getZ() >> 4);
        var section = chunk.getBlockStorageArray()[(pos.getY() - minY) >> 4];
        section.set(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, state);
        if (previous != null && previous != state) {
            if (previous.getBlock() != state.getBlock()) previous.getBlock().breakBlock(this, pos, previous);
            markAndNotifyBlock(pos, chunk, previous, state, flags);
        }
        return true;
    }

    @Override
    public Chunk getChunk(int x, int z) {
        var chunk = chunkProvider.getLoadedChunk(x, z);
        if (chunk == null) {
            chunk = new HeightChunk(this, x, z);
            chunkProvider.loadedChunks.put(ChunkPos.asLong(x, z), chunk);
        }
        return chunk;
    }

    @Override
    public ChunkProviderServer getChunkProvider() {
        return chunkProvider;
    }

    @Override
    public MapStorage getPerWorldStorage() {
        return storage;
    }

    @Override
    public ISaveHandler getSaveHandler() {
        return saves;
    }

    @Override
    public TileEntity getTileEntity(BlockPos pos) {
        return tiles.get(pos);
    }

    @Override
    public <T extends Entity> List<T> getEntitiesWithinAABB(Class<? extends T> type, AxisAlignedBB box) {
        return List.of();
    }

    @Override
    public List<NextTickListEntry> getPendingBlockUpdates(StructureBoundingBox box, boolean remove) {
        return List.of();
    }

    @Override
    public void scheduleUpdate(BlockPos pos, Block block, int delay) {
    }

    private static final class HeightChunk extends Chunk {
        private final HeightTestWorld level;
        private final ExtendedBlockStorage[] sections;

        HeightChunk(HeightTestWorld level, int x, int z) {
            super(level, x, z);
            this.level = level;
            sections = new ExtendedBlockStorage[(level.maxY - level.minY + 16) >> 4];
            for (int i = 0, size = sections.length; i < size; i++) {
                int baseY = level.minY + (i << 4);
                var section = new ExtendedBlockStorage(baseY, false);
                sections[i] = section;
                for (int localY = 0, count = Math.clamp(level.groundY - baseY + 1, 0, 16); localY < count; localY++) {
                    for (int localX = 0; localX < 16; localX++) {
                        for (int localZ = 0; localZ < 16; localZ++) {
                            section.set(localX, localY, localZ, Blocks.STONE.getDefaultState());
                        }
                    }
                }
            }
        }

        @Override
        public ExtendedBlockStorage[] getBlockStorageArray() {
            return sections;
        }

        @Override
        public IBlockState getBlockState(BlockPos pos) {
            return level.storedState(pos);
        }

        @Override
        public boolean isLoaded() {
            return level.getChunkProvider().loadedChunks.get(ChunkPos.asLong(x, z)) == this;
        }
    }
}
