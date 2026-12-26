package ae2.client.gui.me.items;

import ae2.api.client.AEKeyRendering;
import ae2.api.client.WirelessTerminalIconRenderer;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.client.Point;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.GuiRenderLayers;
import ae2.client.gui.ICompositeWidget;
import ae2.client.gui.Icon;
import ae2.client.gui.Tooltip;
import ae2.client.gui.style.BackgroundGenerator;
import ae2.client.gui.widgets.ItemStackButton;
import ae2.core.AEConfig;
import ae2.core.localization.GuiText;
import ae2.core.network.InitNetwork;
import ae2.core.network.serverbound.SelectWirelessTerminalPacket;
import ae2.helpers.WirelessTerminalGuiHost;
import ae2.items.tools.powered.WirelessTerminalItem;
import ae2.items.tools.powered.WirelessTerminalItem.TerminalSwitchButtonStyle;
import ae2.items.tools.powered.WirelessTerminalRegistry;
import ae2.items.tools.powered.WirelessUniversalTerminalItem;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.ITextComponent;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;

import java.awt.Rectangle;
import java.util.Set;
import java.util.function.Consumer;

public final class WirelessUniversalTerminalSelectorWindow implements ICompositeWidget {
    private static final int ANCHOR_GAP = 4;
    private static final int PADDING = 3;
    // Leave room for the four-pixel panel border and the scaled button background's hover offset.
    private static final int BOTTOM_PADDING = 6;
    private static final int HEADER_HEIGHT = 12;
    private static final int BUTTON_SIZE = 16;
    private static final int BUTTON_STEP = BUTTON_SIZE + 2;
    private static final float BUTTON_SCALE = 0.75F;
    private static final int TOGGLE_Z_OFFSET = 20;

    // Store the displacement from the toolbar, whose position can differ between terminal screens.
    private static Point toolbarOffset = Point.ZERO;

    private final AEBaseGui<?> parent;
    private final WirelessTerminalGuiHost<?> host;
    private final WirelessUniversalTerminalItem universal;
    private final ItemStackButton toggleButton;
    private final ObjectArrayList<TerminalButton> buttons = new ObjectArrayList<>();
    private Set<String> installed = Set.of();
    private final Rectangle bounds = new Rectangle();
    private Point screenOrigin = Point.ZERO;
    private Layout layout = Layout.EMPTY;
    private int firstRow;
    private int anchorButtonX;
    private int anchorButtonY;
    private int anchorX;
    private int anchorY;
    private int capturedMouseButton = -1;
    @Nullable
    private Drag drag;
    @Nullable
    private TerminalButton pressedButton;
    private float renderOffsetX;
    private float renderOffsetY;

    public WirelessUniversalTerminalSelectorWindow(AEBaseGui<?> parent, WirelessTerminalGuiHost<?> host,
                                                    WirelessUniversalTerminalItem universal) {
        this.parent = parent;
        this.host = host;
        this.universal = universal;
        this.toggleButton = new SwitchButton(host.getTerminalItem(),
            GuiText.WirelessTerminalSelector.text(), this::toggle);
    }

    public ItemStackButton getToggleButton() {
        return this.toggleButton;
    }

    private void toggle() {
        if (isVisible()) {
            resetPointer();
            this.bounds.setSize(0, 0);
            this.parent.requestExclusionZonesUpdate();
        } else {
            open();
            if (!isVisible()) return;
        }
        AEConfig.instance().setWirelessTerminalSelectorExpanded(isVisible());
    }

    private void resetPointer() {
        this.capturedMouseButton = -1;
        this.drag = null;
        this.renderOffsetX = 0;
        this.renderOffsetY = 0;
        if (this.pressedButton != null) {
            this.pressedButton.setFocused(false);
            this.pressedButton = null;
        }
    }

    @Override
    public boolean isVisible() {
        return this.bounds.width > 0;
    }

    @Override
    public void setPosition(Point position) {
        // This window is placed in screen coordinates.
    }

    @Override
    public void setSize(int width, int height) {
        // The grid determines the window size.
    }

    @Override
    public Rectangle getBounds() {
        return this.bounds;
    }

