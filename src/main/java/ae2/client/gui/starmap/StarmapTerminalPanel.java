package ae2.client.gui.starmap;

import ae2.api.behaviors.ContainerItemStrategies;
import ae2.api.client.AEKeyRendering;
import ae2.api.config.PinDisplayMode;
import ae2.api.config.Settings;
import ae2.api.config.SortDir;
import ae2.api.config.SortOrder;
import ae2.api.config.ViewItems;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKeyType;
import ae2.api.stacks.AEKeyTypes;
import ae2.api.stacks.AmountFormat;
import ae2.client.Point;
import ae2.client.gui.me.common.Repo;
import ae2.client.gui.me.common.StackSizeRenderer;
import ae2.client.gui.style.Blitter;
import ae2.client.gui.style.GuiStyle;
import ae2.client.gui.style.GuiStyleManager;
import ae2.client.gui.style.TerminalStyle;
import ae2.client.gui.widgets.AETextField;
import ae2.client.gui.widgets.ISortSource;
import ae2.client.gui.widgets.Scrollbar;
import ae2.container.me.common.ContainerMEStorage;
import ae2.container.me.common.GridInventoryEntry;
import ae2.core.AEConfig;
import ae2.core.localization.ButtonToolTips;
import ae2.core.localization.GuiText;
import ae2.core.localization.Tooltips;
import ae2.helpers.InventoryAction;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.util.text.ITextComponent;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.input.Keyboard;

import java.awt.Rectangle;
import java.util.List;
import java.util.Set;

/** Embedded ME terminal. Layout, drawing, and hit tests use native terminal pixels inside the starmap canvas. */
public final class StarmapTerminalPanel implements ISortSource {
    private static final float SCALE = StarmapViewport.PANEL_SCALE;
    private static final int MAX_ROWS = 12;
    private final Minecraft mc = Minecraft.getMinecraft();
    private final ContainerMEStorage container;
    private final GuiStyle style = GuiStyleManager.loadStyleDoc("/screens/terminals/starmap_storage.json");
    private final TerminalStyle terminal = style.getTerminalStyle();
    private final Scrollbar scrollbar = new Scrollbar(Scrollbar.BIG);
    private final Repo repo;
    private final AETextField search;
    private final StarmapTerminalToolbar toolbar;
    private final ReferenceOpenHashSet<AEKeyType> keyTypes = new ReferenceOpenHashSet<>();
    private final int bodyWidth = terminal.getHeader().getSrcWidth();
    private final int columns = terminal.getSlotsPerRow();
    private int x;
    private int y;
    private int rows;
    private int viewportHeight;
    private boolean visible;
    private boolean scrolling;

    public StarmapTerminalPanel(ContainerMEStorage container) {
        this.container = container;
        this.repo = new Repo(scrollbar, this);
        repo.setRowSize(columns);
        repo.setUpdateViewListener(this::updateScrollbar);
        container.setClientRepo(repo);
        container.setGui(this::refresh);
        var field = style.getWidget("search");
        var point = field.resolve(new Rectangle(bodyWidth, terminal.getHeader().getSrcHeight()));
        this.search = new AETextField(style, mc.fontRenderer, point.x(), point.y(), field.getWidth(), field.getHeight());
        search.setMaxStringLength(128);
        search.setPlaceholder(GuiText.SearchPlaceholder.getLocal());
        search.setResponder(this::setSearch);
        this.toolbar = new StarmapTerminalToolbar(container, this::refresh,
            style.getWidget("verticalToolbar").resolve(new Rectangle(bodyWidth, 0)));
        refresh();
    }

    public void layout(int width, int height, float progress) {
        if (height != viewportHeight) { viewportHeight = height; refresh(); }
        int start = -(int) Math.ceil(bodyWidth * (double) SCALE);
        x = Math.round(start + (width * .07f - start) * progress);
        y = Math.round(height * .43f - body().height * SCALE / 2f);
    }

    public void setVisible(boolean visible) {
        if (this.visible && !visible) {
            release(x, y, 0);
            closePopup();
            blur();
        }
        this.visible = visible;
    }

    public void blur() {
        if (search.isFocused()) search.setFocused(false);
    }

    public boolean closePopup() { return toolbar.closePopup(); }

    public boolean typing() { return visible && search.isFocused(); }

    public void tick() {
        if (!visible) return;
        repo.setPaused(AEConfig.instance().isTerminalDisplayFrozen() || GuiScreen.isShiftKeyDown());
        search.updateCursorCounter();
        scrollbar.tick();
    }

