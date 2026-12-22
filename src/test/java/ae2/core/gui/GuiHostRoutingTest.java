package ae2.core.gui;

import ae2.api.inventories.ISegmentedInventory;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGridNode;
import ae2.api.parts.IPart;
import ae2.api.storage.ILinkStatus;
import ae2.api.storage.IPEATermContainerHost;
import ae2.api.storage.ITerminalHost;
import ae2.container.AEBaseContainer;
import ae2.container.GuiIds;
import ae2.container.implementations.ContainerCellRestriction;
import ae2.container.implementations.ContainerCellWorkbench;
import ae2.container.implementations.ContainerInterface;
import ae2.container.implementations.ContainerMolecularAssembler;
import ae2.container.implementations.ContainerPatternModifier;
import ae2.container.implementations.ContainerPatternProvider;
import ae2.container.implementations.ContainerPriority;
import ae2.container.implementations.ContainerRenamer;
import ae2.container.implementations.ContainerRequesterTerm;
import ae2.container.me.common.ContainerMEStorage;
import ae2.container.me.items.ContainerCraftingTerm;
import ae2.container.me.patternaccess.ContainerPatternAccessTerm;
import ae2.container.me.patternaccess.IPatternAccess;
import ae2.container.me.patternencode.ContainerPEATerm;
import ae2.container.me.patternencode.ContainerPatternEncodingTerm;
import ae2.core.definitions.AEItems;
import ae2.core.definitions.AEParts;
import ae2.core.gui.locator.GuiHostLocator;
import ae2.core.network.serverbound.SwitchGuisPacket;
import ae2.helpers.ICellWorkbenchHost;
import ae2.helpers.InterfaceLogic;
import ae2.helpers.InterfaceLogicHost;
import ae2.helpers.RequesterTerminalHost;
import ae2.helpers.patternprovider.PatternProviderLogicHost;
import ae2.parts.crafting.PatternProviderPart;
import ae2.parts.encoding.PEATerminalPart;
import ae2.parts.misc.InterfacePart;
import ae2.parts.reporting.CraftingTerminalPart;
import ae2.parts.reporting.ItemTerminalPart;
import ae2.parts.reporting.PatternAccessTerminalPart;
import ae2.parts.reporting.RequesterTerminalPart;
import ae2.tile.crafting.TileMolecularAssembler;
import ae2.tile.crafting.TilePatternProvider;
import ae2.tile.misc.TileCellWorkbench;
import ae2.tile.misc.TileInterface;
import ae2.tile.networking.TileCableBus;
import ae2.util.HeightTestWorld;
import ae2.util.inv.AppEngInternalInventory;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.init.Items;
import net.minecraft.inventory.Container;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumActionResult;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fml.common.Loader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuiHostRoutingTest {
    private static final BlockPos POS = new BlockPos(-12, -32, 18);
    private static AutoCloseable bootstrap;
    private static Field namedMods;
    private static Object previousMods;
    private TestWorld world;
    private EntityPlayerMP player;

    @BeforeAll
    static void setup() throws Exception {
        bootstrap = HeightTestWorld.bootstrap();
        namedMods = Loader.class.getDeclaredField("namedMods");
        namedMods.setAccessible(true);
        previousMods = namedMods.get(Loader.instance());
        namedMods.set(Loader.instance(), Map.of());
    }

    @AfterAll
    static void restore() throws Exception {
        namedMods.set(Loader.instance(), previousMods);
        bootstrap.close();
    }

    @BeforeEach
    void createPlayer() throws Exception {
        world = HeightTestWorld.allocate(TestWorld.class);
        world.loaded = true;
        player = HeightTestWorld.allocate(TestPlayer.class);
        player.world = world;
        player.inventory = new InventoryPlayer(player);
    }

    @Test
    void compatiblePartsUseTheirDeclaredHostsForOpeningAndReturning() {
        var peat = part(new PEATerminalPart(AEParts.PEA_TERMINAL.item()), IPEATermContainerHost.class);
        checkPart(peat, GuiIds.GuiKey.ME_STORAGE_TERMINAL, ContainerMEStorage.class);
        checkPart(peat, GuiIds.GuiKey.PATTERN_ACCESS_TERMINAL, ContainerPatternAccessTerm.class);
        checkPart(peat, GuiIds.GuiKey.PATTERN_ENCODING_TERMINAL, ContainerPatternEncodingTerm.class);
        checkPart(peat, GuiIds.GuiKey.PEA_TERMINAL, ContainerPEATerm.class);
        assertNull(openPart(peat, GuiIds.GuiKey.CRAFTING_TERMINAL));
        assertNull(openPart(peat, GuiIds.GuiKey.REQUESTER_TERMINAL));
        checkPart(part(new RequesterTerminalPart(AEParts.REQUESTER_TERMINAL.item()), RequesterTerminalHost.class),
            GuiIds.GuiKey.REQUESTER_TERMINAL, ContainerRequesterTerm.class);
        checkPart(part(new InterfacePart(AEParts.INTERFACE.item()), InterfaceLogicHost.class),
            GuiIds.GuiKey.INTERFACE, ContainerInterface.class);
        checkPart(part(new PatternProviderPart(AEParts.PATTERN_PROVIDER.item()), PatternProviderLogicHost.class),
            GuiIds.GuiKey.PATTERN_PROVIDER, ContainerPatternProvider.class);
    }

    @Test
    void quartzKnifeOpensTheRenamerForProvidersAndUpdatesTheSelectedHost() {
        var provider = new TilePatternProvider() {
            @Override
            public void onCustomNameChanged() {}
        };
        provider.setCustomName("Furnaces");
        world.tile = provider;
        provider.setWorld(world);
        provider.setPos(POS);
        player.inventory.setInventorySlotContents(0, AEItems.CERTUS_QUARTZ_KNIFE.stack());
        assertEquals(EnumActionResult.SUCCESS, AEItems.CERTUS_QUARTZ_KNIFE.item().onItemUseFirst(
            player, world, POS, EnumFacing.UP, 0.5f, 1, 0.5f, EnumHand.MAIN_HAND));
        var renamer = assertInstanceOf(ContainerRenamer.class, player.openContainer);
        assertTrue(renamer.isInitialNameReady());
        assertEquals("Furnaces", renamer.getInitialName());
        renamer.setName("Smelters");
        assertEquals("Smelters", provider.getCustomName());

        var part = new PatternProviderPart(AEParts.PATTERN_PROVIDER.item());
        var partRenamer = assertInstanceOf(ContainerRenamer.class, openPart(part, GuiIds.GuiKey.RENAMER));
        partRenamer.setName("Press");
        assertEquals("Press", part.getCustomName());
        assertEquals("Smelters", provider.getCustomName());
    }

    @Test
    void patternModifierOpensStandaloneAndAgainstTheSelectedProvider() {
        var modifier = AEItems.PATTERN_MODIFIER.item();
        player.inventory.setInventorySlotContents(0, AEItems.PATTERN_MODIFIER.stack());
        modifier.onItemRightClick(world, player, EnumHand.MAIN_HAND);
        var standalone = assertInstanceOf(ContainerPatternModifier.class, player.openContainer);
        assertFalse(standalone.isProviderInventoryAvailable());
        assertFalse(standalone.isProviderInventoryMode());

        var provider = new TilePatternProvider();
        world.tile = provider;
        provider.setWorld(world);
        provider.setPos(POS);
        assertEquals(EnumActionResult.SUCCESS, modifier.onItemUseFirst(
            player, world, POS, EnumFacing.UP, 0.5f, 1, 0.5f, EnumHand.MAIN_HAND));
        var connected = assertInstanceOf(ContainerPatternModifier.class, player.openContainer);
        assertTrue(connected.isProviderInventoryAvailable());
        assertTrue(connected.isProviderInventoryMode());
        assertEquals(provider.getLogic().getActivePatternSlots(), connected.getActivePatternSlots());
    }

    @Test
    void craftingTerminalRequiresARealNineSlotGrid() {
        var crafting = new CraftingTerminalPart(AEParts.CRAFTING_TERMINAL.item());
        checkPart(part(crafting, ITerminalHost.class, ISegmentedInventory.class),
            GuiIds.GuiKey.CRAFTING_TERMINAL, ContainerCraftingTerm.class);
        var shortGrid = new CraftingTerminalPart(AEParts.CRAFTING_TERMINAL.item()) {
            @Override
            public InternalInventory getSubInventory(ResourceLocation id) {
                return new AppEngInternalInventory(8);
            }
        };
        assertNull(openPart(shortGrid, GuiIds.GuiKey.CRAFTING_TERMINAL));
    }

    @Test
    void blockInterfaceCanUseTheSameContainerWithoutBeingATileInterface() {
        class CustomInterface extends TileEntity implements InterfaceLogicHost {
            private final TileInterface delegate = new TileInterface();

            @Override
            public TileEntity getTileEntity() {
                return this;
            }

            @Override
            public InterfaceLogic getInterfaceLogic() {
                return delegate.getInterfaceLogic();
            }

            @Override
            public void saveChanges() {}

            @Override
            public ItemStack getMainContainerIcon() {
                return ItemStack.EMPTY;
            }
        }
        var host = new CustomInterface();
        var container = assertInstanceOf(ContainerInterface.class, openTile(host, GuiIds.GuiKey.INTERFACE));
        assertSame(host, container.getTarget());
        assertSame(host, container.getLocator().locate(player, InterfaceLogicHost.class));
        assertNull(openTile(host, GuiIds.GuiKey.PATTERN_PROVIDER));
    }

    @Test
    void workbenchPartsUseTheSameRestrictionRulesAsBlocks() {
        var workbench = new TileCellWorkbench();
        var part = part(workbench, ICellWorkbenchHost.class);
        checkPart(part, GuiIds.GuiKey.CELL_WORKBENCH, ContainerCellWorkbench.class);
        assertNull(openPart(part, GuiIds.GuiKey.CELL_RESTRICTION));
        workbench.getSubInventory(ISegmentedInventory.CELLS).setItemDirect(0, AEItems.FLUID_CELL_1K.stack());
        checkPart(part, GuiIds.GuiKey.CELL_RESTRICTION, ContainerCellRestriction.class);
    }

    @Test
    void restrictionEntryAndWritesRequireALiveStorageCell() {
        var host = new TileCellWorkbench() {
            @Override
            public void saveChanges() {}
        };
        var source = new AEBaseContainer(player.inventory, host) {};
        var cells = host.getSubInventory(ISegmentedInventory.CELLS);
        assertFalse(requests(source, GuiIds.GuiKey.CELL_RESTRICTION, ICellWorkbenchHost.class));
        assertNull(openTile(host, GuiIds.GuiKey.CELL_RESTRICTION));
        var stack = AEItems.ITEM_CELL_1K.stack();
        cells.setItemDirect(0, stack);
        assertTrue(requests(source, GuiIds.GuiKey.CELL_RESTRICTION, ICellWorkbenchHost.class));
        var editor = assertInstanceOf(ContainerCellRestriction.class, openTile(host, GuiIds.GuiKey.CELL_RESTRICTION));
        assertFalse(requests(editor, GuiIds.GuiKey.CELL_RESTRICTION, ICellWorkbenchHost.class));
        editor.setRestriction(256, 2);
        assertTrue(AEItems.ITEM_CELL_1K.item().hasCellRestriction(stack));
        cells.setItemDirect(0, new ItemStack(Items.APPLE));
        assertFalse(requests(source, GuiIds.GuiKey.CELL_RESTRICTION, ICellWorkbenchHost.class));
        editor.releaseRestriction();
        assertTrue(AEItems.ITEM_CELL_1K.item().hasCellRestriction(stack));
        cells.setItemDirect(0, stack);
        editor.releaseRestriction();
        assertFalse(AEItems.ITEM_CELL_1K.item().hasCellRestriction(stack));
    }

    @Test
    void dynamicTerminalsRequireBothALiveLinkAndAnActiveNodeForCraftingStatus() {
        var host = new ItemTerminalPart(AEParts.TERMINAL.item()) {
            boolean linked = true;
            boolean active = true;
            IGridNode node = (IGridNode) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{IGridNode.class}, (proxy, method, args) -> {
                    if (method.getName().equals("isActive")) return active;
                    throw new AssertionError(method);
                });

            @Override
            public ILinkStatus getLinkStatus() {
                return linked ? ILinkStatus.ofConnected() : ILinkStatus.ofDisconnected();
            }

            @Override
            public IGridNode getActionableNode() {
                return node;
            }
        };
        var source = new ContainerMEStorage(GuiIds.GuiKey.WIRELESS_TERMINAL_DYNAMIC, player.inventory, host);
        assertTrue(requests(source, GuiIds.GuiKey.CRAFTING_STATUS, ITerminalHost.class));
        host.linked = false;
        assertFalse(requests(source, GuiIds.GuiKey.CRAFTING_STATUS, ITerminalHost.class));
        host.linked = true;
        host.active = false;
        assertFalse(requests(source, GuiIds.GuiKey.CRAFTING_STATUS, ITerminalHost.class));
        host.node = null;
        assertFalse(requests(source, GuiIds.GuiKey.CRAFTING_STATUS, ITerminalHost.class));
    }

    private boolean requests(AEBaseContainer source, GuiIds.GuiKey key, Class<?> expectedType) {
        class RecordingLocator implements GuiHostLocator {
            boolean requested;

            @Override
            public <T> T locate(EntityPlayer player, Class<T> hostInterface) {
                assertSame(expectedType, hostInterface);
                requested = true;
                return null;
            }
        }
        var locator = new RecordingLocator();
        source.setLocator(locator);
        player.openContainer = source;
        SwitchGuisPacket.openSubGui(key).handleServer(player);
        return locator.requested;
    }

    private IPart part(Object delegate, Class<?>... contracts) {
        var interfaces = new Class<?>[contracts.length + 1];
        interfaces[0] = IPart.class;
        System.arraycopy(contracts, 0, interfaces, 1, contracts.length);
        return (IPart) Proxy.newProxyInstance(IPart.class.getClassLoader(), interfaces, (proxy, method, args) -> {
            if (method.getName().equals("getTileEntity")) return world.tile;
            if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
            return method.invoke(delegate, args);
        });
    }

    private void checkPart(IPart part, GuiIds.GuiKey key, Class<? extends AEBaseContainer> expected) {
        var container = assertInstanceOf(expected, openPart(part, key));
        assertTrue(container.isReturnedFromSubScreen());
        assertSame(part, container.getTarget());
        assertSame(part, container.getLocator().locate(player, IPart.class));
        assertTrue(container.canInteractWith(player));
        world.tile = null;
        assertFalse(container.canInteractWith(player));
    }

    private Object openPart(IPart part, GuiIds.GuiKey key) {
        world.tile = new TileCableBus() {
            @Override
            public IPart getPart(EnumFacing side) {
                return side == EnumFacing.SOUTH ? part : null;
            }
        };
        world.tile.setWorld(world);
        world.tile.setPos(POS);
        long pos = POS.toLong();
        return new AEGuiHandler().getServerGuiElement(GuiIds.getPositionedGuiId(key, true), player, world,
            (int) (pos >>> 32), EnumFacing.SOUTH.ordinal(), (int) pos);
    }

    private Object openTile(TileEntity tile, GuiIds.GuiKey key) {
        world.tile = tile;
        tile.setWorld(world);
        tile.setPos(POS);
        return new AEGuiHandler().getServerGuiElement(key.getGuiId(), player, world, POS.getX(), POS.getY(), POS.getZ());
    }

    @Test
    void customInterfaceAndProviderReturnToTheInstalledSide() {
        var machine = part(new InterfacePart(AEParts.INTERFACE.item()), InterfaceLogicHost.class);
        openPart(machine, GuiIds.GuiKey.INTERFACE);
        var host = (InterfaceLogicHost) machine;
        host.returnToMainContainer(player, new ContainerPriority(player.inventory, host));
        var iface = assertInstanceOf(ContainerInterface.class, player.openContainer);
        assertSame(machine, iface.getTarget());
        assertTrue(iface.isReturnedFromSubScreen());

        var provider = part(new PatternProviderPart(AEParts.PATTERN_PROVIDER.item()), PatternProviderLogicHost.class);
        openPart(provider, GuiIds.GuiKey.PATTERN_PROVIDER);
        var providerHost = (PatternProviderLogicHost) provider;
        providerHost.returnToMainContainer(player, new ContainerPriority(player.inventory, providerHost));
        var returned = assertInstanceOf(ContainerPatternProvider.class, player.openContainer);
        assertSame(provider, returned.getTarget());
        assertTrue(returned.isReturnedFromSubScreen());
    }

    @Test
    void priorityPagePreservesRemoteReturnOnlyForTheSameProvider() {
        var terminal = new ContainerPEATerm(player.inventory, new PEATerminalPart(AEParts.PEA_TERMINAL.item()));
        var provider = new TilePatternProvider();
        provider.setWorld(world);
        provider.setPos(POS);
        world.tile = provider;
        player.openContainer = terminal;
        PatternContainerGuiReturnContext.openFromPatternAccessTerminal(player, terminal,
            () -> provider.openTerminalPatternContainerGui(player));
        var remote = assertInstanceOf(ContainerPatternProvider.class, player.openContainer);
        assertTrue(remote.canInteractWith(player));
        var priority = new ContainerPriority(player.inventory, provider);
        priority.setReturnToContainerOverride(remote);
        player.openContainer = priority;
        assertTrue(priority.canInteractWith(player));
        world.loaded = false;
        assertFalse(priority.canInteractWith(player));
        world.loaded = true;
        SwitchGuisPacket.returnToParentGui().handleServer(player);
        var reopened = assertInstanceOf(ContainerPatternProvider.class, player.openContainer);
        assertTrue(reopened.canInteractWith(player));
        assertTrue(reopened.hasExternalGuiReturn());
        assertSame(terminal, reopened.getReturnToContainerOverride());

        var other = new TilePatternProvider();
        other.setWorld(world);
        other.setPos(POS.east());
        var unrelated = new ContainerPriority(player.inventory, other);
        unrelated.setReturnToContainerOverride(remote);
        assertFalse(unrelated.canInteractWith(player));
    }

    @Test
    void bothTerminalsCanOpenRemoteProvidersAndAssemblers() throws Exception {
        var pat = new ContainerPatternAccessTerm(player.inventory, new PatternAccessTerminalPart(AEParts.PATTERN_ACCESS_TERMINAL.item()));
        var peat = new ContainerPEATerm(player.inventory, new PEATerminalPart(AEParts.PEA_TERMINAL.item()));
        checkRemote(pat, new TilePatternProvider());
        checkRemote(peat, new TilePatternProvider());
        checkRemote(pat, new TileMolecularAssembler());
        checkRemote(peat, new TileMolecularAssembler());
    }

    @Test
    void previousScreenAloneDoesNotGrantRemoteAccess() throws Exception {
        player.openContainer = HeightTestWorld.allocate(ContainerPatternAccessTerm.class);
        var provider = new TilePatternProvider();
        provider.setWorld(world);
        provider.setPos(new BlockPos(32, 0, 0));
        var container = new ContainerPatternProvider(player.inventory, provider);
        assertFalse(container.canInteractWith(player));
        player.posX = 32;
        assertTrue(container.canInteractWith(player));
    }

    private <C extends AEBaseContainer & IPatternAccess> void checkRemote(C source, TileEntity target) throws Exception {
        player.openContainer = source;
        target.setWorld(world);
        target.setPos(new BlockPos(32, 0, 0));
        PatternContainerGuiReturnContext.openFromPatternAccessTerminal(player, source, () -> {
            var container = target instanceof TilePatternProvider provider
                ? new ContainerPatternProvider(player.inventory, provider)
                : new ContainerMolecularAssembler(player.inventory, (TileMolecularAssembler) target);
            player.openContainer = PatternContainerGuiReturnContext.initializeContainer(container);
        });
        var remote = (AEBaseContainer) player.openContainer;
        assertSame(source, remote.getReturnToContainerOverride());
        assertTrue(remote.canInteractWith(player));
        world.loaded = false;
        assertFalse(remote.canInteractWith(player));
        world.loaded = true;
        target.setWorld(HeightTestWorld.allocate(TestWorld.class));
        assertFalse(remote.canInteractWith(player));
    }

    private static final class TestPlayer extends EntityPlayerMP {
        private TestPlayer() {
            super(null, null, null, null);
        }

        @Override
        public boolean isSneaking() {
            return false;
        }

        @Override
        public void openGui(Object mod, int guiId, World world, int x, int y, int z) {
            openContainer = (Container) new AEGuiHandler().getServerGuiElement(guiId, this, world, x, y, z);
        }
    }

    private static final class TestWorld extends WorldServer {
        boolean loaded;
        TileEntity tile;

        private TestWorld() {
            super(null, null, null, 0, null);
        }

        @Override
        public TileEntity getTileEntity(BlockPos pos) {
            return POS.equals(pos) ? tile : null;
        }

        @Override
        public long getTotalWorldTime() {
            return 0;
        }

        @Override
        public boolean isBlockLoaded(BlockPos pos) {
            return loaded;
        }
    }
}