    @Override
    public void populateScreen(Consumer<GuiButton> addWidget, Rectangle screenBounds, AEBaseGui<?> screen) {
        this.screenOrigin = Point.fromTopLeft(screenBounds);
        resetPointer();
        if (AEConfig.instance().isWirelessTerminalSelectorExpanded()) {
            // The toolbar has already been positioned. Set visible bounds now so the first render visits this widget.
            open();
        } else {
            this.bounds.setSize(0, 0);
        }
    }

    private void open() {
        var installed = this.universal.getInstalledTerminalIds(this.host.getItemStack());
        if (!this.installed.equals(installed)) {
            this.installed = installed;
            this.buttons.clear();
            var current = this.host.getTerminalItem();
            CollectionLoops.forEach(WirelessTerminalRegistry.allDefinitions(), definition -> {
                if (definition.item() != current && installed.contains(definition.id())) {
                    this.buttons.add(new TerminalButton(definition.id(), definition.item(), definition.displayName()));
                }
            });
        }
        this.firstRow = 0;
        placeByToolbar();
    }

    @Override
    public void updateBeforeRender() {
        // Match the other draggable terminal windows: sample the live mouse each render frame.
        if (this.drag != null) {
            updateDrag(this.drag, Mouse.getX(), Mouse.getY());
        } else if (this.anchorButtonX != this.toggleButton.x || this.anchorButtonY != this.toggleButton.y) {
            placeByToolbar();
        }
    }

    private void placeByToolbar() {
        this.anchorButtonX = this.toggleButton.x;
        this.anchorButtonY = this.toggleButton.y;
        int right = this.anchorButtonX - ANCHOR_GAP;
        int bottom = this.anchorButtonY + this.toggleButton.height;
        int above = this.anchorButtonY - ANCHOR_GAP;
        int below = bottom + ANCHOR_GAP;
        boolean fitsLeft = right >= BUTTON_SIZE + 2 * PADDING;
        int width = fitsLeft ? Math.min(right, this.parent.width) : this.parent.width;
        int height = fitsLeft ? this.parent.height : Math.min(this.parent.height, Math.max(above, this.parent.height - below));
        this.layout = Layout.fit(this.buttons.size(), width, height);
        this.bounds.setSize(this.layout.width(), this.layout.height());
        this.parent.requestExclusionZonesUpdate();
        if (this.layout == Layout.EMPTY) return;

        this.anchorX = fitsLeft ? right - this.bounds.width : 0;
        this.anchorY = fitsLeft ? Math.clamp(bottom - this.bounds.height, 0, this.parent.height - this.bounds.height)
            : this.parent.height - below >= this.bounds.height ? below : above - this.bounds.height;
        moveWindow(this.anchorX + toolbarOffset.x(), this.anchorY + toolbarOffset.y());
        this.firstRow = Math.min(this.firstRow, this.layout.rows() - this.layout.visibleRows());
        positionButtons();
    }

    private boolean moveWindow(float x, float y) {
        float screenX = Math.clamp(x, 0, this.parent.width - this.bounds.width);
        float screenY = Math.clamp(y, 0, this.parent.height - this.bounds.height);
        int pixelX = Math.round(screenX);
        int pixelY = Math.round(screenY);
        // Retain physical-pixel movement at high GUI scales while dragging; snap to GUI pixels on release.
        this.renderOffsetX = screenX - pixelX;
        this.renderOffsetY = screenY - pixelY;
        int relativeX = pixelX - this.screenOrigin.x();
        int relativeY = pixelY - this.screenOrigin.y();
        if (relativeX == this.bounds.x && relativeY == this.bounds.y) {
            return false;
        }
        this.bounds.setLocation(relativeX, relativeY);
        return true;
    }

    private void positionButtons() {
        // Button coordinates stay local to the window, including during a drag.
        int start = this.firstRow * this.layout.columns();
        int end = visibleEnd(start);
        Object[] elements = this.buttons.elements();
        for (int i = start; i < end; i++) {
            var button = (TerminalButton) elements[i];
            int index = i - start;
            button.x = PADDING + index % this.layout.columns() * BUTTON_STEP;
            button.y = HEADER_HEIGHT + index / this.layout.columns() * BUTTON_STEP;
        }
    }

