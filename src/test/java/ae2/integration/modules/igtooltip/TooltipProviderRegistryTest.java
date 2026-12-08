package ae2.integration.modules.igtooltip;

import ae2.api.integrations.igtooltip.BlockTooltipTarget;
import ae2.api.integrations.igtooltip.TooltipContext;
import ae2.api.integrations.igtooltip.styles.NumberFormat;
import ae2.api.integrations.igtooltip.styles.ProgressStyle;
import ae2.api.integrations.theoneprobe.TopBlockContext;
import ae2.api.integrations.theoneprobe.TopEntityContext;
import ae2.integration.modules.theoneprobe.BlockEntityInfoProvider;
import ae2.integration.modules.theoneprobe.EntityInfoProvider;
import ae2.integration.modules.theoneprobe.ProbeInfoRecorder;
import ae2.integration.modules.theoneprobe.TopTooltipBuilder;
import ae2.integration.modules.waila.WailaBlockEntityInfoProvider;
import ae2.integration.modules.waila.WailaEntityInfoProvider;
import mcjty.theoneprobe.api.IProbeHitData;
import mcjty.theoneprobe.api.ProbeMode;
import mcp.mobius.waila.api.IWailaDataAccessor;
import mcp.mobius.waila.api.IWailaEntityAccessor;
import net.minecraft.block.Block;
import net.minecraft.block.BlockChest;
import net.minecraft.block.BlockStone;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.init.Bootstrap;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.chunk.IChunkProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

