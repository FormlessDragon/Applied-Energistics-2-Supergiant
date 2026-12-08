package ae2.client.gui.starmap;

import ae2.api.stacks.GenericStack;
import ae2.client.gui.Icon;
import ae2.client.gui.me.common.TerminalGridInteraction;
import ae2.container.AEBaseContainer;
import ae2.container.SlotSemantics;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.ClickType;
import net.minecraft.inventory.Slot;
import net.minecraft.util.math.MathHelper;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.awt.Rectangle;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * The dispatcher's inventory uses the real container slots and vanilla's pickup/drag/quick-move state machine.
 */
public final class StarmapInventoryPanel extends GuiContainer {
    private static final int SLOT_X = 8;
    private static final int SLOT_Y = 21;
    private static final int HOTBAR_Y = SLOT_Y + 58;
    private static final int PITCH = 18;
    private static final int WIDTH = 176;
    private static final int HEIGHT = 102;
    private final Slot[] slots = new Slot[36];
    private final InventoryPlayer playerInventory;
    private final Rectangle area = new Rectangle();
    private float scale = StarmapViewport.PANEL_SCALE;
    private boolean pressed;
    private TerminalGridInteraction terminalInteraction;

    public StarmapInventoryPanel(AEBaseContainer container, InventoryPlayer inventory) {
        super(container);
        playerInventory = inventory;
        mc = Minecraft.getMinecraft();
        fontRenderer = mc.fontRenderer;
        itemRender = mc.getRenderItem();
        xSize = WIDTH;
        ySize = HEIGHT;
        for (Slot slot : container.getSlots(SlotSemantics.PLAYER_INVENTORY)) {
            slots[slot.getSlotIndex() - 9] = slot;
        }
        for (Slot slot : container.getSlots(SlotSemantics.PLAYER_HOTBAR)) {
            slots[27 + slot.getSlotIndex()] = slot;
        }
    }

    private static int rowY(int row) {
        return row == 3 ? HOTBAR_Y : SLOT_Y + row * PITCH;
    }

    void setTerminalInteraction(TerminalGridInteraction interaction) {
        terminalInteraction = interaction;
    }

    public void layout(int virtualWidth, int virtualHeight, float progress) {
        int w = Math.round(WIDTH * scale);
        int h = Math.round(HEIGHT * scale);
        int y = virtualHeight - Math.round((h + 62) * MathHelper.clamp(progress, 0F, 1F));
        area.setBounds((virtualWidth - w) / 2, y, w, h);
    }

    void layoutGrid(int x, int y) {
        scale = 1;
        area.setBounds(x - SLOT_X + 1, y - SLOT_Y + 1, WIDTH, HEIGHT);
    }

    public Rectangle bounds() {
        return new Rectangle(area);
    }

    private int localX(int virtualX) {
        return (int) Math.floor((virtualX - area.x) / (double) scale);
    }

    private int localY(int virtualY) {
        return (int) Math.floor((virtualY - area.y) / (double) scale);
    }

    @Override
    // Vanilla returns null when no slot is under the mouse despite its default non-null annotation.
    @SuppressWarnings("NullableProblems")
    protected @Nullable Slot getSlotAtPosition(int x, int y) {
        if (area.isEmpty() || x < SLOT_X - 1 || x >= SLOT_X - 1 + 9 * PITCH) return null;
        int col = (x - SLOT_X + 1) / PITCH;
        for (int row = 0; row < 4; row++) {
            int top = rowY(row) - 1;
            if (y >= top && y < top + PITCH) {
                Slot slot = slots[row * 9 + col];
                return slot != null && slot.isEnabled() ? slot : null;
            }
        }
        return null;
    }

    @Override
    protected void handleMouseClick(@NotNull Slot slot, int slotId, int mouseButton, @NotNull ClickType type) {
        if (terminalInteraction != null && terminalInteraction.handlePlayerInventoryPinShortcut(slot, mouseButton, type,
            target -> super.handleMouseClick(target, target.slotNumber, mouseButton, ClickType.QUICK_MOVE))) return;
        super.handleMouseClick(slot, slotId, mouseButton, type);
    }

    @Override
    protected boolean hasClickedOutside(int x, int y, int left, int top) {
        // Releasing a drag over a different part of the full-screen dispatcher stays inside this container.
        return false;
    }