    private int visibleEnd(int start) {
        return Math.min(this.buttons.size(), start + this.layout.columns() * this.layout.visibleRows());
    }

    @Override
    public void drawAbsoluteLayer(Rectangle screenBounds, Point mouse) {
        int x = this.screenOrigin.x() + this.bounds.x;
        int y = this.screenOrigin.y() + this.bounds.y;
        Minecraft minecraft = this.parent.getMinecraft();
        float partialTicks = minecraft.getRenderPartialTicks();
        GuiRenderLayers.beginGuiLayer();
        GlStateManager.pushMatrix();
        try {
            GlStateManager.translate(x + this.renderOffsetX, y + this.renderOffsetY, GuiRenderLayers.FLOATING_WINDOW);
            BackgroundGenerator.draw(this.bounds.width, this.bounds.height, 0, 0);
            drawGripAndScrollIndicator();
            int start = this.firstRow * this.layout.columns();
            int end = visibleEnd(start);
            Object[] elements = this.buttons.elements();
            for (int i = start; i < end; i++) {
                ((TerminalButton) elements[i]).drawButton(minecraft, mouse.x() - x, mouse.y() - y, partialTicks);
            }
            // The toolbar button must remain reachable even after dragging the window over it.
            if (this.toggleButton.visible && this.bounds.intersects(
                this.toggleButton.x - this.screenOrigin.x(), this.toggleButton.y - this.screenOrigin.y(),
                this.toggleButton.width, this.toggleButton.height)) {
                GlStateManager.translate(-x - this.renderOffsetX, -y - this.renderOffsetY, TOGGLE_Z_OFFSET);
                this.toggleButton.drawButton(minecraft, mouse.x(), mouse.y(), partialTicks);
            }
        } finally {
            GlStateManager.popMatrix();
        }
    }

    private void drawGripAndScrollIndicator() {
        var tessellator = Tessellator.getInstance();
        var buffer = tessellator.getBuffer();
        GlStateManager.disableTexture2D();
        GlStateManager.disableBlend();
        buffer.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        for (int column = 0; column < 3; column++) {
            int x = PADDING + column * 3;
            rect(buffer, x, 3, 2, 2, 0x66);
            rect(buffer, x, 6, 2, 2, 0x66);
        }
        if (this.layout.visibleRows() < this.layout.rows()) {
            int x = this.bounds.width - 3;
            int height = this.layout.visibleRows() * BUTTON_STEP - 2;
            int thumb = Math.max(3, height * this.layout.visibleRows() / this.layout.rows());
            int offset = (height - thumb) * this.firstRow / (this.layout.rows() - this.layout.visibleRows());
            rect(buffer, x, HEADER_HEIGHT, 1, height, 0x96);
            rect(buffer, x, HEADER_HEIGHT + offset, 1, thumb, 0x46);
        }
        tessellator.draw();
        GlStateManager.enableTexture2D();
    }

    private static void rect(BufferBuilder buffer, int x, int y, int width, int height, int gray) {
        buffer.pos(x, y + height, 0).color(gray, gray, gray, 255).endVertex();
        buffer.pos(x + width, y + height, 0).color(gray, gray, gray, 255).endVertex();
        buffer.pos(x + width, y, 0).color(gray, gray, gray, 255).endVertex();
        buffer.pos(x, y, 0).color(gray, gray, gray, 255).endVertex();
    }

    @Override
    public boolean onMouseDown(Point mousePos, int button) {
        if (!blocksMouseInteraction(mousePos.x(), mousePos.y())) {
            return false;
        }
        if (this.capturedMouseButton != -1) {
            return true;
        }
        this.capturedMouseButton = button;
        if (button == 0) {
            int x = mousePos.x() - this.bounds.x;
            int y = mousePos.y() - this.bounds.y;
            if (y < HEADER_HEIGHT) {
                this.drag = new Drag(Mouse.getEventX(), Mouse.getEventY(),
                    this.screenOrigin.x() + this.bounds.x, this.screenOrigin.y() + this.bounds.y);
            } else {
                var hit = buttonAt(x, y);
                Minecraft minecraft = this.parent.getMinecraft();
                if (hit != null && hit.mousePressed(minecraft, x, y)) {
                    this.pressedButton = hit;
                    hit.playPressSound(minecraft.getSoundHandler());
                }
            }
        }
        return true;
    }

