package ae2.client.gui.starmap;

import ae2.api.client.AEKeyRendering;
import ae2.api.config.PinDisplayMode;
import ae2.api.config.Settings;
import ae2.api.config.SortDir;
import ae2.api.config.SortOrder;
import ae2.api.config.ViewItems;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKeyType;
import ae2.api.stacks.AEKeyTypes;
import ae2.client.ActionKey;
import ae2.client.Point;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.me.common.Repo;
import ae2.client.gui.me.common.RepoSlot;
import ae2.client.gui.me.common.TerminalGridInteraction;
import ae2.client.gui.me.common.TerminalGridRenderer;
import ae2.client.gui.style.GuiStyle;
import ae2.client.gui.style.GuiStyleManager;
import ae2.client.gui.style.TerminalStyle;
import ae2.client.gui.widgets.AETextField;
import ae2.client.gui.widgets.ISortSource;
import ae2.client.gui.widgets.Scrollbar;
import ae2.container.me.common.ContainerMEStorage;
import ae2.core.AEConfig;
import ae2.core.localization.ButtonToolTips;
import ae2.core.localization.GuiText;
import ae2.core.localization.Tooltips;
import ae2.core.network.InitNetwork;
import ae2.core.network.serverbound.InventoryActionPacket;
import ae2.helpers.InventoryAction;
import ae2.integration.abstraction.ItemListMod;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.inventory.ClickType;
import net.minecraft.util.text.ITextComponent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.input.Keyboard;

import java.awt.Rectangle;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Embedded ME terminal. Layout, drawing, and hit tests use native terminal pixels inside the starmap canvas.
 */
public final class StarmapTerminalPanel implements ISortSource {
    private static final float SCALE = StarmapViewport.PANEL_SCALE;
    private static String rememberedSearch = "";
    private final ObjectArrayList<RepoSlot> slots = new ObjectArrayList<>();
    private final Minecraft mc = Minecraft.getMinecraft();
    private final GuiStarmap screen;
    private final ContainerMEStorage container;
    private final GuiStyle style = GuiStyleManager.loadStyleDoc("/screens/terminals/starmap_storage.json");
    private final @NotNull TerminalStyle terminal = Objects.requireNonNull(style.getTerminalStyle(), "Missing starmap terminal style");
    private final Scrollbar scrollbar = new Scrollbar(Scrollbar.BIG);
    private final Repo repo;
    private final TerminalGridInteraction interaction;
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

    public StarmapTerminalPanel(GuiStarmap screen, ContainerMEStorage container) {
        this.screen = screen;
        this.container = container;
        this.repo = new Repo(scrollbar, this);
        this.interaction = new TerminalGridInteraction(container, repo, () -> visible && container.getLinkStatus().connected(),
            () -> getSortDisplay() == ViewItems.CRAFTABLE, () -> {
            repo.updateView();
            updateScrollbar();
        });
        repo.setRowSize(columns);
        repo.setUpdateViewListener(this::updateScrollbar);
        container.setClientRepo(repo);
        container.setGui(this::refresh);
        var field = style.getWidget("search");
        var point = field.resolve(new Rectangle(bodyWidth, terminal.getHeader().getSrcHeight()));
        this.search = new AETextField(style, mc.fontRenderer, point.x(), point.y(), field.getWidth(), field.getHeight());
        search.setMaxStringLength(128);
        search.setSearchHistoryEnabled(AEConfig.instance().isSearchHistoryEnabled());
        search.setPlaceholder(GuiText.SearchPlaceholder.getLocal());
        search.setTerminalSearchTooltip(GuiText.SearchTooltip);
        search.setResponder(this::setSearch);
        this.toolbar = new StarmapTerminalToolbar(screen, container, this::refresh,
            style.getWidget("verticalToolbar").resolve(new Rectangle(bodyWidth, 0)));
        refresh();
    }

    public void layout(int width, int height, float progress) {
        if (height != viewportHeight) {
            viewportHeight = height;
            refresh();
        }
        int start = -(int) Math.ceil(bodyWidth * (double) SCALE);
        x = Math.round(start + (width * .07f - start) * progress);
        y = Math.round(height * .43f - body().height * SCALE / 2f);
        toolbar.setViewport(new Rectangle(StarmapViewport.panelCoordinate(-x), StarmapViewport.panelCoordinate(-y),
            StarmapViewport.panelCoordinate(width), StarmapViewport.panelCoordinate(height)));
    }

