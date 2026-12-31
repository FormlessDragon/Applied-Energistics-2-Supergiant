package ae2.container.me.patternaccess;

import ae2.api.config.ShowPatternProviders;
import ae2.api.crafting.EncodedPatternItemBuilder;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.inventories.InternalInventory;
import ae2.api.inventories.VersionedInternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IManagedGridNode;
import ae2.api.networking.storage.IStorageService;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.storage.ILinkStatus;
import ae2.api.upgrades.Upgrades;
import ae2.container.me.patternencode.PatternProviderUploadService;
import ae2.core.definitions.AEItems;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.IPatternTerminalGuiHost;
import ae2.helpers.InventoryAction;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.helpers.patternprovider.PatternInventory;
import ae2.helpers.patternprovider.PatternProviderLogic;
import ae2.helpers.patternprovider.PatternProviderLogicHost;
import ae2.me.service.ActivePatternProviderDirectory;
import ae2.me.service.CraftingService;
import ae2.tile.crafting.TileMolecularAssembler;
import ae2.util.HeightTestWorld;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.CombinedInternalInventory;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLists;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.entity.player.PlayerCapabilities;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryBasic;
import net.minecraft.inventory.Slot;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagInt;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatternAccessTransferTest implements PatternAccessSession.PlayerHandAccess {
    private static AutoCloseable bootstrap;
    private World level;
    private IGrid grid;
    private ActivePatternProviderDirectory directory;
    private CraftingService crafting;
    private PatternAccessSession<ContainerPatternAccessTerm> session;
    private EntityPlayerMP player;
    private Slot source;
    private ItemStack carried = ItemStack.EMPTY;
    private Item craftingItem;
    private Item processingItem;
    private int decodes;
    private int packets;
    private boolean connected = true;
    private ShowPatternProviders mode = ShowPatternProviders.VISIBLE;

    @BeforeAll
    static void start() throws Exception {
        bootstrap = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void stop() throws Exception {
        bootstrap.close();
    }

    @BeforeEach
    void setup() throws Exception {
        level = HeightTestWorld.allocate(WorldServer.class);
        player = HeightTestWorld.allocate(EntityPlayerMP.class);
        player.world = level;
        player.capabilities = new PlayerCapabilities();
        player.inventory = new InventoryPlayer(player);
        source = new Slot(new InventoryBasic("source", false, 1), 0, 0, 0);
        grid = proxy(IGrid.class, (_, method, args) -> switch (method.getName()) {
            case "getService" -> args[0] == ActivePatternProviderDirectory.class ? directory : null;
            case "getCraftingService" -> crafting;
            case "getActiveMachines", "getMachineClasses" -> throw new AssertionError("Rescanned the grid");
            default -> null;
        });
        directory = new ActivePatternProviderDirectory(grid);
        crafting = new CraftingService(grid, proxy(IStorageService.class, (_, _, _) -> null), null);
        session = new PatternAccessSession<>(() -> connected ? grid : null, () -> mode, () -> level,
            slot -> slot == source, _ -> packets++, this, HeightTestWorld.allocate(ContainerPatternAccessTerm.class));
        craftingItem = PatternDetailsHelper.encodedPatternItemBuilder((key, world) -> {
            decodes++;
            return proxy(IAssemblerPattern.class, (_, method, _) -> method.getName().equals("getDefinition") ? key : null);
        }).build();
        processingItem = PatternDetailsHelper.encodedPatternItemBuilder((key, world) -> {
            decodes++;
            return new AEProcessingPattern(key);
        }).itemProperties(new EncodedPatternItemBuilder.Properties().stacksTo(64)).build();
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private IManagedGridNode managedNode() {
        return proxy(IManagedGridNode.class, (node, method, _) -> switch (method.getName()) {
            case "isOnline", "isActive" -> true;
            case "hasGridBooted" -> false;
            case "getGrid" -> grid;
            default -> method.getReturnType() == IManagedGridNode.class ? node : null;
        });
    }

    private ItemStack pattern(Item item, int id) {
        var stack = new ItemStack(item);
        if (item == processingItem) {
            AEProcessingPattern.encode(stack, List.of(new GenericStack(AEItemKey.of(Items.APPLE), 2)),
                List.of(new GenericStack(AEItemKey.of(Items.CARROT), 1)));
        }
        stack.setTagInfo("id", new NBTTagInt(id));
        return stack;
    }

    private long id(PatternContainer host) throws Exception {
        var field = PatternAccessSession.class.getDeclaredField("diList");
        field.setAccessible(true);
        var tracker = ((Reference2ObjectMap<?, ?>) field.get(session)).get(host);
        var id = tracker.getClass().getDeclaredField("serverId");
        id.setAccessible(true);
        return id.getLong(tracker);
    }

    private void quick(long[] ids, long... slots) {
        session.quickMovePattern(player, source, LongArrayList.wrap(ids), LongArrayList.wrap(slots));
    }

    @Override
    public ItemStack getCarried() {
        return carried;
    }

    @Override
    public void setCarried(ItemStack stack) {
        carried = stack;
    }

    private final class Assembler extends TileMolecularAssembler {
        @Override
        protected IManagedGridNode createMainNode() {
            return managedNode();
        }

        @Override
        public void saveChanges() {
        }

        @Override
        public int getActivePatternSlots() {
            return 36;
        }
    }

    private final class Host implements PatternContainer {
        private final IGridNode node;
        private final int order;
        private final PatternProviderLogic provider;
        private final Assembler assembler;
        private InternalInventory inventory;
        private String group = "test";
        private boolean online = true;
        private boolean visible = true;
        private boolean readOnly;
        private boolean transientView;
        private int viewRequests;
        private int saves;

        Host(int order, boolean crafting) {
            this.order = order;
            if (crafting) {
                assembler = new Assembler();
                assembler.setWorld(level);
                inventory = assembler.getTerminalPatternInventory();
                provider = null;
            } else {
                var tile = new TileEntity() {};
                tile.setWorld(level);
                var host = proxy(PatternProviderLogicHost.class, (_, method, _) -> switch (method.getName()) {
                    case "getTileEntity" -> tile;
                    case "saveChanges" -> {
                        saves++;
                        yield null;
                    }
                    default -> null;
                });
                provider = new PatternProviderLogic(managedNode(), host, Items.STICK, 9);
                inventory = provider.getTerminalPatternInv();
                assembler = null;
            }
            node = proxy(IGridNode.class, (_, method, _) -> switch (method.getName()) {
                case "getOwner" -> this;
                case "isOnline", "isActive" -> online;
                default -> null;
            });
            directory.addNode(node, null);
        }

        @Override
        public IGrid getGrid() {
            return grid;
        }

        @Override
        public long getTerminalSortOrder() {
            return order;
        }

        @Override
        public boolean isVisibleInTerminal() {
            return visible;
        }

        @Override
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public boolean isAssemblerPatternContainer() {
            return assembler != null;
        }

        @Override
        public InternalInventory getTerminalPatternInventory() {
            if (transientView) {
                viewRequests++;
                return new CombinedInternalInventory(inventory);
            }
            return inventory;
        }

        @Override
        public boolean containsPattern(AEItemKey pattern) {
            return assembler != null ? assembler.containsPattern(pattern) : provider.containsPattern(pattern);
        }

        @Override
        public PatternContainerGroup getTerminalGroup() {
            return new PatternContainerGroup(null, new TextComponentString(group), List.of());
        }
    }

    @Test
    void aTransientDecodeFailureIsRetriedWhenTheProviderComesOnline() {
        var host = new Host(0, false);
        processingItem = PatternDetailsHelper.encodedPatternItemBuilder((key, world) -> {
            if (++decodes == 1) return null;
            return new AEProcessingPattern(key);
        }).build();
        host.inventory.setItemDirect(0, pattern(processingItem, 1));
        assertFalse(host.inventory.getStackInSlot(0).isEmpty());
        assertTrue(host.provider.getAvailablePatterns().isEmpty());
        assertEquals(1, decodes);
        host.provider.onMainNodeStateChanged();
        var recovered = host.provider.getAvailablePatterns().getFirst();
        host.provider.updatePatterns();
        assertSame(recovered, host.provider.getAvailablePatterns().getFirst());
        assertEquals(2, decodes);
    }

    @Test
    void rebuildRetriesFailedAssemblerSlotsWithoutReparsingValidNeighbors() {
        var host = new Host(0, true);
        craftingItem = PatternDetailsHelper.encodedPatternItemBuilder((key, world) -> {
            if (++decodes == 2) throw new IllegalStateException("not ready");
            return proxy(IAssemblerPattern.class, (_, method, _) -> method.getName().equals("getDefinition") ? key : null);
        }).build();
        host.inventory.setItemDirect(0, pattern(craftingItem, 0));
        var valid = host.assembler.getAvailablePatterns().getFirst();
        host.inventory.setItemDirect(1, pattern(craftingItem, 1));
        assertEquals(1, host.assembler.getAvailablePatterns().size());
        host.inventory.setItemDirect(2, pattern(craftingItem, 2));
        assertEquals(3, host.assembler.getAvailablePatterns().size());
        assertSame(valid, host.assembler.getAvailablePatterns().getFirst());
        assertEquals(4, decodes);
    }

    @Test
    void fullAssemblersDoNotDecodeAndTheFirstFreeSlotWins() {
        var full = new Host(0, true);
        var target = new Host(1, true);
        var next = new Host(2, true);
        crafting.batchPatternChanges(() -> {
            for (int i = 0; i < 36; i++) full.inventory.setItemDirect(i, pattern(craftingItem, i));
            target.inventory.setItemDirect(0, pattern(craftingItem, 36));
            return null;
        });
        var old = target.assembler.getAvailablePatterns().getFirst();
        session.updateProviderVisibility();
        var stack = pattern(craftingItem, 37);
        source.putStack(stack.copy());
        packets = decodes = 0;
        session.quickMovePattern(player, source, LongLists.emptyList(), LongLists.emptyList());
        session.updateProviderVisibility();
        assertEquals(1, decodes);
        assertEquals(1, packets);
        assertTrue(source.getStack().isEmpty());
        assertTrue(ItemStack.areItemStacksEqual(stack, target.inventory.getStackInSlot(1)));
        assertSame(old, target.assembler.getAvailablePatterns().getFirst());
        assertTrue(next.inventory.isEmpty());

        source.putStack(stack.copy());
        session.quickMovePattern(player, source, LongLists.emptyList(), LongLists.emptyList());
        assertTrue(next.containsPattern(AEItemKey.of(stack)));
        assertTrue(target.inventory.getStackInSlot(2).isEmpty());
        source.putStack(stack.copy());
        session.quickMovePattern(player, source, LongLists.emptyList(), LongLists.emptyList());
        assertEquals(1, source.getStack().getCount());
    }

    @Test
    void processingValidatesTheGroupBeforeWritingAndKeepsPacketOrder() throws Exception {
        var a = new Host(1, false);
        var b = new Host(2, false);
        var other = new Host(3, false);
        other.group = "other";
        a.inventory.setItemDirect(0, pattern(processingItem, 0));
        var original = a.provider.getAvailablePatterns().getFirst();
        session.updateProviderVisibility();
        long first = id(a), second = id(b);
        var stack = pattern(processingItem, 1);
        stack.setCount(3);
        source.putStack(stack);
        quick(new long[]{first, id(other)}, 1, 0);
        assertEquals(3, source.getStack().getCount());
        assertTrue(a.inventory.getStackInSlot(1).isEmpty());
        assertTrue(other.inventory.isEmpty());

        packets = decodes = 0;
        quick(new long[]{first, first, first, first, second, first}, -1, 0, 9, 5, 3, 1);
        assertEquals(1, source.getStack().getCount());
        assertEquals(1, a.inventory.getStackInSlot(5).getCount());
        assertEquals(1, b.inventory.getStackInSlot(3).getCount());
        assertTrue(a.inventory.getStackInSlot(1).isEmpty());
        assertSame(original, a.provider.getAvailablePatterns().getFirst());
        session.updateProviderVisibility();
        assertEquals(2, packets);
        assertEquals(1, decodes);
        quick(new long[]{first, second}, 2, 2);
        assertEquals(1, source.getStack().getCount());
        assertEquals(2, a.provider.getAvailablePatterns().size());
    }

    @Test
    void transientViewsKeepTheSameRowsAndSupportTransfersWithoutResendingTheDirectory() throws Exception {
        var host = new Host(0, false);
        host.transientView = true;
        var other = new Host(1, false);
        host.inventory.setItemDirect(0, pattern(processingItem, 1));
        session.updateProviderVisibility();
        long first = id(host);
        long second = id(other);
        assertEquals(1, host.viewRequests);
        packets = decodes = 0;
        for (int tick = 0; tick < 20; tick++) session.updateProviderVisibility();
        assertEquals(3, host.viewRequests);
        assertEquals(0, packets);
        assertEquals(0, decodes);
        assertEquals(first, id(host));
        assertEquals(second, id(other));

        source.putStack(pattern(processingItem, 2));
        quick(new long[]{first, first}, 0, 1);
        assertEquals(4, host.viewRequests);
        assertTrue(source.getStack().isEmpty());
        assertFalse(host.inventory.getStackInSlot(1).isEmpty());
        session.updateProviderVisibility();
        assertEquals(1, packets);
        session.doAction(player, InventoryAction.PICKUP_OR_SET_DOWN, 1, first);
        assertEquals(5, host.viewRequests);
        assertFalse(carried.isEmpty());
        assertTrue(host.inventory.getStackInSlot(1).isEmpty());
        session.updateProviderVisibility();
        assertEquals(2, packets);
        assertEquals(first, id(host));
    }

    @Test
    void equalVersionsOnDifferentViewsDoNotHideAChangedPattern() throws Exception {
        class View extends AppEngInternalInventory implements VersionedInternalInventory {
            View(int patternId) {
                super(1);
                setItemDirect(0, pattern(processingItem, patternId));
            }

            @Override
            public long getContentsVersion() {
                return 1;
            }
        }

        var host = new Host(0, false);
        host.inventory = new View(1);
        session.updateProviderVisibility();
        long first = id(host);
        packets = decodes = 0;
        host.inventory = new View(2);
        for (int tick = 0; tick < 10; tick++) session.updateProviderVisibility();
        assertEquals(1, packets);
        assertEquals(1, decodes);
        assertEquals(first, id(host));
        host.inventory = new View(2);
        for (int tick = 0; tick < 10; tick++) session.updateProviderVisibility();
        assertEquals(1, packets);
        assertEquals(1, decodes);
    }

    @Test
    void transientAssemblerViewIsSharedByNotFullFilteringAndTheTransfer() {
        var host = new Host(0, true);
        host.transientView = true;
        mode = ShowPatternProviders.NOT_FULL;
        session.updateProviderVisibility();
        assertEquals(1, host.viewRequests);
        source.putStack(pattern(craftingItem, 1));
        quick(new long[0]);
        assertTrue(source.getStack().isEmpty());
        assertEquals(2, host.viewRequests);
        assertFalse(host.inventory.getStackInSlot(0).isEmpty());
    }

    @Test
    void transientViewsRebindToLiveSlotsButRejectChangedCapacityAndDetachedProviders() throws Exception {
        var host = new Host(0, false);
        host.transientView = true;
        session.updateProviderVisibility();
        long first = id(host);
        var old = host.inventory;
        host.inventory = new AppEngInternalInventory(old.size());
        source.putStack(pattern(processingItem, 1));
        quick(new long[]{first}, 0);
        assertTrue(old.isEmpty());
        assertTrue(source.getStack().isEmpty());
        assertFalse(host.inventory.getStackInSlot(0).isEmpty());
        host.inventory = new AppEngInternalInventory(2);
        source.putStack(pattern(processingItem, 2));
        quick(new long[]{first}, 0);
        assertFalse(source.getStack().isEmpty());
        assertTrue(host.inventory.isEmpty());
        packets = 0;
        session.updateProviderVisibility();
        assertEquals(1, packets);
        directory.removeNode(host.node);
        quick(new long[]{id(host)}, 0);
        assertFalse(source.getStack().isEmpty());
        assertTrue(host.inventory.isEmpty());
        session.updateProviderVisibility();
        assertEquals(2, packets);
    }

    @Test
    void inactiveHiddenReadOnlyAndReplacedInventoriesRejectStaleClicks() throws Exception {
        var target = new Host(0, false);
        session.updateProviderVisibility();
        long id = id(target);
        source.putStack(pattern(processingItem, 1));
        target.readOnly = true;
        quick(new long[]{id}, 0);
        target.readOnly = false;
        target.visible = false;
        quick(new long[]{id}, 0);
        target.visible = true;
        target.online = false;
        directory.onNodeStateChanged(target.node);
        quick(new long[]{id}, 0);
        target.online = true;
        directory.onNodeStateChanged(target.node);
        connected = false;
        quick(new long[]{id}, 0);
        connected = true;
        var original = target.inventory;
        target.inventory = new AppEngInternalInventory(9);
        quick(new long[]{id}, 0);
        assertTrue(original.isEmpty());
        assertTrue(target.inventory.isEmpty());
        assertFalse(source.getStack().isEmpty());
        target.inventory = original;
        target.visible = false;
        mode = ShowPatternProviders.HIDDEN;
        session.updateProviderVisibility();
        quick(new long[]{id(target)}, 0);
        assertTrue(source.getStack().isEmpty());
        assertFalse(original.isEmpty());
    }

    @Test
    void rejectedSwapsDoNotChangeTheIndexOrConsumeTheHand() throws Exception {
        var target = new Host(0, false);
        var a = pattern(processingItem, 1);
        var b = pattern(processingItem, 2);
        target.inventory.setItemDirect(0, a);
        target.inventory.setItemDirect(1, b);
        session.updateProviderVisibility();
        long id = id(target);
        long version = ((VersionedInternalInventory) target.inventory).getContentsVersion();
        target.saves = 0;
        for (var rejected : new ItemStack[]{b.copy(), pattern(craftingItem, 2), new ItemStack(Items.APPLE)}) {
            carried = rejected;
            session.doAction(player, InventoryAction.PICKUP_OR_SET_DOWN, 0, id);
            assertSame(rejected, carried);
            assertSame(a, target.inventory.getStackInSlot(0));
        }
        assertEquals(0, target.saves);
        assertEquals(version, ((VersionedInternalInventory) target.inventory).getContentsVersion());

        var c = pattern(processingItem, 3);
        carried = c;
        decodes = 0;
        session.doAction(player, InventoryAction.PICKUP_OR_SET_DOWN, 0, id);
        assertTrue(ItemStack.areItemStacksEqual(a, carried));
        assertEquals(1, target.saves);
        assertEquals(1, decodes);
        assertTrue(target.containsPattern(AEItemKey.of(c)));
        assertFalse(target.containsPattern(AEItemKey.of(a)));
        assertTrue(target.inventory.isItemValid(0, c));
        assertFalse(target.inventory.isItemValid(1, c));
    }

    @Test
    void duplicateIndexFollowsPhysicalWritesDuringBatchAndKeepsLegacyDuplicates() {
        var host = new Host(0, false);
        var inv = host.inventory;
        var stack = pattern(processingItem, 1);
        crafting.batchPatternChanges(() -> {
            inv.setItemDirect(0, stack);
            assertFalse(inv.isItemValid(1, stack));
            assertTrue(inv.isItemValid(0, stack));
            inv.setItemDirect(1, stack.copy());
            assertFalse(inv.isItemValid(0, stack));
            inv.setItemDirect(0, ItemStack.EMPTY);
            assertTrue(inv.isItemValid(1, stack));
            assertFalse(inv.isItemValid(0, stack));
            inv.setItemDirect(1, ItemStack.EMPTY);
            assertTrue(inv.isItemValid(0, stack));
            inv.setItemDirect(2, stack);
            return null;
        });
        assertTrue(host.containsPattern(AEItemKey.of(stack)));
        assertEquals(1, host.provider.getAvailablePatterns().size());
    }

    @Test
    void manualPlacementAndRegionPickupOnlyTouchChangedSlots() throws Exception {
        var host = new Host(1, false);
        session.updateProviderVisibility();
        long id = id(host);
        carried = pattern(processingItem, 1);
        carried.setCount(3);
        session.doAction(player, InventoryAction.SPLIT_OR_PLACE_SINGLE, 2, id);
        session.doAction(player, InventoryAction.PICKUP_OR_SET_DOWN, 5, id);
        assertEquals(2, carried.getCount());
        assertTrue(host.inventory.getStackInSlot(5).isEmpty());
        assertEquals(1, host.inventory.getStackInSlot(2).getCount());
        carried = pattern(processingItem, 2);
        session.doAction(player, InventoryAction.PICKUP_OR_SET_DOWN, 4, id);
        assertTrue(carried.isEmpty());
        assertEquals(2, host.provider.getAvailablePatterns().size());

        host.saves = 0;
        long version = ((VersionedInternalInventory) host.inventory).getContentsVersion();
        session.doAction(player, InventoryAction.MOVE_REGION, 0, id);
        assertTrue(host.inventory.isEmpty());
        assertTrue(host.provider.getAvailablePatterns().isEmpty());
        assertEquals(2, host.saves);
        assertEquals(1, player.inventory.getStackInSlot(0).getCount());
        assertEquals(1, player.inventory.getStackInSlot(1).getCount());
        assertTrue(((VersionedInternalInventory) host.inventory).getContentsVersion() > version);
    }

    @Test
    void crossDimensionInsertionValidatesThePatternInTheTargetWorld() throws Exception {
        var host = new Host(0, true);
        var remoteWorld = HeightTestWorld.allocate(WorldServer.class);
        host.assembler.setWorld(remoteWorld);
        new Host(1, true).assembler.setWorld(remoteWorld);
        var local = PatternDetailsHelper.encodedPatternItemBuilder((key, world) -> {
            decodes++;
            return world == level ? proxy(IAssemblerPattern.class, (_, _, _) -> null) : null;
        }).build();
        session.updateProviderVisibility();
        source.putStack(new ItemStack(local));
        quick(new long[0]);
        assertEquals(2, decodes);
        assertTrue(host.inventory.isEmpty());
        assertFalse(source.getStack().isEmpty());
    }

    @Test
    void storedPatternsAreReusedForValidationPublicationSyncAndRemoteMapping() throws Exception {
        var host = new Host(0, false);
        var stack = pattern(processingItem, 1);
        AEProcessingPattern.encode(stack, List.of(new GenericStack(AEItemKey.of(Items.APPLE), 2)),
            List.of(new GenericStack(AEItemKey.of(Items.CARROT), 1)), "test:press");
        assertTrue(host.inventory.insertItem(2, stack, false).isEmpty());
        assertEquals(1, decodes);
        var saved = host.provider.getAvailablePatterns().getFirst();
        assertTrue(host.inventory.isItemValid(2, stack.copy()));
        assertFalse(host.inventory.isItemValid(3, stack.copy()));
        assertFalse(host.inventory.insertItem(2, stack, true).isEmpty());
        host.provider.updatePatterns();
        assertSame(saved, host.provider.getAvailablePatterns().getFirst());
        var remote = HeightTestWorld.allocate(WorldServer.class);
        assertEquals(List.of("test:press"), PatternProviderUploadService.collectProcessingPatternRecipeTypeUids(host, remote));
        session.updateProviderVisibility();
        host.group = "new name";
        for (int tick = 0; tick < 10; tick++) session.updateProviderVisibility();
        assertEquals(1, decodes);
    }

    @Test
    void existingNetworkDefinitionIsReusedWithoutInitializingTheIndexDuringAnEdit() throws Exception {
        var first = new Host(1, false);
        var other = new Host(2, false);
        var stack = AEItems.PROCESSING_PATTERN.stack();
        AEProcessingPattern.encode(stack, List.of(new GenericStack(AEItemKey.of(Items.APPLE), 2)),
            List.of(new GenericStack(AEItemKey.of(Items.CARROT), 1)), "test:press");
        var key = AEItemKey.of(stack);
        crafting.addGlobalCraftingProvider(first.provider);
        assertTrue(first.inventory.insertItem(0, stack, false).isEmpty());
        var saved = first.provider.getAvailablePatterns().getFirst();
        assertNull(crafting.findCachedPatternDefinition(key));
        assertSame(saved, crafting.findPatternDefinition(key));

        session.updateProviderVisibility();
        source.putStack(stack.copy());
        quick(new long[]{id(first), id(other)}, 1, 0);
        assertTrue(source.getStack().isEmpty());
        assertTrue(first.inventory.getStackInSlot(1).isEmpty());
        assertSame(saved, other.provider.getAvailablePatterns().getFirst());

        var distinct = stack.copy();
        distinct.setTagInfo("id", new NBTTagInt(17));
        assertTrue(other.inventory.insertItem(1, distinct, false).isEmpty());
        assertEquals(AEItemKey.of(distinct), other.provider.getAvailablePatterns().get(1).getDefinition());
    }

    @Test
    void decodedUploadChecksEncoderAgainAndReusesDetailsForTheAssembler() {
        var host = new Host(0, true);
        var stack = pattern(craftingItem, 1);
        var details = PatternDetailsHelper.decodePattern(stack, level);
        var transfer = PatternInventory.Transfer.fromDecoded(details, level);
        var prepared = PatternProviderUploadService.findUploadSlot(grid, host, transfer,
            (provider, pattern) -> provider == host && pattern == details && host.online);
        host.online = false;
        assertFalse(prepared.commit());
        assertTrue(host.inventory.isEmpty());
        host.online = true;
        var fresh = PatternProviderUploadService.findUploadSlot(grid, host, transfer,
            (provider, pattern) -> provider == host && pattern == details);
        assertTrue(fresh.commit());
        assertSame(details, host.assembler.getAvailablePatterns().getFirst());
        assertEquals(1, decodes);
    }

    @Test
    void processingCandidatesSimulationAndDescriptionShareOneViewPerLookup() {
        var host = new Host(0, false);
        host.transientView = true;
        var transfer = PatternInventory.Transfer.decode(pattern(processingItem, 1), level, grid);
        var scan = directory.beginScan();
        var providers = PatternProviderUploadService.processingTargets(grid, level, null, scan);
        assertEquals(List.of(host), providers);
        var prepared = PatternProviderUploadService.findUploadSlot(grid, host, transfer, scan, (_, _) -> true);
        assertEquals(host.inventory.size(), scan.describeActive(host).emptySlots());
        assertTrue(prepared.commit());
        assertEquals(1, host.viewRequests);

        var next = directory.beginScan();
        assertEquals(host.inventory.size() - 1, next.describeActive(host).emptySlots());
        assertEquals(2, host.viewRequests);
        directory.removeNode(host.node);
        assertNull(next.describeActive(host));
        directory.addNode(host.node, null);
        host.inventory = new AppEngInternalInventory(2);
        assertEquals(2, next.describeActive(host).emptySlots());
        assertEquals(3, host.viewRequests);
    }

    @Test
    void uploadReusesTransientInventoryButRechecksMembershipAndDuplicates() {
        var host = new Host(0, false);
        host.transientView = true;
        var terminal = proxy(IPatternTerminalGuiHost.class, (_, method, _) ->
            method.getName().equals("getLinkStatus") ? ILinkStatus.ofConnected() : null);
        var stack = pattern(processingItem, 1);
        var target = PatternProviderUploadService.prepareProcessingPatternUpload(player, terminal, grid, host, stack);
        assertTrue(target.ready());
        assertEquals(1, host.viewRequests);
        assertTrue(target.commit());
        assertEquals(1, host.viewRequests);
        assertTrue(host.containsPattern(AEItemKey.of(stack)));
        target.restoreTargetSlot();
        assertTrue(host.inventory.isEmpty());
        assertFalse(target.commit());

        var duplicate = PatternProviderUploadService.prepareProcessingPatternUpload(player, terminal, grid, host, stack);
        host.inventory.setItemDirect(1, stack);
        assertFalse(duplicate.commit());
        assertTrue(host.inventory.getStackInSlot(0).isEmpty());
        host.inventory.setItemDirect(1, ItemStack.EMPTY);

        var stale = PatternProviderUploadService.prepareProcessingPatternUpload(player, terminal, grid, host, stack);
        directory.removeNode(host.node);
        assertFalse(stale.commit());
        assertTrue(host.inventory.isEmpty());
    }

    @Test
    void uploadReusesThePreparedPatternAndNeverRollsBackAnotherInsertion() {
        var host = new Host(0, false);
        var terminal = proxy(IPatternTerminalGuiHost.class, (_, method, _) ->
            method.getName().equals("getLinkStatus") ? ILinkStatus.ofConnected() : null);
        var stack = pattern(processingItem, 1);
        var target = PatternProviderUploadService.prepareProcessingPatternUpload(player, terminal, grid, host, stack);
        assertTrue(target.ready());
        assertTrue(host.inventory.isEmpty());
        assertTrue(target.commit());
        assertTrue(host.containsPattern(AEItemKey.of(stack)));
        assertEquals(1, decodes);
        target.restoreTargetSlot();
        assertTrue(host.inventory.isEmpty());
        assertTrue(host.provider.getAvailablePatterns().isEmpty());

        var stale = PatternProviderUploadService.prepareProcessingPatternUpload(player, terminal, grid, host, stack);
        var replacement = pattern(processingItem, 2);
        host.inventory.setItemDirect(0, replacement);
        assertFalse(stale.commit());
        stale.restoreTargetSlot();
        assertSame(replacement, host.inventory.getStackInSlot(0));
        var readOnly = PatternProviderUploadService.prepareProcessingPatternUpload(player, terminal, grid, host, stack);
        host.readOnly = true;
        assertFalse(readOnly.commit());
        assertTrue(host.inventory.getStackInSlot(1).isEmpty());
    }

    @Test
    void batchWritesInvalidateCachedFreeSpaceImmediately() {
        var host = new Host(0, false);
        assertEquals(9, directory.getEmptySlots(host));
        crafting.batchPatternChanges(() -> {
            host.inventory.setItemDirect(0, pattern(processingItem, 1));
            assertEquals(8, directory.getEmptySlots(host));
            host.inventory.setItemDirect(0, ItemStack.EMPTY);
            assertEquals(9, directory.getEmptySlots(host));
            return null;
        });
        assertEquals(0, decodes);
    }

    @Test
    void foreignInventoriesKeepTheirOwnInsertionRules() throws Exception {
        var host = new Host(0, false);
        var inventory = new AppEngInternalInventory(null, 3, 1) {
            @Override
            public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                if (slot == 0) throw new AssertionError("Attempted to insert into an occupied slot");
                if (slot == 1) return stack;
                return super.insertItem(slot, stack, simulate);
            }
        };
        inventory.setItemDirect(0, pattern(processingItem, 0));
        host.inventory = inventory;
        session.updateProviderVisibility();
        long id = id(host);
        source.putStack(pattern(processingItem, 1));
        decodes = 0;
        quick(new long[]{id, id, id}, 0, 1, 2);
        assertEquals(1, decodes);
        assertTrue(inventory.getStackInSlot(1).isEmpty());
        assertFalse(inventory.getStackInSlot(2).isEmpty());
        assertTrue(source.getStack().isEmpty());
    }

    @Test
    void singlePickupOnStackableProviderKeepsTheOtherPatternsInTheSlot() throws Exception {
        var host = new Host(0, false);
        host.inventory = new AppEngInternalInventory(1);
        var stack = pattern(processingItem, 42);
        stack.setCount(3);
        host.inventory.setItemDirect(0, stack);
        session.updateProviderVisibility();
        session.doAction(player, InventoryAction.PICKUP_SINGLE, 0, id(host));
        assertEquals(1, player.inventory.getStackInSlot(0).getCount());
        assertEquals(2, host.inventory.getStackInSlot(0).getCount());
        session.doAction(player, InventoryAction.SHIFT_CLICK, 0, id(host));
        assertTrue(host.inventory.isEmpty());
        assertEquals(3, player.inventory.getStackInSlot(0).getCount());
    }

    @Test
    void providerUpgradeCountsFollowActualWritesAndNbtLoads() {
        var host = new Host(0, false);
        var upgrades = host.provider.getUpgrades();
        var card = new Item();
        Upgrades.add(card, upgrades.getUpgradableItem(), 1);
        assertEquals(0, upgrades.getInstalledUpgrades(card));
        upgrades.setItemDirect(0, new ItemStack(card));
        assertEquals(1, upgrades.getInstalledUpgrades(card));
        upgrades.setItemDirect(0, ItemStack.EMPTY);
        assertEquals(0, upgrades.getInstalledUpgrades(card));
        upgrades.setItemDirect(0, new ItemStack(card));
        assertEquals(1, upgrades.getInstalledUpgrades(card));
        var stored = new AppEngInternalInventory(1);
        stored.setItemDirect(0, new ItemStack(Items.PAPER));
        var data = new NBTTagCompound();
        stored.writeToNBT(data, "upgrades");
        upgrades.readFromNBT(data, "upgrades");
        assertEquals(0, upgrades.getInstalledUpgrades(card));
    }

    @Test
    void identicalWritesDoNotDecodeAgainAndRemovingAHostClearsItsSelection() throws Exception {
        var target = new Host(1, false);
        var stack = pattern(processingItem, 1);
        target.inventory.setItemDirect(0, stack);
        var original = target.provider.getAvailablePatterns().getFirst();
        session.updateProviderVisibility();
        long firstId = id(target);
        packets = decodes = 0;
        target.inventory.setItemDirect(0, stack.copy());
        target.inventory.setItemDirect(1, ItemStack.EMPTY);
        session.updateProviderVisibility();
        assertSame(original, target.provider.getAvailablePatterns().getFirst());
        assertEquals(0, packets);
        assertEquals(0, decodes);
        directory.removeNode(target.node);
        for (int tick = 0; tick < 10; tick++) session.updateProviderVisibility();
        assertEquals(1, packets);
        directory.addNode(target.node, null);
        for (int tick = 0; tick < 10; tick++) session.updateProviderVisibility();
        assertTrue(firstId != id(target));
        assertFalse(session.doAction(player, InventoryAction.SHIFT_CLICK, 0, firstId));
        assertFalse(target.inventory.getStackInSlot(0).isEmpty());
        assertEquals(0, decodes);
    }

    @Test
    void directoryRescanKeepsUnchangedTrackersAndDisconnectRevokesOldIds() throws Exception {
        var host = new Host(0, false);
        var another = new Host(1, false);
        session.updateProviderVisibility();
        long before = id(host);
        packets = 0;
        for (int tick = 0; tick < 20; tick++) session.updateProviderVisibility();
        assertEquals(0, packets);
        another.group = "renamed";
        for (int tick = 0; tick < 10; tick++) session.updateProviderVisibility();
        assertEquals(1, packets);
        assertEquals(before, id(host));
        connected = false;
        session.updateProviderVisibility();
        session.updateProviderVisibility();
        assertEquals(2, packets);
        connected = true;
        session.updateProviderVisibility();
        source.putStack(pattern(processingItem, 3));
        quick(new long[]{before}, 0);
        assertFalse(source.getStack().isEmpty());
        quick(new long[]{id(host)}, 0);
        assertTrue(source.getStack().isEmpty());
    }
}
