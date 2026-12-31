package ae2.api.implementations.items;

import ae2.api.config.Actionable;
import ae2.api.config.PowerMultiplier;
import ae2.api.implementations.guiobjects.DelegateItemUpgradeInventory;
import ae2.api.networking.IGridNode;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.storage.ILinkStatus;
import ae2.api.storage.MEStorage;
import ae2.api.upgrades.IUpgradeInventory;
import ae2.core.definitions.AEItems;
import ae2.core.gui.locator.BaublesItemLocator;
import ae2.core.gui.locator.InventoryItemLocator;
import ae2.core.gui.locator.ItemGuiHostLocator;
import ae2.helpers.WirelessTerminalActions;
import ae2.helpers.WirelessTerminalGuiHost;
import ae2.hooks.WirelessTerminalEventHandler;
import ae2.items.tools.powered.WirelessTerminalItem;
import ae2.items.tools.powered.WirelessTerminalMagnetMode;
import ae2.items.tools.powered.WirelessTerminalRegistry;
import ae2.items.tools.powered.WirelessTerminals;
import ae2.util.HeightTestWorld;
import baubles.api.cap.BaublesContainer;
import io.netty.buffer.Unpooled;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.entity.player.PlayerCapabilities;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.network.PacketBuffer;
import net.minecraft.stats.StatBase;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.event.entity.player.EntityItemPickupEvent;
import net.minecraftforge.fml.common.DummyModContainer;
import net.minecraftforge.fml.common.LoadController;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.ModMetadata;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static ae2.api.implementations.items.WirelessTerminalApi.findUsableWirelessTermOfPlayer;
import static ae2.items.tools.powered.WirelessTerminalMagnetMode.OFF;
import static ae2.items.tools.powered.WirelessTerminalMagnetMode.PICKUP_INVENTORY;
import static ae2.items.tools.powered.WirelessTerminalMagnetMode.PICKUP_ME;
import static ae2.items.tools.powered.WirelessTerminalMagnetMode.PICKUP_ME_NO_MAGNET;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class WirelessTerminalPickupTest {
    private static AutoCloseable bootstrap;
    private static Field mods, controller;
    private static Object previousMods, previousController;
    private static WirelessTerminalDefinition definition;
    private static WirelessTerminalItem terminal;
    private Player player;
    private Inventory inventory;

    @BeforeAll
    static void setup() throws Exception {
        bootstrap = HeightTestWorld.bootstrap();
        mods = field(Loader.class, "namedMods");
        controller = field(Loader.class, "modController");
        previousMods = mods.get(Loader.instance());
        previousController = controller.get(Loader.instance());
        mods.set(Loader.instance(), Map.of());
        controller.set(Loader.instance(), new LoadController(Loader.instance()));

        // Register only this fixture. Running the full registration event would permanently freeze it.
        terminal = AEItems.WIRELESS_TERMINAL.item();
        assertNull(WirelessTerminalRegistry.ofItem(terminal));
        definition = new WirelessTerminalDefinition("test_pickup", terminal, (_, _, _, _, _) -> false,
            ItemStack::new, (item, selected, player, locator, _) -> new Host(item, selected, player, locator),
            (_, _, _) -> null, (_, _, _) -> null, "test_pickup", 1);
        WirelessTerminalRegistry.register(definition);
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @AfterAll
    static void restore() throws Exception {
        WirelessTerminalApi.clear(Player.ID);
        if (definition != null) {
            ((Map<?, ?>) field(WirelessTerminalRegistry.class, "BY_ID").get(null)).remove(definition.id());
            ((Map<?, ?>) field(WirelessTerminalRegistry.class, "BY_ITEM").get(null)).remove(terminal);
            terminal.setWirelessTerminalDefinition(null);
        }
        mods.set(Loader.instance(), previousMods);
        controller.set(Loader.instance(), previousController);
        bootstrap.close();
    }

    @BeforeEach
    void reset() throws Exception {
        WirelessTerminalApi.clear(Player.ID);
        mods.set(Loader.instance(), Map.of());
        player = HeightTestWorld.allocate(Player.class);
        player.world = HeightTestWorld.allocate(TestWorld.class);
        player.capabilities = new PlayerCapabilities();
        inventory = new Inventory(player);
        player.inventory = inventory;
        player.baubles = new Baubles();
        player.connected = player.active = player.hasCard = true;
        player.energy = 64;
        player.capacity = 64;
    }

    private static void enableBaubles() throws Exception {
        var metadata = new ModMetadata();
        metadata.modId = "baubles";
        mods.set(Loader.instance(), Map.of("baubles", new DummyModContainer(metadata)));
    }

    private static ItemStack terminal(WirelessTerminalMagnetMode mode) {
        var stack = new ItemStack(terminal);
        WirelessTerminals.setMagnetMode(stack, terminal, mode);
        return stack;
    }

    private static EntityItem apples(int count) {
        return new EntityItem(null, 0, 0, 0, new ItemStack(Items.APPLE, count));
    }

    @Test
    void missesReadEachLiveSlotOnceAndNeverCallThePredicate() throws Exception {
        inventory.setInventorySlotContents(5, new ItemStack(Items.APPLE));
        inventory.setInventorySlotContents(6, new ItemStack(AEItems.WIRELESS_UNIVERSAL_TERMINAL.item()));
        for (int slot : new int[]{-1, inventory.getSizeInventory(), Integer.MAX_VALUE}) {
            assertNull(findUsableWirelessTermOfPlayer(player, _ -> fail(), slot, false));
        }
        assertNull(findUsableWirelessTermOfPlayer(player, _ -> fail(), 0, true));
        assertTrue(inventory.reads.isEmpty());
        assertEquals(0, player.baubles.binds);

        enableBaubles();
        assertNull(findUsableWirelessTermOfPlayer(player, _ -> fail()));
        assertEquals(inventory.getSizeInventory(), inventory.reads.size());
        for (int slot = 0; slot < inventory.getSizeInventory(); slot++) {
            assertEquals(slot, inventory.reads.get(slot));
        }
        assertEquals(List.of(0, 1), player.baubles.reads);
        assertEquals(3, player.baubles.binds); // Slot count and one capability lookup per slot.
    }

    @Test
    void invalidPacketHitDoesNotExposeAValidInventorySlot() {
        inventory.setInventorySlotContents(0, terminal(PICKUP_ME));
        var buffer = new PacketBuffer(Unpooled.buffer());
        try {
            buffer.writeInt(0).writeBoolean(true);
            buffer.writeBlockPos(BlockPos.ORIGIN);
            buffer.writeByte(-1).writeDouble(0).writeDouble(0).writeDouble(0);
            assertSame(ItemStack.EMPTY, InventoryItemLocator.readFromPacket(buffer).locateItem(player));
            assertTrue(inventory.reads.isEmpty());
        } finally {
            buffer.release();
        }
    }

    @Test
    void predicateCanReplaceALaterSlotOrAbortTheScan() {
        var first = terminal(OFF);
        var next = terminal(PICKUP_ME);
        inventory.setInventorySlotContents(0, first);
        var selected = findUsableWirelessTermOfPlayer(player, context -> {
            if (context.stack() != first) return true;
            inventory.setInventorySlotContents(2, next);
            return false;
        });
        assertSame(next, selected.stack());
        var failure = new IllegalStateException();
        inventory.reads.clear();
        assertSame(failure, assertThrows(IllegalStateException.class,
            () -> findUsableWirelessTermOfPlayer(player, _ -> { throw failure; })));
        assertEquals(List.of(0), inventory.reads);
    }

    @Test
    void inventoryPrecedesBaublesAndMatchingSlotsHaveIndependentHosts() throws Exception {
        enableBaubles();
        var first = terminal(OFF);
        inventory.setInventorySlotContents(1, first);
        player.baubles.stack = terminal(PICKUP_ME);
        var context = findUsableWirelessTermOfPlayer(player, _ -> true);
        assertSame(first, context.stack());
        assertEquals(1, assertInstanceOf(InventoryItemLocator.class, context.locator()).getItemIndex());
        assertEquals(List.of(0, 1, 1, 1), inventory.reads); // Scan, locate host, verify host stack.
        assertEquals(0, player.baubles.binds);

        var seen = new ArrayList<ItemStack>();
        var other = findUsableWirelessTermOfPlayer(player, candidate -> {
            seen.add(candidate.stack());
            return candidate.stack() != first;
        });
        assertEquals(List.of(first, player.baubles.stack), seen);
        assertEquals(1, assertInstanceOf(BaublesItemLocator.class, other.locator()).baubleSlot());
        assertNotSame(context.host(), other.host());
        assertSame(context.host(), findUsableWirelessTermOfPlayer(player, _ -> true, 1, false).host());

        player.baubles.stack = ItemStack.EMPTY;
        assertNull(findUsableWirelessTermOfPlayer(player, _ -> fail(), 1, true));
        inventory.setInventorySlotContents(1, terminal(PICKUP_INVENTORY));
        var replacement = findUsableWirelessTermOfPlayer(player, _ -> true);
        assertSame(inventory.getStackInSlot(1), replacement.stack());
        assertNotSame(first, replacement.stack());
        WirelessTerminalApi.clear(player.getUniqueID());
        assertNotSame(replacement.host(), findUsableWirelessTermOfPlayer(player, _ -> true).host());
    }

    @Test
    void universalUpgradeSlotsFollowInPlaceModuleChanges() {
        var universal = new ItemStack(AEItems.WIRELESS_UNIVERSAL_TERMINAL.item());
        var ids = new NBTTagList();
        WirelessTerminals.getOrCreateTag(universal).setTag(WirelessTerminals.TAG_INSTALLED_TERMINALS, ids);
        var upgrades = new DelegateItemUpgradeInventory(() -> universal);
        assertEquals(0, upgrades.size());
        ids.appendTag(new NBTTagString(definition.id()));
        assertEquals(1, upgrades.size());
        ids.removeTag(0);
        assertEquals(0, upgrades.size());
    }

    @Test
    void universalTerminalSelectionIsReadLiveWithoutInitializingMissingSelection() {
        var universal = new ItemStack(AEItems.WIRELESS_UNIVERSAL_TERMINAL.item());
        var tag = WirelessTerminals.getOrCreateTag(universal);
        var ids = new NBTTagList();
        ids.appendTag(new NBTTagString(definition.id()));
        tag.setTag(WirelessTerminals.TAG_INSTALLED_TERMINALS, ids);
        inventory.setInventorySlotContents(0, universal);
        var context = findUsableWirelessTermOfPlayer(player, _ -> true);
        assertSame(terminal, context.terminal());
        assertSame(universal, context.stack());
        assertFalse(tag.hasKey(WirelessTerminals.TAG_CURRENT_TERMINAL));
        tag.setString(WirelessTerminals.TAG_CURRENT_TERMINAL, "not-installed");
        assertNull(findUsableWirelessTermOfPlayer(player, _ -> fail()));
    }

    @Test
    void localPickupHonorsEnergyAndStorageLimitsAndOnlyCancelsFullPickup() {
        inventory.setInventorySlotContents(0, terminal(PICKUP_INVENTORY));
        inventory.setInventorySlotContents(1, terminal(PICKUP_ME_NO_MAGNET));
        var drop = apples(9);
        drop.getItem().setStackDisplayName("tagged");
        var originalTag = drop.getItem().getTagCompound().copy();
        player.capacity = 5;
        player.energy = 3;
        var handler = new WirelessTerminalEventHandler();
        // The unit-test JVM does not run Forge's @Cancelable event transformer.
        var event = new EntityItemPickupEvent(player, drop) {
            @Override
            public boolean isCancelable() {
                return true;
            }
        };
        handler.onItemPickup(event);
        assertFalse(event.isCanceled());
        assertFalse(drop.isDead);
        assertEquals(6, drop.getItem().getCount());
        assertEquals(originalTag, drop.getItem().getTagCompound());
        assertEquals(originalTag, player.inserted.getTagCompound());
        assertEquals(3, player.stats);
        assertEquals(0, player.energy);
        assertFalse(WirelessTerminalActions.tryPickupToME(player, drop));
        assertEquals(6, drop.getItem().getCount());

        player.energy = 10;
        assertTrue(WirelessTerminalActions.tryPickupToME(player, drop));
        assertEquals(4, drop.getItem().getCount());
        assertEquals(0, player.capacity);
        assertEquals(8, player.energy);
        player.capacity = 4;
        handler.onItemPickup(event);
        assertTrue(event.isCanceled());
        assertTrue(drop.isDead);
        assertEquals(9, player.stats);
        assertEquals(4, player.energy);
    }

    @Test
    void emptyAndSneakingPickupsDoNotTouchTerminalSlots() {
        inventory.setInventorySlotContents(0, terminal(PICKUP_ME));
        var empty = apples(0);
        WirelessTerminalActions.tryMagnetPickup(player, empty);
        assertFalse(WirelessTerminalActions.tryPickupToME(player, empty));
        player.sneaking = true;
        var drop = apples(2);
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        assertFalse(WirelessTerminalActions.tryPickupToME(player, drop));
        assertEquals(2, drop.getItem().getCount());
        assertTrue(inventory.reads.isEmpty());
    }

    @Test
    void remotePickupRechecksModePowerCardAndFiltersForEveryDrop() {
        var stack = terminal(PICKUP_ME_NO_MAGNET);
        inventory.setInventorySlotContents(0, stack);
        var drop = apples(2);
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        assertFalse(drop.isDead);
        WirelessTerminals.setMagnetMode(stack, terminal, PICKUP_ME);
        player.connected = false;
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        player.connected = true;
        player.active = false;
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        player.active = true;
        player.hasCard = false;
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        player.hasCard = true;
        var magnet = findUsableWirelessTermOfPlayer(player, _ -> true).host().getMagnetHost();
        magnet.togglePickupMode(); // Empty whitelist rejects the item.
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        assertEquals(2, drop.getItem().getCount());
        assertEquals(64, player.energy);
        magnet.togglePickupMode();
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        assertTrue(drop.isDead);
        assertEquals(62, player.energy);
        inventory.setInventorySlotContents(0, ItemStack.EMPTY);
        var next = apples(2);
        WirelessTerminalActions.tryMagnetPickup(player, next);
        assertFalse(next.isDead);
        assertEquals(62, player.energy);
    }

    @Test
    void inventoryFallbackRespectsMovementProtectionFullInventoryAndPartialFit() {
        inventory.setInventorySlotContents(0, terminal(PICKUP_ME));
        var magnet = findUsableWirelessTermOfPlayer(player, _ -> true).host().getMagnetHost();
        magnet.toggleInsertMode();
        var drop = apples(4);
        drop.getEntityData().setBoolean("PreventRemoteMovement", false);
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        assertEquals(4, drop.getItem().getCount());
        drop.getEntityData().removeTag("PreventRemoteMovement");
        for (int i = 1; i < inventory.mainInventory.size(); i++) {
            inventory.setInventorySlotContents(i, new ItemStack(Items.APPLE, 64));
        }
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        assertEquals(4, drop.getItem().getCount());
        inventory.getStackInSlot(1).shrink(2);
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        assertEquals(2, drop.getItem().getCount());
        assertFalse(drop.isDead);
        inventory.setInventorySlotContents(1, ItemStack.EMPTY);
        WirelessTerminalActions.tryMagnetPickup(player, drop);
        assertTrue(drop.isDead);
        assertEquals(64, player.energy);
        assertEquals(0, player.stats);
    }

    @Test
    void everyPersistedModeIdHasTheOriginalMeaning() {
        var modes = List.of(OFF, PICKUP_INVENTORY, PICKUP_ME, PICKUP_ME_NO_MAGNET);
        for (int id = Byte.MIN_VALUE; id <= Byte.MAX_VALUE; id++) {
            assertSame(id >= 0 && id < modes.size() ? modes.get(id) : OFF, WirelessTerminalMagnetMode.fromId((byte) id));
        }
    }

    private static final class TestWorld extends WorldServer {
        private TestWorld() { super(null, null, null, 0, null); }

        @Override
        public long getTotalWorldTime() { return 0; }
    }

    private static final class Inventory extends InventoryPlayer {
        final List<Integer> reads = new ArrayList<>();

        Inventory(Player player) { super(player); }

        @Override
        public ItemStack getStackInSlot(int slot) {
            reads.add(slot);
            return super.getStackInSlot(slot);
        }
    }

    private static final class Baubles extends BaublesContainer {
        final List<Integer> reads = new ArrayList<>();
        ItemStack stack = ItemStack.EMPTY;
        int binds;

        @Override
        public void setPlayer(EntityLivingBase player) { binds++; }

        @Override
        public int getSlots() { return 2; }

        @Override
        public ItemStack getStackInSlot(int slot) {
            reads.add(slot);
            return slot == 1 ? stack : ItemStack.EMPTY;
        }
    }

    private static final class Player extends EntityPlayerMP {
        static final UUID ID = UUID.randomUUID();
        Baubles baubles;
        boolean connected, active, hasCard, sneaking;
        double energy;
        long capacity;
        int stats;
        AEItemKey inserted;

        private Player() { super(null, null, null, null); }

        @Override
        public UUID getUniqueID() { return ID; }

        @Override
        public boolean isSneaking() { return sneaking; }

        @Override
        public void addStat(StatBase stat, int amount) {
            assertEquals("stat.ae2.items_inserted", stat.statId);
            stats += amount;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T getCapability(Capability<T> capability, EnumFacing facing) { return (T) baubles; }
    }

    private static final class Host extends WirelessTerminalGuiHost<WirelessTerminalItem> implements MEStorage {
        private final Player player;

        Host(WirelessTerminalItem item, WirelessTerminalItem selected, EntityPlayer player, ItemGuiHostLocator locator) {
            super(item, selected, player, locator, (_, _) -> {});
            this.player = (Player) player;
        }

        @Override
        protected void updateConnectedAccessPoint() {}

        @Override
        protected void updateLinkStatus() {}

        @Override
        public ILinkStatus getLinkStatus() {
            return player.connected ? ILinkStatus.ofConnected() : ILinkStatus.ofDisconnected();
        }

        @Override
        public IGridNode getActionableNode() {
            return (IGridNode) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{IGridNode.class},
                (_, method, _) -> method.getName().equals("isActive") && player.active);
        }

        @Override
        public IUpgradeInventory getUpgrades() {
            return (IUpgradeInventory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{IUpgradeInventory.class}, (_, method, args) ->
                    method.getName().equals("isInstalled") && args[0] == AEItems.MAGNET_CARD.item() && player.hasCard);
        }

        @Override
        public MEStorage getInventory() { return this; }

        @Override
        public ITextComponent getDescription() { return null; }

        @Override
        public double extractAEPower(double amount, Actionable mode, PowerMultiplier multiplier) {
            double extracted = Math.min(amount, player.energy);
            if (!mode.isSimulate()) player.energy -= extracted;
            return extracted;
        }

        @Override
        public long insert(AEKey key, long amount, Actionable mode, IActionSource source) {
            assertSame(player, source.player().orElseThrow());
            assertSame(this, source.machine().orElseThrow());
            long inserted = Math.min(amount, player.capacity);
            if (!mode.isSimulate()) {
                player.capacity -= inserted;
                player.inserted = (AEItemKey) key;
            }
            return inserted;
        }
    }
}