    private void refresh() {
        int available = (int)(StarmapViewport.from(mc).height() * .40 / SCALE);
        // Match GuiMEStorage: the visible native toolbar determines the minimum number of rows.
        int minimumRows = Math.max(3, terminal.getMinimumRows(toolbar.minimumHeight()));
        int possibleRows = Math.max(minimumRows, terminal.getPossibleRows(available));
        rows = Math.max(minimumRows, AEConfig.instance().getTerminalStyle().getRows(possibleRows));
        repo.setEnabled(container.getLinkStatus().connected());
        keyTypes.clear();
        keyTypes.addAll(container.getClientKeyTypeSelection().enabledSet());
        if (keyTypes.isEmpty()) keyTypes.addAll(AEKeyTypes.getAll());
        repo.setTerminalRows(rows);
        repo.setPaused(AEConfig.instance().isTerminalDisplayFrozen() || GuiScreen.isShiftKeyDown());
        scrollbar.setPosition(style.getWidget("scrollbar").resolve(body()));
        repo.updateView();
    }

    private void updateScrollbar() {
        int normalRows = Math.max(1, rows - repo.getPinnedRowCount());
        int totalRows = Math.ceilDiv(repo.getScrollableSize(), columns);
        scrollbar.setHeight(rows * 18);
        scrollbar.setRange(0, Math.max(0, totalRows - normalRows), Math.max(1, normalRows / 6));
    }

    private void setSearch(String text) {
        repo.setSearchString(text);
        scrollbar.setCurrentScroll(0);
        repo.updateView();
    }

    private Rectangle body() { return new Rectangle(0, 0, bodyWidth, terminal.getScreenHeight(rows)); }

    private Point local(int mx, int my) { return new Point(StarmapViewport.panelCoordinate(mx - x), StarmapViewport.panelCoordinate(my - y)); }

    public Rectangle bounds() {
        if (!visible) return new Rectangle();
        Rectangle rect = body().union(toolbar.bounds());
        return StarmapViewport.panelBounds(x, y, rect);
    }

    public void render(int mx, int my, float partialTicks) {
        if (!visible) return;
        Point mouse = local(mx, my);
        GlStateManager.pushMatrix();
        GlStateManager.translate(x, y, 0);
        GlStateManager.scale(SCALE, SCALE, 1);
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();
        int top = blitStrip(terminal.getHeader(), 0);
        for (int row = 0; row < rows; row++) {
            Blitter strip = row == 0 ? terminal.getFirstRow() : row == rows - 1 ? terminal.getLastRow() : terminal.getRow();
            top = blitStrip(strip, top);
        }
        blitStrip(terminal.getBottom(), top);
        toolbar.drawBackground(mouse.x(), mouse.y());
        var title = style.getText().get("dialog_title");
        if (title != null) {
            var point = title.getPosition().resolve(body());
            mc.fontRenderer.drawString(title.getText().getFormattedText(), point.x(), point.y(), style.getColor(title.getColor()).toARGB());
        }
        if (container.getLinkStatus().connected()) {
            for (int row = 0; row < rows; row++) {
                for (int col = 0; col < columns; col++) {
                    var entry = repo.get(row * columns + col);
                    if (entry != null && entry.what() != null) drawEntry(entry, terminal.getSlotPos(row, col));
                }
            }
        } else if (container.getLinkStatus().statusDescription() != null) {
            var reason = container.getLinkStatus().statusDescription().getFormattedText();
            mc.fontRenderer.drawStringWithShadow(reason, (bodyWidth - mc.fontRenderer.getStringWidth(reason)) / 2f,
                body().height / 2f, 0xffffff);
        }
        RenderHelper.disableStandardItemLighting();
        GlStateManager.disableDepth();
        GlStateManager.color(1, 1, 1, 1);
        int hovered = slotAt(mouse);
        if (hovered >= 0 && container.getLinkStatus().connected()) {
            Point pos = terminal.getSlotPos(hovered / columns, hovered % columns);
            style.getImage("slotHover").color(.68f, .86f, 1f, .45f).blending(true)
                .dest(pos.x() - 1, pos.y() - 1, 18, 18).blit();
        }
        scrollbar.drawForegroundLayer(body(), mouse);
        search.drawTextBox();
        toolbar.draw(mouse.x(), mouse.y(), partialTicks);
        GlStateManager.popMatrix();
        GlStateManager.color(1, 1, 1, 1);
    }

