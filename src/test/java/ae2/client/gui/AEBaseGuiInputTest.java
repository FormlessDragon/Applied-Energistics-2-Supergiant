package ae2.client.gui;

import ae2.container.AEBaseContainer;
import ae2.util.HeightTestWorld;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.init.Bootstrap;
import net.minecraft.inventory.ClickType;
import net.minecraft.inventory.Slot;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AEBaseGuiInputTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void closingKeyStopsBeforeVanillaCanCheckHotbarKeys() throws Exception {
        var client = HeightTestWorld.allocate(Minecraft.class);
        var player = HeightTestWorld.allocate(ClosingPlayer.class);
        player.client = client;
        client.player = player;
        client.gameSettings = HeightTestWorld.allocate(GameSettings.class);
        client.gameSettings.keyBindSwapHands = new KeyBinding("ae2.test.swapHands", Keyboard.KEY_F, "ae2.test");
        var inventory = new InventoryPlayer(player);
        var terminal = new TestContainer(inventory);
        player.closedContainer = new TestContainer(inventory);
        var gui = new TestGui(terminal, inventory, client);
        client.currentScreen = gui;
        player.openContainer = terminal;

        gui.keyTyped('\0', Keyboard.KEY_ESCAPE);

        assertEquals(1, player.closes);
        assertSame(player.closedContainer, player.openContainer);
        assertEquals(0, gui.hotbarChecks);
        assertFalse(gui.isActiveContainerScreen());
    }

    @Test
    void rejectsClicksAfterContainerReplacementEvenWhenTheWindowIdMatches() throws Exception {
        var client = HeightTestWorld.allocate(Minecraft.class);
        client.player = HeightTestWorld.allocate(EntityPlayerSP.class);
        var inventory = new InventoryPlayer(client.player);
        var terminal = new TestContainer(inventory);
        var gui = new TestGui(terminal, inventory, client);
        client.currentScreen = gui;
        client.player.openContainer = terminal;
        var slot = terminal.addSlot(new Slot(inventory, 0, 0, 0));
        assertTrue(gui.isActiveContainerScreen());
        assertTrue(gui.isCurrentSlotTarget(slot, 0));

        var replacement = new TestContainer(inventory);
        replacement.windowId = terminal.windowId;
        client.player.openContainer = replacement;

        // No player controller is attached. An attempt to make a vanilla window click would fail.
        gui.handleMouseClick(slot, 0, 0, ClickType.SWAP);
        assertFalse(gui.isActiveContainerScreen());
    }

    @Test
    void closesInputBeforeMinecraftPublishesTheNewScreen() throws Exception {
        var client = HeightTestWorld.allocate(Minecraft.class);
        client.player = HeightTestWorld.allocate(EntityPlayerSP.class);
        var inventory = new InventoryPlayer(client.player);
        var terminal = new TestContainer(inventory);
        var gui = new TestGui(terminal, inventory, client);
        client.currentScreen = gui;
        client.player.openContainer = terminal;
        var slot = terminal.addSlot(new Slot(inventory, 0, 0, 0));
        gui.hover(slot);

        gui.onGuiClosed();

        assertSame(gui, client.currentScreen);
        assertSame(terminal, client.player.openContainer);
        assertFalse(gui.isActiveContainerScreen());
        assertNull(gui.getSlotUnderMouse());
        gui.handleMouseClick(slot, 0, 0, ClickType.SWAP);
    }

    @Test
    void rejectsAnOldSlotWhenItsIndexIsReused() throws Exception {
        var client = HeightTestWorld.allocate(Minecraft.class);
        client.player = HeightTestWorld.allocate(EntityPlayerSP.class);
        var inventory = new InventoryPlayer(client.player);
        var terminal = new TestContainer(inventory);
        var gui = new TestGui(terminal, inventory, client);
        client.currentScreen = gui;
        client.player.openContainer = terminal;
        var slot = terminal.addSlot(new Slot(inventory, 0, 0, 0));
        var replacement = new Slot(inventory, 1, 0, 0);
        replacement.slotNumber = slot.slotNumber;
        terminal.inventorySlots.set(0, replacement);

        gui.handleMouseClick(slot, 0, 0, ClickType.SWAP);
        assertFalse(gui.isCurrentSlotTarget(slot, 0));
        assertTrue(gui.isCurrentSlotTarget(replacement, 0));
        assertTrue(gui.isCurrentSlotTarget(null, -999));
    }

    private static final class ClosingPlayer extends EntityPlayerSP {
        private Minecraft client;
        private AEBaseContainer closedContainer;
        private int closes;

        private ClosingPlayer() {
            super(null, null, null, null, null);
        }

        @Override
        public void closeScreen() {
            closes++;
            openContainer = closedContainer;
            client.currentScreen = null;
        }
    }

    private static final class TestContainer extends AEBaseContainer {
        private TestContainer(InventoryPlayer inventory) {
            super(inventory, null);
        }

        private Slot addSlot(Slot slot) {
            return super.addSlotToContainer(slot);
        }

        @Override
        public void onContainerClosed(EntityPlayer player) {
        }
    }

    private static final class TestGui extends AEBaseGui<TestContainer> {
        private int hotbarChecks;

        private TestGui(TestContainer container, InventoryPlayer inventory, Minecraft client) {
            super(container, inventory);
            this.mc = client;
        }

        private void hover(Slot slot) {
            this.hoveredSlot = slot;
        }

        @Override
        protected boolean checkHotbarKeys(int keyCode) {
            hotbarChecks++;
            return false;
        }
    }
}