    public void setVisible(boolean visible) {
        if (this.visible && !visible) {
            release(x, y, 0);
            closePopup();
            blur();
        }
        boolean opening = !this.visible && visible;
        this.visible = visible;
        if (opening) {
            if (AEConfig.instance().isRememberLastSearch() || container.isReturnedFromSubScreen()) {
                search.setText(rememberedSearch);
                setSearch(rememberedSearch);
            }
            if (AEConfig.instance().isAutoFocusSearch() && !AEConfig.instance().isUseExternalSearch())
                search.setFocused(true);
        }
    }

    public void blur() {
        rememberedSearch = search.getText();
        if (search.isFocused()) search.setFocused(false);
    }

    public boolean draggingPopup() {
        return visible && toolbar.draggingPopup();
    }

    public boolean hasSettingPopup() {
        return visible && toolbar.hasSettingPopup();
    }

    public void drawPopup(int mx, int my) {
        if (!visible) return;
        var mouse = local(mx, my);
        GlStateManager.pushMatrix();
        GlStateManager.translate(x, y, 0);
        GlStateManager.scale(SCALE, SCALE, 1);
        search.drawSearchHistory(new Rectangle(0, 0, bodyWidth, terminal.getScreenHeight(rows)), mouse.x(), mouse.y());
        toolbar.drawPopup(mouse.x(), mouse.y());
        GlStateManager.popMatrix();
    }

    public boolean closePopup() {
        return toolbar.closePopup();
    }

    public boolean typing() {
        return visible && search.isFocused();
    }

    public void tick() {
        if (!visible) return;
        repo.setPaused(AEConfig.instance().isTerminalDisplayFrozen() || GuiScreen.isShiftKeyDown());
        search.updateCursorCounter();
        search.tickKeyRepeat();
        boolean external = AEConfig.instance().isUseExternalSearch() && ItemListMod.isEnabled();
        search.setVisible(!external);
        if (external) {
            if (search.isFocused()) search.setFocused(false);
            String text = ItemListMod.getSearchText();
            if (!Objects.equals(text, repo.getSearchString())) setSearch(text);
        } else if (AEConfig.instance().isSyncWithExternalSearch() && ItemListMod.isEnabled()) {
            if (search.isFocused()) ItemListMod.setSearchText(search.getText());
            else if (ItemListMod.hasSearchFocus() && !Objects.equals(search.getText(), ItemListMod.getSearchText())) {
                search.setText(ItemListMod.getSearchText());
                setSearch(search.getText());
            }
        }
        scrollbar.tick();
    }