    @Override
    public boolean onMouseUp(Point mousePos, int button) {
        if (this.capturedMouseButton != button) {
            return blocksMouseInteraction(mousePos.x(), mousePos.y());
        }
        if (this.drag != null) {
            updateDrag(this.drag, Mouse.getEventX(), Mouse.getEventY());
            toolbarOffset = new Point(this.screenOrigin.x() + this.bounds.x - this.anchorX,
                this.screenOrigin.y() + this.bounds.y - this.anchorY);
        } else if (this.pressedButton != null) {
            this.pressedButton.mouseReleased(mousePos.x() - this.bounds.x, mousePos.y() - this.bounds.y);
            this.pressedButton = null;
        }
        resetPointer();
        return true;
    }

    @Override
    public boolean wantsAllMouseUpEvents() {
        return this.capturedMouseButton != -1;
    }

    @Override
    public boolean onMouseDrag(Point mousePos, int button) {
        return this.capturedMouseButton == button || blocksMouseInteraction(mousePos.x(), mousePos.y());
    }

    private void updateDrag(Drag active, int mouseX, int mouseY) {
        var minecraft = this.parent.getMinecraft();
        float x = active.windowX() + (mouseX - active.mouseX()) * (this.parent.width / (float) minecraft.displayWidth);
        float y = active.windowY() - (mouseY - active.mouseY()) * (this.parent.height / (float) minecraft.displayHeight);
        if (moveWindow(x, y)) {
            this.parent.requestExclusionZonesUpdate();
        }
    }

    @Override
    public boolean onMouseWheel(Point mousePos, double delta) {
        if (!blocksMouseInteraction(mousePos.x(), mousePos.y())) {
            return false;
        }
        if (this.capturedMouseButton == -1 && delta != 0) {
            int next = Math.clamp(this.firstRow + (delta > 0 ? -1 : 1), 0, this.layout.rows() - this.layout.visibleRows());
            if (next != this.firstRow) {
                this.firstRow = next;
                positionButtons();
            }
        }
        return true;
    }

    @Nullable
    private TerminalButton buttonAt(int x, int y) {
        int index = this.layout.buttonIndex(x, y, this.firstRow, this.buttons.size());
        return index < 0 ? null : this.buttons.get(index);
    }

    @Nullable
    @Override
    public Tooltip getTooltip(int mouseX, int mouseY) {
        if (!blocksMouseInteraction(mouseX, mouseY)) {
            return null;
        }
        var button = buttonAt(mouseX - this.bounds.x, mouseY - this.bounds.y);
        return button == null ? null : button.tooltip();
    }

    @Override
    public boolean blocksTooltips(int mouseX, int mouseY) {
        return blocksMouseInteraction(mouseX, mouseY);
    }

    @Override
    public boolean blocksMouseInteraction(int mouseX, int mouseY) {
        if (!this.bounds.contains(mouseX, mouseY)) {
            return false;
        }
        int x = this.screenOrigin.x() + mouseX - this.toggleButton.x;
        int y = this.screenOrigin.y() + mouseY - this.toggleButton.y;
        return !this.toggleButton.visible || x < 0 || y < 0
            || x >= this.toggleButton.width || y >= this.toggleButton.height;
    }

    private void selectTerminal(String id) {
        InitNetwork.sendToServer(new SelectWirelessTerminalPacket(this.parent.getContainer().windowId, id));
    }

    private static class SwitchButton extends ItemStackButton {
        private final @Nullable Icon icon;
        private final @Nullable AEKey key;
        private final @Nullable WirelessTerminalIconRenderer renderer;

        SwitchButton(WirelessTerminalItem terminal, ITextComponent message, Runnable onPress) {
            this(resolveIcon(terminal), message, onPress);
        }

        private SwitchButton(Object appearance, ITextComponent message, Runnable onPress) {
            super(appearance instanceof ItemStack stack ? stack : ItemStack.EMPTY, message, onPress);
            this.icon = appearance instanceof Icon sprite ? sprite : null;
            this.key = appearance instanceof AEKey resource ? resource : null;
            this.renderer = appearance instanceof WirelessTerminalIconRenderer custom ? custom : null;
        }

