package ae2.items.tools;

import ae2.api.parts.IPartHost;
import ae2.api.parts.SelectedPart;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.core.AEConfig;
import ae2.core.definitions.AEBlockEntities;
import ae2.core.definitions.AEBlocks;
import ae2.core.definitions.AEItems;
import ae2.core.definitions.AEParts;
import ae2.tile.crafting.TileMolecularAssembler;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.PlayerCapabilities;
import net.minecraft.init.Blocks;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumActionResult;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import net.minecraftforge.fml.relauncher.Side;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import sun.misc.Unsafe;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MEPackingTapeTest {
    private static final BlockPos SOURCE = new BlockPos(1, 64, 2);
    private static final BlockPos TARGET = new BlockPos(8, 70, 9);
    private static Object previousSide;

    @BeforeAll
    static void bootstrap() throws Exception {
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        previousSide = side.get(FMLCommonHandler.instance());
        if (previousSide == null) {
            side.set(FMLCommonHandler.instance(), Proxy.newProxyInstance(IFMLSidedHandler.class.getClassLoader(),
                new Class<?>[]{IFMLSidedHandler.class}, (p, m, a) -> m.getName().equals("getSide") ? Side.SERVER : null));
        }
        Bootstrap.register();
        AEConfig.init();
        ForgeRegistries.BLOCKS.register(AEBlocks.MOLECULAR_ASSEMBLER.block());
        ForgeRegistries.ITEMS.register(AEItems.PACKAGE.asItem());
        ForgeRegistries.ITEMS.register(AEParts.IMPORT_BUS.asItem());
        AEBlockEntities.MOLECULAR_ASSEMBLER.register();
    }

    @AfterAll
    static void cleanup() throws Exception {
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        side.set(FMLCommonHandler.instance(), previousSide);
    }

    static List<Block> containers() {
        return List.of(Blocks.CHEST, Blocks.FURNACE, Blocks.HOPPER, Blocks.DROPPER);
    }

    private static EnumActionResult unpack(ProbePlayer player, TestWorld world) {
        return player.held.getItem().onItemUseFirst(player, world, TARGET.down(), EnumFacing.UP,
            0.5f, 0.5f, 0.5f, EnumHand.MAIN_HAND);
    }

    private static ProbePlayer player(ItemStack held) throws Exception {
        var player = allocate(ProbePlayer.class);
        player.held = held;
        player.capabilities = new PlayerCapabilities();
        return player;
    }

    private static ItemStack pack(TestWorld world, BlockPos pos) throws Exception {
        var method = MEPackingTapeItem.class.getDeclaredMethod("packBlock", World.class, BlockPos.class, TileEntity.class);
        method.setAccessible(true);
        return (ItemStack) method.invoke(null, world, pos, world.getTileEntity(pos));
    }

    private static boolean restore(TestWorld world, BlockPos pos, ItemStack packed) throws Exception {
        var method = MEPackageItem.class.getDeclaredMethod("restoreBlock", World.class, BlockPos.class, NBTTagCompound.class);
        method.setAccessible(true);
        return (boolean) method.invoke(null, world, pos, packed.getTagCompound());
    }

    private static TestWorld world() throws Exception {
        var world = allocate(TestWorld.class);
        world.states = new HashMap<>();
        world.tiles = new HashMap<>();
        return world;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((Unsafe) field.get(null)).allocateInstance(type));
    }

    @ParameterizedTest
    @MethodSource("containers")
    @SuppressWarnings("deprecation")
    void packsAndRestoresUnlistedContainersWithInventoryAndState(Block block) throws Exception {
        var world = world();
        var state = block.getStateFromMeta(2);
        assertTrue(world.setBlockState(SOURCE, state, 3));
        var inventory = (IInventory) world.getTileEntity(SOURCE);
        inventory.setInventorySlotContents(0, new ItemStack(Items.DIAMOND, 17));

        var packed = pack(world, SOURCE);
        assertFalse(packed.isEmpty());
        assertNull(world.getTileEntity(SOURCE));
        assertEquals(Blocks.AIR, world.getBlockState(SOURCE).getBlock());
        assertTrue(world.removedTileBeforeBlock);
        var saved = packed.getTagCompound().copy();

        assertTrue(restore(world, TARGET, packed));
        assertEquals(state, world.getBlockState(TARGET));
        var restored = world.getTileEntity(TARGET);
        assertEquals(TARGET, restored.getPos());
        var stack = ((IInventory) restored).getStackInSlot(0);
        assertSame(Items.DIAMOND, stack.getItem());
        assertEquals(17, stack.getCount());
        assertEquals(saved, packed.getTagCompound(), "Unpacking must not rewrite the saved package");
    }

    @Test
    void molecularAssemblerRetainsPatternsSettingsAndPendingCraftData() throws Exception {
        var world = world();
        world.setBlockState(SOURCE, AEBlocks.MOLECULAR_ASSEMBLER.block().getDefaultState(), 3);
        var assembler = (TileMolecularAssembler) world.getTileEntity(SOURCE);
        var pending = new NBTTagCompound();
        pending.setInteger("priority", 42);
        pending.setInteger("pendingCrafts", 3);
        pending.setDouble("progress", 63);
        pending.setTag("cachedInputs", GenericStack.writeList(List.of(new GenericStack(AEItemKey.of(Items.APPLE), 7))));
        pending.setTag("cachedOutputs", GenericStack.writeList(List.of(new GenericStack(AEItemKey.of(Items.CARROT), 1))));
        pending.setTag("mainOutput", GenericStack.writeTag(new GenericStack(AEItemKey.of(Items.CARROT), 1)));
        pending.setTag("currentPattern", new ItemStack(Items.PAPER).writeToNBT(new NBTTagCompound()));
        assembler.loadTag(pending);
        assembler.setCustomName("Packed assembler");
        assembler.getPatternInventory().setItemDirect(0, new ItemStack(Items.PAPER));

        var packed = pack(world, SOURCE);
        assertFalse(packed.isEmpty());
        assertTrue(restore(world, TARGET, packed));
        var restored = (TileMolecularAssembler) world.getTileEntity(TARGET);
        assertEquals(42, restored.getPriority());
        assertEquals("Packed assembler", restored.getCustomName());
        assertSame(Items.PAPER, restored.getPatternInventory().getStackInSlot(0).getItem());
        var data = restored.writeToNBT(new NBTTagCompound());
        for (var key : List.of("cachedInputs", "cachedOutputs", "pendingCrafts", "progress", "mainOutput", "currentPattern")) {
            assertEquals(pending.getTag(key), data.getTag(key), key);
        }
    }

    @Test
    void packsUnlistedPartsWithTheirFullData() throws Exception {
        var part = AEParts.IMPORT_BUS.asItem().createPart();
        part.setCustomName("Packed import bus");
        var removed = new boolean[1];
        var host = (IPartHost) Proxy.newProxyInstance(IPartHost.class.getClassLoader(), new Class<?>[]{IPartHost.class},
            (p, m, a) -> switch (m.getName()) {
                case "selectPartLocal" -> new SelectedPart(part, EnumFacing.NORTH);
                case "removePart" -> {
                    assertSame(part, a[0]);
                    removed[0] = true;
                    yield true;
                }
                default -> null;
            });
        var method = MEPackingTapeItem.class.getDeclaredMethod("packPart", World.class, IPartHost.class, Vec3d.class);
        method.setAccessible(true);
        var packed = (ItemStack) method.invoke(null, world(), host, Vec3d.ZERO);
        assertFalse(packed.isEmpty());
        assertTrue(removed[0]);
        assertEquals(AEParts.IMPORT_BUS.id().toString(), packed.getTagCompound().getString(MEPackageItem.ID_TAG));
        var restored = AEParts.IMPORT_BUS.asItem().createPart();
        restored.setPartHostInfo(EnumFacing.NORTH, host, null);
        restored.readFromNBT(packed.getTagCompound().getCompoundTag(MEPackageItem.DATA_TAG));
        assertEquals("Packed import bus", restored.getCustomName());
    }

    @Test
    void failedRemovalRetainsTheDeviceAndInventory() throws Exception {
        var world = world();
        world.setBlockState(SOURCE, Blocks.CHEST.getDefaultState(), 3);
        var tile = world.getTileEntity(SOURCE);
        ((IInventory) tile).setInventorySlotContents(0, new ItemStack(Items.DIAMOND, 17));
        world.rejectChanges = true;
        assertTrue(pack(world, SOURCE).isEmpty());
        assertSame(tile, world.getTileEntity(SOURCE));
        assertFalse(tile.isInvalid());
        assertEquals(17, ((IInventory) tile).getStackInSlot(0).getCount());
    }

    @Test
    void missingTileAfterPlacementDoesNotConsumeThePackage() throws Exception {
        var world = world();
        world.setBlockState(SOURCE, Blocks.CHEST.getDefaultState(), 3);
        var packed = pack(world, SOURCE);
        world.omitTile = true;
        assertFalse(restore(world, TARGET, packed));
        assertEquals(Blocks.AIR, world.getBlockState(TARGET).getBlock());
        assertFalse(packed.isEmpty());
    }

    @Test
    void rejectsPackagesForBlocksWithoutTileDataAndMismatchedStates() throws Exception {
        var world = world();
        world.setBlockState(SOURCE, Blocks.CHEST.getDefaultState(), 3);
        var packed = pack(world, SOURCE);
        packed.getTagCompound().setTag(MEPackageItem.STATE_TAG,
            NBTUtil.writeBlockState(new NBTTagCompound(), Blocks.FURNACE.getDefaultState()));
        assertFalse(restore(world, TARGET, packed));
        packed.getTagCompound().setString(MEPackageItem.BLOCK_ID_TAG, "minecraft:stone");
        packed.getTagCompound().setTag(MEPackageItem.STATE_TAG,
            NBTUtil.writeBlockState(new NBTTagCompound(), Blocks.STONE.getDefaultState()));
        assertFalse(restore(world, TARGET, packed));
        assertNull(world.getTileEntity(TARGET));
    }

    @Test
    void consumesPackageOnlyAfterSuccessfulPlacement() throws Exception {
        var world = world();
        world.setBlockState(SOURCE, Blocks.CHEST.getDefaultState(), 3);
        var player = player(pack(world, SOURCE));
        world.rejectChanges = true;
        assertEquals(EnumActionResult.FAIL, unpack(player, world));
        assertEquals(1, player.held.getCount());
        world.rejectChanges = false;
        world.omitTile = true;
        assertEquals(EnumActionResult.FAIL, unpack(player, world));
        assertEquals(1, player.held.getCount());
        world.omitTile = false;
        assertEquals(EnumActionResult.SUCCESS, unpack(player, world));
        assertTrue(player.held.isEmpty());
        assertInstanceOf(IInventory.class, world.getTileEntity(TARGET));
    }

    @Test
    void respectsEditPermissionsDuringPackingAndUnpacking() throws Exception {
        var world = world();
        world.setBlockState(SOURCE, Blocks.CHEST.getDefaultState(), 3);
        var player = player(new ItemStack(new MEPackingTapeItem()));
        player.denyEdits = true;
        assertEquals(EnumActionResult.FAIL, player.held.getItem().onItemUseFirst(player, world, SOURCE,
            EnumFacing.UP, 0.5f, 0.5f, 0.5f, EnumHand.MAIN_HAND));
        assertInstanceOf(IInventory.class, world.getTileEntity(SOURCE));
        player.held = pack(world, SOURCE);
        assertEquals(EnumActionResult.FAIL, unpack(player, world));
        assertEquals(1, player.held.getCount());
        assertNull(world.getTileEntity(TARGET));
    }

    @Test
    void doesNotPackUnbreakableTileBlocks() throws Exception {
        var world = world();
        world.setBlockState(SOURCE, Blocks.END_PORTAL.getDefaultState(), 3);
        var tile = world.getTileEntity(SOURCE);
        assertTrue(pack(world, SOURCE).isEmpty());
        assertSame(tile, world.getTileEntity(SOURCE));
        assertFalse(tile.isInvalid());
    }

    private static class ProbePlayer extends EntityPlayerMP {
        private ItemStack held;
        private boolean denyEdits;

        private ProbePlayer() {
            super(null, null, null, null);
        }

        @Override
        public ItemStack getHeldItem(EnumHand hand) {
            return held;
        }

        @Override
        public boolean isSneaking() {
            return true;
        }

        @Override
        public boolean canPlayerEdit(BlockPos pos, EnumFacing side, ItemStack stack) {
            return !denyEdits;
        }
    }

    private static class TestWorld extends World {
        private Map<BlockPos, IBlockState> states;
        private Map<BlockPos, TileEntity> tiles;
        private boolean rejectChanges;
        private boolean omitTile;
        private boolean removedTileBeforeBlock;

        private TestWorld() {
            super(null, null, null, null, false);
        }

        @Override
        protected IChunkProvider createChunkProvider() {
            return null;
        }

        @Override
        protected boolean isChunkLoaded(int x, int z, boolean allowEmpty) {
            return true;
        }

        @Override
        public boolean isBlockLoaded(BlockPos pos) {
            return true;
        }

        @Override
        public boolean isBlockModifiable(EntityPlayer player, BlockPos pos) {
            return true;
        }

        @Override
        public IBlockState getBlockState(BlockPos pos) {
            return states.getOrDefault(pos, Blocks.AIR.getDefaultState());
        }

        @Override
        public TileEntity getTileEntity(BlockPos pos) {
            return tiles.get(pos);
        }

        @Override
        public void removeTileEntity(BlockPos pos) {
            var tile = tiles.remove(pos);
            if (tile != null) tile.invalidate();
        }

        @Override
        public void setTileEntity(BlockPos pos, TileEntity tile) {
            if (tile.isInvalid()) return;
            tile.setWorld(this);
            tile.setPos(pos);
            tile.validate();
            tiles.put(pos, tile);
        }

        @Override
        public boolean setBlockState(BlockPos pos, IBlockState state, int flags) {
            if (rejectChanges) return false;
            removedTileBeforeBlock = !tiles.containsKey(pos);
            states.put(pos, state);
            removeTileEntity(pos);
            if (!omitTile && state.getBlock().hasTileEntity(state)) {
                setTileEntity(pos, state.getBlock().createTileEntity(this, state));
            }
            return true;
        }

        @Override
        public boolean mayPlace(Block block, BlockPos pos, boolean skipCollision, EnumFacing side, Entity entity) {
            return getBlockState(pos).getBlock() == Blocks.AIR;
        }

        @Override
        public void notifyBlockUpdate(BlockPos pos, IBlockState oldState, IBlockState newState, int flags) {
        }

        @Override
        public void markChunkDirty(BlockPos pos, TileEntity tile) {
        }

        @Override
        public void updateComparatorOutputLevel(BlockPos pos, Block block) {
        }
    }
}