class TooltipProviderRegistryTest {
    private static final ResourceLocation ID = new ResourceLocation("test", "tooltip");

    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((Unsafe) field.get(null)).allocateInstance(type));
    }

    @Test
    void ordinaryBlockUsesOneDataSnapshotAndRealNativeContextWithoutATileEntity() throws Exception {
        var registry = new TooltipProviderRegistry();
        var collections = new AtomicInteger();
        var common = registry.commonRegistration();
        common.addBlockData(ID, BlockStone.class, (player, target, data) -> {
            assertNull(target.blockEntity());
            collections.incrementAndGet();
            data.setLong("energy", Long.MAX_VALUE - 1);
        });
        common.addBlockData(ID, BlockChest.class, (player, target, data) -> fail("wrong block class"));
        var order = new ArrayList<String>();
        var body = registry.bodyRegistration();
        body.addBlockBody(Block.class, ID, (target, context, builder) -> order.add("last"), 20);
        body.addBlockBody(BlockStone.class, ID, (target, context, builder) -> {
            order.add("first");
            var nativeContext = builder.extension(TopBlockContext.class).orElseThrow();
            assertSame(target.world(), nativeContext.world());
            assertSame(target.state(), nativeContext.state());
            assertEquals(ProbeMode.DEBUG, nativeContext.mode());
            assertSame(context.hitLocation(), nativeContext.hit().getHitVec());
            builder.progress(context.serverData().getLong("energy"), Long.MAX_VALUE);
        }, 10);
        body.addBlockBody(BlockStone.class, ID, (target, context, builder) -> order.add("second"), 10);
        body.addBlockBody(BlockChest.class, ID, (target, context, builder) -> fail("wrong body class"));
        registry.sort();
        var world = allocate(TestWorld.class);
        var info = new ProbeInfoRecorder();
        var hitVec = new Vec3d(4.5, 7, 8.25);
        var hit = new IProbeHitData() {
            public BlockPos getPos() {
                return new BlockPos(4, 6, 8);
            }

            public EnumFacing getSideHit() {
                return EnumFacing.UP;
            }

            public Vec3d getHitVec() {
                return hitVec;
            }

            public ItemStack getPickBlock() {
                return ItemStack.EMPTY;
            }
        };
        new BlockEntityInfoProvider(registry).addProbeInfo(ProbeMode.DEBUG, info.info, allocate(EntityPlayerMP.class),
            world, Blocks.STONE.getDefaultState(), hit);
        assertEquals(1, collections.get());
        assertEquals(List.of("first", "second", "last"), order);
        assertEquals(Long.MAX_VALUE - 1, info.calls.getFirst().arguments().getFirst());
    }

    @Test
    void entityFiltersPrioritiesAndNativeContextUseTheSameSnapshot() throws Exception {
        var registry = new TooltipProviderRegistry();
        var common = registry.commonRegistration();
        var order = new ArrayList<String>();
        var count = new AtomicInteger();
        common.addEntityData(ID, Entity.class, (player, entity, data) -> {
            order.add("data first");
            data.setLong("progress", 42);
        }, 10);
        common.addEntityData(ID, EntityArmorStand.class, (player, entity, data) -> {
            order.add("data second");
            count.incrementAndGet();
        }, 20);
        common.addEntityData(ID, EntityItem.class, (player, entity, data) -> fail("wrong entity"));
        var body = registry.bodyRegistration();
        body.addEntityBody(EntityArmorStand.class, ID, (entity, context, builder) -> {
            order.add("body");
            var nativeContext = builder.vertical().extension(TopEntityContext.class).orElseThrow();
            assertSame(entity, nativeContext.entity());
            assertEquals(ProbeMode.EXTENDED, nativeContext.mode());
            assertEquals(42, context.serverData().getLong("progress"));
            nativeContext.info().text("entity body");
        });
        body.addEntityBody(EntityItem.class, ID, (entity, context, builder) -> fail("wrong entity body"));
        registry.sort();
        var info = new ProbeInfoRecorder();
        new EntityInfoProvider(registry).addProbeEntityInfo(ProbeMode.EXTENDED, info.info, allocate(EntityPlayerMP.class),
            null, allocate(EntityArmorStand.class), () -> Vec3d.ZERO);
        assertEquals(List.of("data first", "data second", "body"), order);
        assertEquals(1, count.get());
        assertEquals("entity body", info.calls.getFirst().child().calls.getFirst().arguments().getFirst());
    }

    @Test
    void tileBodyRequiresBothTheTileAndBlockClass() {
        var registry = new TooltipProviderRegistry();
        registry.bodyRegistration().addBlockEntityBody(TileEntity.class, BlockChest.class, ID,
            (tile, context, builder) -> fail("tile matches but block does not"));
        var target = new BlockTooltipTarget(null, BlockPos.ORIGIN, Blocks.STONE.getDefaultState(),
            new TileEntityChest());
        registry.buildBlockBody(target, new TooltipContext(new NBTTagCompound(), Vec3d.ZERO, null),
            new TopTooltipBuilder(new ProbeInfoRecorder().info));
    }

    @Test
    void wailaDispatchesBlocksAndEntitiesAndDoesNotCollectTheSameSnapshotTwice() throws Exception {
        var registry = new TooltipProviderRegistry();
        var count = new AtomicInteger();
        registry.commonRegistration().addBlockData(ID, BlockStone.class, (player, target, data) -> {
            count.incrementAndGet();
            data.setLong("value", Long.MAX_VALUE);
        });
        registry.commonRegistration().addEntityData(ID, EntityArmorStand.class, (player, target, data) -> {
            count.incrementAndGet();
            data.setLong("value", 42);
        });
        registry.bodyRegistration().addBlockBody(BlockStone.class, ID, (target, context, builder) ->
            builder.progress(context.serverData().getLong("value"), Long.MAX_VALUE));
        registry.bodyRegistration().addEntityBody(EntityArmorStand.class, ID, (target, context, builder) ->
            builder.horizontal().progress(context.serverData().getLong("value"), 100,
                new ProgressStyle().prefix("entity 42.00%").numberFormat(NumberFormat.NONE)));
        registry.sort();
        var world = allocate(TestWorld.class);
        var blockProvider = new WailaBlockEntityInfoProvider(registry);
        var data = blockProvider.getNBTData(null, null, new NBTTagCompound(), world, BlockPos.ORIGIN);
        blockProvider.getNBTData(null, null, data, world, BlockPos.ORIGIN);
        var accessor = (IWailaDataAccessor) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{IWailaDataAccessor.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getWorld" -> world;
                case "getPosition" -> BlockPos.ORIGIN;
                case "getBlockState" -> Blocks.STONE.getDefaultState();
                case "getNBTData" -> data;
                default -> null;
            });
        var lines = new ArrayList<String>();
        blockProvider.getWailaBody(ItemStack.EMPTY, lines, accessor, null);
        assertEquals(List.of(Long.toString(Long.MAX_VALUE)), lines);
        assertEquals(1, count.get());

        var entity = allocate(EntityArmorStand.class);
        var entityProvider = new WailaEntityInfoProvider(registry);
        var entityData = entityProvider.getNBTData(null, entity, new NBTTagCompound(), null);
        entityProvider.getNBTData(null, entity, entityData, null);
        var entityAccessor = (IWailaEntityAccessor) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{IWailaEntityAccessor.class}, (proxy, method, args) ->
                method.getName().equals("getNBTData") ? entityData : null);
        lines.clear();
        entityProvider.getWailaBody(entity, lines, entityAccessor, null);
        assertEquals(List.of("entity 42.00%"), lines);
        assertEquals(2, count.get());
    }

    private static class TestWorld extends World {
        private TestWorld() {
            super(null, null, null, null, false);
        }

        protected IChunkProvider createChunkProvider() {
            return null;
        }

        protected boolean isChunkLoaded(int x, int z, boolean allowEmpty) {
            return true;
        }

        public TileEntity getTileEntity(BlockPos pos) {
            return null;
        }

        public IBlockState getBlockState(BlockPos pos) {
            return Blocks.STONE.getDefaultState();
        }
    }
}
