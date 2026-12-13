package ae2.client.gui.widgets;

import ae2.client.gui.GuiRenderLayers;
import ae2.client.gui.Icon;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.RenderItem;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.ITextComponent;
import org.jetbrains.annotations.Nullable;

import java.awt.Rectangle;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

public class GridSelectionPopup<T> {
    private static final int CELL_SIZE = 18;
    private static final int PADDING = 4;
    private static final int BUTTON_GAP = 2;
    private static final int BACKGROUND_COLOR = 0xAA000000;
    private static final int HOVER_COLOR = 0xFF00FF00;
    private static final int SELECTED_COLOR = 0xFF4E8F46;
    private static final int TEXT_COLOR = 0xFFFFFFFF;

    private final List<Entry<T>> entries;
    private final int columns;
    private final int rows;
    private final ISelectionHandler<T> selectionHandler;
    @Nullable
    private final T selectedValue;
    private final int x;
    private final int y;
    private int hoveredIndex = -1;

    @SuppressWarnings("unused")
    public GridSelectionPopup(int x, int y, List<Entry<T>> entries, ISelectionHandler<T> selectionHandler) {
        this(x, y, entries, null, selectionHandler);
    }

    public GridSelectionPopup(int x, int y, List<Entry<T>> entries, @Nullable T selectedValue,
                              ISelectionHandler<T> selectionHandler) {
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("entries must not be empty");
        }
        this.x = x;
        this.y = y;
        this.entries = List.copyOf(entries);
        this.columns = getColumns(this.entries.size());
        this.rows = Math.ceilDiv(this.entries.size(), this.columns);
        this.selectedValue = selectedValue;
        this.selectionHandler = Objects.requireNonNull(selectionHandler, "selectionHandler");
    }

    public static <T> GridSelectionPopup<T> forButton(GuiButton button, int guiLeft, int guiTop, int guiWidth,
                                                      int guiHeight, List<Entry<T>> entries,
                                                      ISelectionHandler<T> selectionHandler) {
        return forButton(button, guiLeft, guiTop, guiWidth, guiHeight, entries, null, selectionHandler);
    }

    public static <T> GridSelectionPopup<T> forButton(GuiButton button, int guiLeft, int guiTop, int guiWidth,
                                                      int guiHeight, List<Entry<T>> entries, @Nullable T selectedValue,
                                                      ISelectionHandler<T> selectionHandler) {
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("entries must not be empty");
        }

        int popupWidth = getWidth(entries.size());
        int popupHeight = getHeight(entries.size());
        int buttonX = button.x - guiLeft;
        int buttonY = button.y - guiTop;
        int buttonCenterX = buttonX + button.width / 2;

        int popupX = buttonCenterX < guiWidth / 2
            ? buttonX + button.width + BUTTON_GAP
            : buttonX - popupWidth - BUTTON_GAP;
        popupX = Math.clamp(popupX, 0, Math.max(0, guiWidth - popupWidth));
        int popupY = Math.clamp(buttonY, 0, Math.max(0, guiHeight - popupHeight));

        return new GridSelectionPopup<>(popupX, popupY, entries, selectedValue, selectionHandler);
    }

    private static int getWidth(int entryCount) {
        return getColumns(entryCount) * CELL_SIZE + PADDING * 2;
    }

    private static int getHeight(int entryCount) {
        int columns = getColumns(entryCount);
        return (entryCount + columns - 1) / columns * CELL_SIZE + PADDING * 2;
    }

    private static int getColumns(int entryCount) {
        return (int) Math.ceil(Math.sqrt(entryCount));
    }

    public static <T> List<Entry<T>> entries() {
        return new ObjectArrayList<>();
    }

    public void render(Minecraft minecraft, int mouseX, int mouseY) {
        this.hoveredIndex = hoveredIndex(mouseX, mouseY);
        Gui.drawRect(this.x, this.y, this.x + width(), this.y + height(), BACKGROUND_COLOR);

        for (int i = 0, size = this.entries.size(); i < size; i++) {
            drawCell(minecraft, i);
        }
    }

    public boolean mousePressed(int mouseX, int mouseY) {
        if (!contains(mouseX, mouseY)) {
            return false;
        }

        int index = hoveredIndex(mouseX, mouseY);
        if (index >= 0) {
            this.selectionHandler.select(this.entries.get(index).Value());
        }
        return true;
    }

    public Rectangle bounds() {
        return new Rectangle(x, y, width(), height());
    }

    public boolean contains(int mouseX, int mouseY) {
        return mouseX >= this.x && mouseX < this.x + width() && mouseY >= this.y && mouseY < this.y + height();
    }

    public @Nullable T valueAt(int mouseX, int mouseY) {
        int index = hoveredIndex(mouseX, mouseY);
        return index < 0 ? null : entries.get(index).Value();
    }

    public List<ITextComponent> getTooltip(int mouseX, int mouseY) {
        int index = hoveredIndex(mouseX, mouseY);
        if (index < 0) {
            return Collections.emptyList();
        }
        return this.entries.get(index).tooltipLines();
    }

    private void drawCell(Minecraft minecraft, int index) {
        int iconX = iconX(index);
        int iconY = iconY(index);
        if (Objects.equals(this.entries.get(index).Value(), this.selectedValue)) {
            Gui.drawRect(iconX, iconY, iconX + CELL_SIZE, iconY + CELL_SIZE, SELECTED_COLOR);
        }
        if (this.hoveredIndex == index) {
            Gui.drawRect(iconX, iconY, iconX + CELL_SIZE, iconY + CELL_SIZE, HOVER_COLOR);
        }

        Entry<T> entry = this.entries.get(index);
        if (!entry.itemStack().isEmpty()) {
            renderItem(minecraft, entry.itemStack(), iconX + 1, iconY + 1);
            return;
        }

        String text = entry.text();
        if (text != null) {
            drawText(minecraft, text, iconX, iconY);
            return;
        }

        Icon icon = entry.icon();
        if (icon != null) {
            icon.getBlitter().dest(iconX + 1, iconY + 1).blit();
        }
    }

    private void drawText(Minecraft minecraft, String text, int x, int y) {
        int textWidth = minecraft.fontRenderer.getStringWidth(text);
        int textX = x + (CELL_SIZE - textWidth) / 2;
        int textY = y + (CELL_SIZE - minecraft.fontRenderer.FONT_HEIGHT) / 2;
        minecraft.fontRenderer.drawStringWithShadow(text, textX, textY, TEXT_COLOR);
    }

    private void renderItem(Minecraft minecraft, ItemStack itemStack, int x, int y) {
        RenderItem itemRenderer = minecraft.getRenderItem();
        GlStateManager.pushMatrix();
        GlStateManager.translate(x, y, GuiRenderLayers.FLOATING_WINDOW);
        GlStateManager.enableDepth();
        RenderHelper.enableGUIStandardItemLighting();
        itemRenderer.renderItemAndEffectIntoGUI(itemStack, 0, 0);
        itemRenderer.renderItemOverlayIntoGUI(minecraft.fontRenderer, itemStack, 0, 0, null);
        RenderHelper.disableStandardItemLighting();
        GlStateManager.disableDepth();
        GlStateManager.popMatrix();
    }

    private int hoveredIndex(int mouseX, int mouseY) {
        int x = mouseX - this.x - PADDING;
        int y = mouseY - this.y - PADDING;
        if (x < 0 || y < 0 || x >= this.columns * CELL_SIZE || y >= this.rows * CELL_SIZE) return -1;
        int index = y / CELL_SIZE * this.columns + x / CELL_SIZE;
        return index < this.entries.size() ? index : -1;
    }

    private int iconX(int index) {
        return this.x + PADDING + index % this.columns * CELL_SIZE;
    }

    private int iconY(int index) {
        return this.y + PADDING + index / this.columns * CELL_SIZE;
    }

    private int width() {
        return this.columns * CELL_SIZE + PADDING * 2;
    }

    private int height() {
        return this.rows * CELL_SIZE + PADDING * 2;
    }

    @FunctionalInterface
    public interface ISelectionHandler<T> {
        void select(T value);
    }

    public record Entry<T>(T Value, @Nullable Icon icon, @Nullable String text, ItemStack itemStack,
                           List<ITextComponent> tooltipLines) {
        public Entry {
            Objects.requireNonNull(Value, "Value");
            Objects.requireNonNull(itemStack, "itemStack");
            tooltipLines = List.copyOf(tooltipLines);
        }

        public static <T> Entry<T> icon(T value, Icon icon, List<ITextComponent> tooltipLines) {
            return new Entry<>(value, icon, null, ItemStack.EMPTY, tooltipLines);
        }

        public static <T> Entry<T> text(T value, String text, List<ITextComponent> tooltipLines) {
            return new Entry<>(value, null, Objects.requireNonNull(text, "text"), ItemStack.EMPTY, tooltipLines);
        }

        public static <T> Entry<T> item(T value, ItemStack itemStack, List<ITextComponent> tooltipLines) {
            return new Entry<>(value, null, null, itemStack, tooltipLines);
        }
    }
}
