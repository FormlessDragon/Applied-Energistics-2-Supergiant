package ae2.client.gui.starmap;

import ae2.api.client.AEKeyRendering;
import ae2.api.stacks.GenericStack;
import ae2.client.gui.GuiRenderLayers;
import ae2.client.gui.widgets.GridSelectionPopup;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.awt.Rectangle;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class StarmapPatternPicker {
    private static final int PAGE_SIZE = 36;
    private final BiConsumer<StarmapChart.Node, Boolean> select;
    private final Consumer<int[]> request;
    private final ObjectArrayList<StarmapChart.Node> choices = new ObjectArrayList<>();
    private final Rectangle bounds = new Rectangle(), previous = new Rectangle(), next = new Rectangle();
    private GridSelectionPopup<StarmapChart.Node> grid;
    private StarmapChart.Node selected;
    private Rectangle anchor;
    private int width, height, page;
    private boolean edit;

    StarmapPatternPicker(BiConsumer<StarmapChart.Node, Boolean> select, Consumer<int[]> request) {
        this.request = request;
        this.select = select;
    }

    void open(StarmapChart.Node node, Rectangle anchor, int width, int height, boolean edit) {
        choices.clear();
        for (int i = 0; i < node.variantCount(); i++) choices.add(node.variantAt(i));
        selected = node;
        this.anchor = anchor;
        this.width = width;
        this.height = height;
        this.edit = edit;
        page = node.variantIndex() / PAGE_SIZE;
        buildPage();
    }

    private void buildPage() {
        var missing = new IntArrayList();
        for (int i = page * PAGE_SIZE; i < Math.min(choices.size(), (page + 1) * PAGE_SIZE); i++) {
            var node = choices.get(i);
            if (node.definition() == null) missing.add(node.rowId);
        }
        if (!missing.isEmpty()) request.accept(missing.toIntArray());
        renderPage();
    }

    void refreshItems() {
        if (isOpen()) renderPage();
    }

    private void renderPage() {
        var entries = GridSelectionPopup.<StarmapChart.Node>entries();
        int end = Math.min(choices.size(), (page + 1) * PAGE_SIZE);
        for (int i = page * PAGE_SIZE; i < end; i++) {
            var node = choices.get(i);
            var key = node.definition();
            entries.add(GridSelectionPopup.Entry.item(node, key == null ? ItemStack.EMPTY : key.toStack(1),
                key == null ? List.of() : AEKeyRendering.getTooltip(key)));
        }
        var button = new GuiButton(0, anchor.x, anchor.y, anchor.width, anchor.height, "");
        grid = GridSelectionPopup.forButton(button, 0, 0, width, height - 22, entries, selected, choice -> {
            boolean editing = edit;
            close();
            select.accept(choice, editing);
        });
        bounds.setBounds(grid.bounds());
        if (choices.size() > PAGE_SIZE) {
            previous.setBounds(bounds.x, bounds.y + bounds.height, 20, 16);
            next.setBounds(bounds.x + bounds.width - 20, previous.y, 20, 16);
            bounds.height += 16;
        }
    }

    boolean isOpen() {
        return grid != null;
    }

    void close() {
        grid = null;
        selected = null;
        anchor = null;
        choices.clear();
    }

    Rectangle bounds() {
        return new Rectangle(bounds);
    }

    void draw(int x, int y) {
        if (!isOpen()) return;
        var mc = Minecraft.getMinecraft();
        GlStateManager.pushMatrix();
        GlStateManager.scale(2, 2, 1);
        GuiRenderLayers.beginGuiLayer();
        x /= 2;
        y /= 2;
        StarmapPanelPaint.frame(bounds.x - 1, bounds.y - 1, bounds.width + 2, bounds.height + 2);
        grid.render(mc, x, y);
        if (choices.size() > PAGE_SIZE) {
            StarmapPanelPaint.button("<", previous.x, previous.y, previous.width, previous.height, page > 0, previous.contains(x, y));
            StarmapPanelPaint.button(">", next.x, next.y, next.width, next.height, (page + 1) * PAGE_SIZE < choices.size(), next.contains(x, y));
            String pages = (page + 1) + "/" + ((choices.size() + PAGE_SIZE - 1) / PAGE_SIZE);
            mc.fontRenderer.drawString(pages, bounds.x + (bounds.width - mc.fontRenderer.getStringWidth(pages)) / 2,
                previous.y + 4, 0x404040);
        }
        GlStateManager.popMatrix();
    }

    void click(int x, int y, int button) {
        x /= 2;
        y /= 2;
        if (!bounds.contains(x, y)) {
            close();
            return;
        }
        if (button != 0) return;
        if (choices.size() > PAGE_SIZE && previous.contains(x, y)) turn(-1);
        else if (choices.size() > PAGE_SIZE && next.contains(x, y)) turn(1);
        else grid.mousePressed(x, y);
    }

    void scroll(int delta) {
        turn(-Integer.signum(delta));
    }

    private void turn(int direction) {
        int nextPage = Math.clamp(page + direction, 0, (choices.size() - 1) / PAGE_SIZE);
        if (nextPage == page) return;
        page = nextPage;
        buildPage();
    }

    List<String> tooltip(int x, int y) {
        var result = new ObjectArrayList<String>();
        for (var line : grid.getTooltip(x / 2, y / 2)) result.add(line.getFormattedText());
        return result;
    }

    @Nullable GenericStack ingredient(int x, int y) {
        var node = grid.valueAt(x / 2, y / 2);
        return node == null || node.definition() == null ? null : new GenericStack(node.definition(), 1);
    }
}