    private int blitStrip(Blitter image, int top) {
        if (image.getSrcWidth() == bodyWidth) image.copy().dest(0, top).blit();
        else {
            int sx = image.getSrcX(), sy = image.getSrcY(), w = image.getSrcWidth(), h = image.getSrcHeight();
            image.copy().src(sx, sy, 4, h).dest(0, top).blit();
            image.copy().src(sx + 4, sy, w - 8, h).dest(4, top, bodyWidth - 8, h).blit();
            image.copy().src(sx + w - 4, sy, 4, h).dest(bodyWidth - 4, top).blit();
        }
        return top + image.getSrcHeight();
    }

    private void drawEntry(GridInventoryEntry entry, Point pos) {
        AEKey key = entry.what();
        RenderHelper.enableGUIStandardItemLighting();
        GlStateManager.enableDepth();
        AEKeyRendering.drawInGui(mc, pos.x(), pos.y(), key);
        RenderHelper.disableStandardItemLighting();
        GlStateManager.disableDepth();
        GlStateManager.enableBlend();
        GlStateManager.color(1, 1, 1, 1);
        boolean large = AEConfig.instance().isUseLargeFonts();
        String label = craftOnly(entry) ? "+" : key.formatAmount(entry.storedAmount(), large ? AmountFormat.SLOT_LARGE_FONT : AmountFormat.SLOT);
        StackSizeRenderer.renderSizeLabel(mc.fontRenderer, pos.x(), pos.y(), label, large);
        if (entry.craftable() && !craftOnly(entry)) {
            StackSizeRenderer.renderSizeLabel(mc.fontRenderer, pos.x() - 11, pos.y() - 11, "+", false);
        }
    }

    private boolean craftOnly(GridInventoryEntry entry) {
        return entry.craftable() && (getSortDisplay() == ViewItems.CRAFTABLE || GuiScreen.isAltKeyDown() || entry.storedAmount() <= 0);
    }

    private int slotAt(Point mouse) {
        if (toolbar.contains(mouse.x(), mouse.y())) return -1;
        var start = terminal.getSlotPos(0, 0);
        int col = Math.floorDiv(mouse.x() - start.x() + 1, 18);
        int row = Math.floorDiv(mouse.y() - start.y() + 1, 18);
        return col >= 0 && col < columns && row >= 0 && row < rows ? row * columns + col : -1;
    }

    public boolean isSlot(int mx, int my) { return visible && slotAt(local(mx, my)) >= 0; }

    public @Nullable AEKey ingredientAt(int mx, int my) {
        int index = slotAt(local(mx, my));
        var entry = visible && index >= 0 && container.getLinkStatus().connected() ? repo.get(index) : null;
        return entry == null ? null : entry.what();
    }

    public long amount(AEKey key) {
        var entry = repo.getByKey(key);
        return entry == null || !container.getLinkStatus().connected() ? 0 : entry.storedAmount();
    }

    public boolean click(int mx, int my, int button) {
        if (!visible) return false;
        var mouse = local(mx, my);
        if (toolbar.click(mouse.x(), mouse.y(), button)) {
            blur();
            return true;
        }
        if (search.isMouseOver(mouse.x(), mouse.y())) {
            if (button == 1) {
                search.setText("");
                setSearch("");
            }
            search.mouseClicked(mouse.x(), mouse.y(), button);
            return true;
        }
        blur();
        if (!body().contains(mouse.x(), mouse.y())) return false;
        if (scrollbar.getBounds().contains(mouse.x(), mouse.y())) {
            scrolling = scrollbar.onMouseDown(mouse, button);
            return true;
        }
        int slot = slotAt(mouse);
        if (slot >= 0 && container.getLinkStatus().connected()) interact(slot, button);
        return true;
    }