    private void refresh() {
        int available = (int) (StarmapViewport.from(mc).height() * .40 / SCALE);
        int minimumRows = Math.max(3, terminal.getMinimumRows(toolbar.minimumHeight()));
        int possibleRows = Math.max(minimumRows, terminal.getPossibleRows(available));
        rows = Math.max(minimumRows, AEConfig.instance().getTerminalStyle().getRows(possibleRows));
        repo.setEnabled(container.getLinkStatus().connected());
        keyTypes.clear();
        keyTypes.addAll(container.getClientKeyTypeSelection().enabledSet());
        if (keyTypes.isEmpty()) keyTypes.addAll(AEKeyTypes.getAll());
        if (slots.size() != rows * columns) {
            slots.clear();
            for (int i = 0; i < rows * columns; i++) {
                var pos = terminal.getSlotPos(i / columns, i % columns);
                slots.add(new RepoSlot(repo, i, pos.x(), pos.y()));
            }
        }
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

    private Rectangle body() {
        return new Rectangle(0, 0, bodyWidth, terminal.getScreenHeight(rows));
    }

    private Point local(int mx, int my) {
        return new Point(StarmapViewport.panelCoordinate(mx - x), StarmapViewport.panelCoordinate(my - y));
    }

    public Rectangle bounds() {
        if (!visible) return new Rectangle();
        Rectangle rect = body().union(toolbar.bounds());
        var history = search.getSearchHistoryBounds();
        if (!history.isEmpty()) rect.add(history);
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
        TerminalGridRenderer.drawBackground(terminal, repo, slots, getPinDisplayMode(), rows, bodyWidth, 0, 0);
        toolbar.drawBackground(mouse.x(), mouse.y());
        var title = style.getText().get("dialog_title");
        if (title != null) {
            var point = title.getPosition().resolve(body());
            mc.fontRenderer.drawString(title.getText().getFormattedText(), point.x(), point.y(), style.getColor(title.getColor()).toARGB());
        }
        var status = container.getLinkStatus();
        if (status.connected()) {
            Object[] entries = slots.elements();
            boolean craftable = getSortDisplay() == ViewItems.CRAFTABLE;
            for (int i = 0, size = slots.size(); i < size; i++) {
                var slot = (RepoSlot) entries[i];
                if (slot.getEntry() == null) continue;
                RenderHelper.enableGUIStandardItemLighting();
                GlStateManager.enableDepth();
                TerminalGridRenderer.drawSlot(mc, slot, craftable);
            }
            if (repo.hasPinnedRow())
                TerminalGridRenderer.drawPinDecorations(repo, slots, TerminalGridRenderer::renderRainbowBorder);
        } else {
            var description = status.statusDescription();
            if (description != null) {
                var reason = description.getFormattedText();
                mc.fontRenderer.drawStringWithShadow(reason, (bodyWidth - mc.fontRenderer.getStringWidth(reason)) / 2f,
                    body().height / 2f, 0xffffff);
            }
        }
        RenderHelper.disableStandardItemLighting();
        GlStateManager.disableDepth();
        GlStateManager.color(1, 1, 1, 1);
        int hovered = slotAt(mouse);
        if (hovered >= 0 && container.getLinkStatus().connected()) {
            screen.renderSlotHighlight(slots.get(hovered));
            GlStateManager.disableLighting();
            GlStateManager.disableDepth();
        }
        scrollbar.drawForegroundLayer(body(), mouse);
        search.drawTextBox();
        toolbar.draw(mouse.x(), mouse.y(), partialTicks);
        GlStateManager.popMatrix();
        GlStateManager.color(1, 1, 1, 1);
    }

    private int slotAt(Point mouse) {
        if (toolbar.contains(mouse.x(), mouse.y()) || search.getSearchHistoryBounds().contains(mouse.x(), mouse.y()))
            return -1;
        var start = terminal.getSlotPos(0, 0);
        int col = Math.floorDiv(mouse.x() - start.x() + 1, 18);
        int row = Math.floorDiv(mouse.y() - start.y() + 1, 18);
        return col >= 0 && col < columns && row >= 0 && row < rows ? row * columns + col : -1;
    }

    public @Nullable AEKey ingredientAt(int mx, int my) {
        int index = slotAt(local(mx, my));
        var entry = visible && index >= 0 && container.getLinkStatus().connected() ? repo.get(index) : null;
        return entry == null ? null : entry.what();
    }

    public long amount(AEKey key) {
        var entry = repo.getByKey(key);
        return entry == null || !container.getLinkStatus().connected() ? 0 : entry.storedAmount();
    }

    public boolean searchInputAt(int mx, int my) {
        var mouse = local(mx, my);
        return visible && search.getVisible()
            && (search.isMouseOver(mouse.x(), mouse.y()) || search.getSearchHistoryBounds().contains(mouse.x(), mouse.y()));
    }

    public boolean popupAt(int mx, int my) {
        var mouse = local(mx, my);
        return visible && toolbar.contains(mouse.x(), mouse.y());
    }

    public boolean clickSearchHistory(int mx, int my, int button) {
        if (!visible || !search.getVisible()) return false;
        var mouse = local(mx, my);
        return search.onSearchHistoryMouseDown(mouse.x(), mouse.y(), button);
    }

    public boolean clickPopup(int mx, int my, int button) {
        if (!visible) return false;
        var mouse = local(mx, my);
        if (!toolbar.click(mouse.x(), mouse.y(), button)) return false;
        blur();
        return true;
    }

    public boolean click(int mx, int my, int button) {
        if (!visible) return false;
        var mouse = local(mx, my);
        if (toolbar.click(mouse.x(), mouse.y(), button)) {
            blur();
            return true;
        }
        if (search.getVisible() && search.isMouseOver(mouse.x(), mouse.y())) {
            if (button == 1) {
                search.setText("");
                setSearch("");
            }
            var carried = container.getPlayerInventory().getItemStack();
            if (!carried.isEmpty()) {
                search.setText(AEBaseGui.getTextFieldInsertionText(carried, button));
                setSearch(search.getText());
                search.setFocused(true);
                search.selectAll();
            } else search.mouseClicked(mouse.x(), mouse.y(), button);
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
        var type = button == 2 ? ClickType.CLONE : GuiScreen.isShiftKeyDown() ? ClickType.QUICK_MOVE : ClickType.PICKUP;
        interaction.handleRepoSlotMouseClick(slots.get(slot), button, type);
    }

    TerminalGridInteraction interactions() {
        return interaction;
    }

    public List<Rectangle> pinAreas() {
        var result = new ObjectArrayList<Rectangle>();
        if (!visible || hasSettingPopup() || toolbar.draggingPopup()) return result;
        Object[] entries = slots.elements();
        for (int i = 0, size = slots.size(); i < size; i++) {
            var slot = (RepoSlot) entries[i];
            if (slot.isEmptyUserPinSlot()) {
                result.add(StarmapViewport.panelBounds(x, y, new Rectangle(slot.xPos, slot.yPos, 16, 16)));
            }
        }
        return result;
    }

    public boolean acceptPin(int mx, int my, AEKey key) {
        if (!visible || hasSettingPopup()) return false;
        int index = slotAt(local(mx, my));
        return index >= 0 && interaction.acceptManualPinGhost(key, slots.get(index));
    }

    public boolean canDragIngredient() {
        return container.getPlayerInventory().getItemStack().isEmpty() && !GuiScreen.isShiftKeyDown()
            && !GuiScreen.isCtrlKeyDown() && !Keyboard.isKeyDown(Keyboard.KEY_SPACE);
    }

    public boolean key(char typed, int keyCode, int mx, int my) {
        if (!visible) return false;
        if (typing()) return key(typed, keyCode);
        if (hasSettingPopup()) return false;
        int slot = slotAt(local(mx, my));
        if (slot < 0 || !container.getLinkStatus().connected()) return false;
        if (ActionKey.LOCATE_INGREDIENT_FLOW.isActiveAndMatches(keyCode)) {
            var entry = slots.get(slot).getEntry();
            if (entry != null) {
                InitNetwork.sendToServer(new InventoryActionPacket(container.windowId,
                    InventoryAction.LOCATE_ITEM_FLOW, container.inventorySlots.size(), entry.what()));
                mc.displayGuiScreen(null);
            }
            return true;
        }
        if (mc.gameSettings.keyBindPickBlock.isActiveAndMatches(keyCode)) {
            interact(slot, 2);
            return true;
        }
        return false;
    }

    public boolean key(char typed, int keyCode) {
        if (!typing()) return false;
        if (search.onSearchHistoryKey(keyCode)) return true;
        if (keyCode == Keyboard.KEY_ESCAPE || keyCode == Keyboard.KEY_RETURN) {
            blur();
            return true;
        }
        return search.textboxKeyTyped(typed, keyCode);
    }

    public boolean drag(int mx, int my, int button) {
        if (!visible) return false;
        var mouse = local(mx, my);
        if (toolbar.drag(mouse, button)) return true;
        if (search.isFocused() && button == 0) {
            int offset = search.getLineScrollOffset();
            int pixels = mouse.x() - search.getX();
            int selection = offset + mc.fontRenderer.trimStringToWidth(search.getText().substring(offset),
                Math.max(0, Math.min(pixels, search.getWidth()))).length();
            if (pixels < 0) selection = Math.max(0, offset - 1);
            else if (pixels > search.getWidth()) selection = Math.min(search.getText().length(), selection + 1);
            search.setSelectionPos(selection);
        }
        return scrolling && scrollbar.onMouseDrag(mouse, button);
    }

    public void release(int mx, int my, int button) {
        toolbar.release(local(mx, my), button);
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
        if (!buttonTip.isEmpty() || toolbar.hasSettingPopup()) return buttonTip;
        if (search.getVisible() && search.isMouseOver(mouse.x(), mouse.y())) {
            return CollectionLoops.mapImmutable(search.getTooltipMessage(), ITextComponent::getFormattedText);
        }
        var key = ingredientAt(mx, my);
        if (key == null) return ObjectLists.emptyList();
        var lines = new ObjectArrayList<String>();
        for (ITextComponent line : AEKeyRendering.getTooltip(key)) lines.add(line.getFormattedText());
        if (Tooltips.shouldShowAmountTooltip(key, amount(key))) {
            lines.add(Tooltips.getAmountTooltip(ButtonToolTips.StoredAmount, key, amount(key)).getFormattedText());
        }
        return lines;
    }

    @Override
    public SortOrder getSortBy() {
        return container.getConfigManager().getSetting(Settings.SORT_BY);
    }

    @Override
    public SortDir getSortDir() {
        return container.getConfigManager().getSetting(Settings.SORT_DIRECTION);
    }

    @Override
    public ViewItems getSortDisplay() {
        return container.getConfigManager().getSetting(Settings.VIEW_MODE);
    }

    @Override
    public PinDisplayMode getPinDisplayMode() {
        return AEConfig.instance().getPinDisplayMode();
    }

    @Override
    public Set<AEKeyType> getSortKeyTypes() {
        return keyTypes;
    }
}