    @Override
    protected void drawGuiContainerBackgroundLayer(float partialTicks, int mouseX, int mouseY) {
        StarmapPanelPaint.frame(0, 0, WIDTH, HEIGHT);
        for (int row = 0; row < 4; row++) {
            for (int col = 0; col < 9; col++) {
                StarmapPanelPaint.icon(Icon.SLOT_BACKGROUND, SLOT_X - 1 + col * PITCH, rowY(row) - 1, PITCH, PITCH);
            }
        }
        fontRenderer.drawString(playerInventory.getDisplayName().getFormattedText(), 8, 6, 0x404040);
    }

    public void draw(int virtualX, int virtualY) {
        draw(virtualX, virtualY, true);
    }

    void draw(int virtualX, int virtualY, boolean drawBackground) {
        if (area.isEmpty()) return;
        int x = localX(virtualX);
        int y = localY(virtualY);
        hoveredSlot = getSlotAtPosition(x, y);
        GlStateManager.pushMatrix();
        try {
            GlStateManager.translate(area.x, area.y, 0);
            GlStateManager.scale(scale, scale, 1);
            RenderHelper.disableStandardItemLighting();
            GlStateManager.disableDepth();
            if (drawBackground) drawGuiContainerBackgroundLayer(0, x, y);
            RenderHelper.enableGUIStandardItemLighting();
            GlStateManager.enableRescaleNormal();
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240F, 240F);
            for (int index = 0; index < slots.length; index++) {
                Slot slot = slots[index];
                if (slot == null || !slot.isEnabled()) continue;
                // The main screen and JEI do not use this panel's local coordinates.
                int previousX = slot.xPos;
                int previousY = slot.yPos;
                try {
                    slot.xPos = SLOT_X + index % 9 * PITCH;
                    slot.yPos = rowY(index / 9);
                    drawSlot(slot);
                } finally {
                    slot.xPos = previousX;
                    slot.yPos = previousY;
                }
            }
            if (hoveredSlot != null) {
                int index = hoveredSlot.getSlotIndex();
                int row = index < 9 ? 3 : index / 9 - 1;
                RenderHelper.disableStandardItemLighting();
                GlStateManager.disableDepth();
                int left = SLOT_X + index % 9 * PITCH;
                int top = rowY(row);
                drawRect(left, top, left + 16, top + 16, 0x80ffffff);
            }
        } finally {
            RenderHelper.disableStandardItemLighting();
            GlStateManager.disableDepth();
            GlStateManager.disableRescaleNormal();
            GlStateManager.color(1, 1, 1, 1);
            GlStateManager.popMatrix();
        }
    }

    public boolean click(int virtualX, int virtualY, int button) {
        if (!area.contains(virtualX, virtualY)) return false;
        try {
            super.mouseClicked(localX(virtualX), localY(virtualY), button);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        pressed = true;
        return true;
    }

    public boolean drag(int virtualX, int virtualY, int button) {
        if (!pressed) return false;
        super.mouseClickMove(localX(virtualX), localY(virtualY), button, Minecraft.getSystemTime() - lastClickTime);
        return true;
    }

    public boolean release(int virtualX, int virtualY, int button) {
        if (!pressed) return false;
        pressed = false;
        super.mouseReleased(localX(virtualX), localY(virtualY), button);
        return true;
    }

    @SuppressWarnings("unused")
    public boolean key(char typedChar, int keyCode, int virtualX, int virtualY) {
        hoveredSlot = getSlotAtPosition(localX(virtualX), localY(virtualY));
        if (hoveredSlot == null) return false;
        if (checkHotbarKeys(keyCode)) return true;
        if (!hoveredSlot.getHasStack()) return false;
        if (mc.gameSettings.keyBindDrop.isActiveAndMatches(keyCode)) {
            handleMouseClick(hoveredSlot, hoveredSlot.slotNumber, isCtrlKeyDown() ? 1 : 0, ClickType.THROW);
            return true;
        }
        if (mc.gameSettings.keyBindPickBlock.isActiveAndMatches(keyCode)) {
            handleMouseClick(hoveredSlot, hoveredSlot.slotNumber, 0, ClickType.CLONE);
            return true;
        }
        return false;
    }

    public List<String> tooltip(int virtualX, int virtualY) {
        Slot slot = getSlotAtPosition(localX(virtualX), localY(virtualY));
        return playerInventory.getItemStack().isEmpty() && slot != null && slot.getHasStack()
            ? getItemToolTip(slot.getStack()) : ObjectLists.emptyList();
    }

    public @Nullable GenericStack ingredient(int virtualX, int virtualY) {
        Slot slot = getSlotAtPosition(localX(virtualX), localY(virtualY));
        return slot == null ? null : GenericStack.fromItemStack(slot.getStack());
    }
}