    private void interact(int slot, int button) {
        var displayed = repo.get(slot);
        var entry = repo.resolveInteractionEntry(displayed);
        if (displayed != null && entry == null) return;
        var hand = container.getPlayerInventory().getItemStack();
        boolean shift = GuiScreen.isShiftKeyDown();
        long serial = entry == null ? -1 : entry.serial();
        if (button == 0 && entry != null && !shift && hand.isEmpty() && craftOnly(entry)) {
            container.handleInteraction(serial, InventoryAction.AUTO_CRAFT);
        } else if (button == 0 && entry != null && ContainerItemStrategies.isKeySupported(entry.what())) {
            var action = !shift ? InventoryAction.FILL_ITEM : hand.isEmpty()
                ? InventoryAction.FILL_ENTIRE_ITEM_MOVE_TO_PLAYER : InventoryAction.FILL_ENTIRE_ITEM;
            container.handleInteraction(serial, action);
        } else if (button == 1 && !hand.isEmpty() && canEmptyHeldItem()) {
            container.handleInteraction(-1, shift ? InventoryAction.EMPTY_ENTIRE_ITEM : InventoryAction.EMPTY_ITEM);
        } else if (entry == null && (hand.isEmpty() || shift)) {
            return;
        } else if (entry != null && Keyboard.isKeyDown(Keyboard.KEY_SPACE)) {
            container.handleInteraction(serial, InventoryAction.MOVE_REGION);
        } else if (button == 0) {
            container.handleInteraction(serial, shift ? InventoryAction.SHIFT_CLICK : InventoryAction.PICKUP_OR_SET_DOWN);
        } else if (button == 1) {
            container.handleInteraction(serial, shift ? InventoryAction.PICKUP_SINGLE : InventoryAction.SPLIT_OR_PLACE_SINGLE);
        } else if (button == 2 && entry != null) {
            if (entry.craftable()) container.handleInteraction(serial, InventoryAction.AUTO_CRAFT);
            else if (mc.player.capabilities.isCreativeMode) container.handleInteraction(serial, InventoryAction.CREATIVE_DUPLICATE);
        }
    }

    private boolean canEmptyHeldItem() {
        var empty = ContainerItemStrategies.getEmptyingAction(container.getPlayerInventory().getItemStack());
        return empty != null && container.isKeyVisible(empty.what());
    }

    public boolean key(char typed, int keyCode) {
        if (!typing()) return false;
        if (keyCode == Keyboard.KEY_ESCAPE || keyCode == Keyboard.KEY_RETURN) {
            blur();
            return true;
        }
        return search.textboxKeyTyped(typed, keyCode);
    }

    public boolean drag(int mx, int my, int button) {
        return visible && scrolling && scrollbar.onMouseDrag(local(mx, my), button);
    }

    public void release(int mx, int my, int button) {
        if (!scrolling || button != 0) return;
        scrollbar.onMouseUp(local(mx, my), button);
        scrolling = false;
    }

    public boolean scroll(int mx, int my, int delta) {
        Point mouse = local(mx, my);
        if (visible && toolbar.contains(mouse.x(), mouse.y())) return true;
        if (!visible || !body().contains(mouse.x(), mouse.y())) return false;
        int slot = slotAt(mouse);
        if (delta != 0 && GuiScreen.isShiftKeyDown() && slot >= 0 && container.getLinkStatus().connected()) {
            var display = repo.get(slot);
            var live = repo.resolveInteractionEntry(display);
            if (display == null || live != null) {
                for (int n = 0; n < Math.max(1, Math.abs(delta) / 120); n++) {
                    container.handleInteraction(live != null ? live.serial() : -1,
                        delta > 0 ? InventoryAction.ROLL_DOWN : InventoryAction.ROLL_UP);
                }
            }
        } else if (delta != 0) {
            scrollbar.onMouseWheel(mouse, delta);
        }
        return true;
    }

    public List<String> tooltip(int mx, int my) {
        if (!visible) return ObjectLists.emptyList();
        var mouse = local(mx, my);
        var buttonTip = toolbar.tooltip(mouse.x(), mouse.y());
        if (!buttonTip.isEmpty()) return buttonTip;
        var key = ingredientAt(mx, my);
        if (key == null) return ObjectLists.emptyList();
        var lines = new ObjectArrayList<String>();
        for (ITextComponent line : AEKeyRendering.getTooltip(key)) lines.add(line.getFormattedText());
        if (Tooltips.shouldShowAmountTooltip(key, amount(key))) {
            lines.add(Tooltips.getAmountTooltip(ButtonToolTips.StoredAmount, key, amount(key)).getFormattedText());
        }
        return lines;
    }

    @Override public SortOrder getSortBy() { return container.getConfigManager().getSetting(Settings.SORT_BY); }
    @Override public SortDir getSortDir() { return container.getConfigManager().getSetting(Settings.SORT_DIRECTION); }
    @Override public ViewItems getSortDisplay() { return container.getConfigManager().getSetting(Settings.VIEW_MODE); }
    @Override public PinDisplayMode getPinDisplayMode() { return AEConfig.instance().getPinDisplayMode(); }
    @Override public Set<AEKeyType> getSortKeyTypes() {
        return keyTypes;
    }
}