        private static Object resolveIcon(WirelessTerminalItem terminal) {
            var style = terminal.getTerminalSwitchButtonStyle();
            var appearance = terminal.getTerminalSwitchButtonIcon();
            if (style == TerminalSwitchButtonStyle.ICON && appearance instanceof Icon icon) return icon;
            if (style == TerminalSwitchButtonStyle.CUSTOM && appearance instanceof WirelessTerminalIconRenderer custom) {
                return custom;
            }
            if (style == TerminalSwitchButtonStyle.AEKEY && appearance instanceof AEKey key) {
                if (key instanceof AEItemKey item) return item.getReadOnlyStack();
                if (AEKeyRendering.get(key.getType()) != null) return key;
            }
            return terminal.getWirelessTerminalDefinition().icon(terminal);
        }

        @Override
        protected @Nullable Icon getIcon() {
            return this.icon;
        }

        @Override
        protected void renderCustomContent(Minecraft minecraft, float x, float y, int zOffset, float partialTicks) {
            if (this.key == null && this.renderer == null) return;
            GlStateManager.pushMatrix();
            try {
                GlStateManager.translate(x, y, zOffset);
                if (this.renderer != null) {
                    this.renderer.run(minecraft, this.width, this.height, partialTicks, this.hovered, this.enabled);
                } else if (this.key != null) {
                    AEKeyRendering.drawInGui(minecraft, 0, 0, this.key);
                }
            } finally {
                GlStateManager.popMatrix();
            }
        }
    }

    private final class TerminalButton extends SwitchButton {
        private Tooltip tooltip;

        TerminalButton(String id, WirelessTerminalItem terminal, ITextComponent message) {
            super(terminal, message, () -> selectTerminal(id));
        }

        Tooltip tooltip() {
            if (this.tooltip == null) {
                this.tooltip = new Tooltip(getMessageComponent());
            }
            return this.tooltip;
        }

        @Override
        public void drawButton(Minecraft minecraft, int mouseX, int mouseY, float partialTicks) {
            // Scale the existing button art in place. Keep tooltip and click coordinates in GUI pixels.
            GlStateManager.pushMatrix();
            try {
                GlStateManager.translate(this.x * (1 - BUTTON_SCALE) + 2, this.y * (1 - BUTTON_SCALE) + 1, 0);
                GlStateManager.scale(BUTTON_SCALE, BUTTON_SCALE, 1);
                super.drawButton(minecraft, mouseX, mouseY, partialTicks);
            } finally {
                GlStateManager.popMatrix();
            }
        }
    }

    private record Drag(int mouseX, int mouseY, int windowX, int windowY) { }

    record Layout(int columns, int rows, int visibleRows, int width, int height) {
        private static final Layout EMPTY = new Layout(0, 0, 0, 0, 0);

        int buttonIndex(int x, int y, int firstRow, int count) {
            x -= PADDING;
            y -= HEADER_HEIGHT;
            if (x < 0 || y < 0 || x % BUTTON_STEP >= BUTTON_SIZE || y % BUTTON_STEP >= BUTTON_SIZE) {
                return -1;
            }
            int column = x / BUTTON_STEP;
            int row = y / BUTTON_STEP;
            if (column >= this.columns || row >= this.visibleRows) return -1;
            int index = (firstRow + row) * this.columns + column;
            return index < count ? index : -1;
        }

        static Layout fit(int count, int screenWidth, int screenHeight) {
            int maxColumns = (screenWidth - 2 * PADDING + 2) / BUTTON_STEP;
            int maxRows = (screenHeight - HEADER_HEIGHT - BOTTOM_PADDING + 2) / BUTTON_STEP;
            if (count == 0 || maxColumns < 1 || maxRows < 1) {
                return EMPTY;
            }
            int columns = Math.min(maxColumns, (int) Math.ceil(Math.sqrt(count)));
            int rows = Math.ceilDiv(count, columns);
            int visibleRows = Math.min(rows, maxRows);
            return new Layout(columns, rows, visibleRows,
                2 * PADDING + columns * BUTTON_STEP - 2,
                HEADER_HEIGHT + BOTTOM_PADDING + visibleRows * BUTTON_STEP - 2);
        }
    }
}
