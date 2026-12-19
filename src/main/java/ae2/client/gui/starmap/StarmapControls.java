package ae2.client.gui.starmap;

import ae2.api.client.AEKeyRendering;
import ae2.api.stacks.AmountFormat;
import ae2.client.gui.GuiRenderLayers;
import ae2.client.gui.style.GuiStyleManager;
import ae2.client.gui.widgets.AETextField;
import ae2.core.localization.GuiText;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.resources.I18n;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.text.ITextComponent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.input.Keyboard;

import java.awt.Rectangle;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

public final class StarmapControls {
    private static final int SCALE = 2;
    private static final int TEXT = 0xd3e8f3;
    private static final int MUTED = 0x96adbe;
    private static final int GOLD = 0xedc589;
    private static final int FIELD_WIDTH = 112;
    private static final int FIELD_HEIGHT = 16;
    private static final int BUTTON_HEIGHT = 17;
    private static final int SOURCE_HEIGHT = 13;
    private static final int MAX_SOURCES = 7;
    private static final String[] FILTERS = {"all", "draft", "live"};
    private static final String[] INSTRUCTIONS = {
        "navigate", "inspect", "encode", "select", "import", "mode", "confirm", "upload", "take"
    };
    private static final int RESULT_HEIGHT = 24;
    private static final int PAGE_SIZE = 7;
    final StarmapModifierPanel modifier;
    private final FontRenderer font = Minecraft.getMinecraft().fontRenderer;
    private final IntConsumer setFilter;
    private final Runnable toggleJei;
    private final GuiStarmap screen;
    private final Rectangle resultButton = new Rectangle(), resultList = new Rectangle();
    private final Rectangle previous = new Rectangle(), next = new Rectangle();
    private final Runnable setSearch;
    private final BiConsumer<String, NBTTagCompound> send;
    private final Rectangle[] filterButtons = {new Rectangle(), new Rectangle(), new Rectangle()};
    private final Rectangle jeiButton = new Rectangle();
    private final Rectangle[] selectionButtons = {new Rectangle(), new Rectangle(), new Rectangle(), new Rectangle()};
    private final Runnable closeEditor;
    private final Rectangle helpButton = new Rectangle();
    private final Rectangle[] fields = {new Rectangle(), new Rectangle(), new Rectangle()};
    private final AETextField[] searches = new AETextField[3];
    private final Rectangle popup = new Rectangle();
    private final Rectangle closeButton = new Rectangle();
    private final Rectangle actionButton = new Rectangle();
    private final String[] filterText = new String[3];
    private final Rectangle variantButton = new Rectangle();
    StarmapChart chart;
    private boolean resultsOpen;
    private int resultOffset;
    private int virtualWidth;
    private int width;
    private int height;
    private boolean help;
    @Nullable
    private NBTTagCompound detail;
    private StarmapChart.Node detailNode;
    private int anchorX;
    private int anchorY;
    private int sourceOffset;
    private List<String> helpLines = ObjectLists.emptyList();
    private List<String> noticeLines = ObjectLists.emptyList();
    private long noticeUntil;

    public StarmapControls(GuiStarmap screen, IntConsumer setFilter, Runnable toggleJei, Runnable setSearch,
                           StarmapChart chart, BiConsumer<String, NBTTagCompound> send, Runnable closeEditor) {
        this.screen = screen;
        this.chart = chart;
        this.closeEditor = closeEditor;
        this.setFilter = setFilter;
        this.toggleJei = toggleJei;
        this.setSearch = setSearch;
        this.send = send;
        var style = GuiStyleManager.loadStyleDoc("/screens/terminals/terminal.json");
        modifier = new StarmapModifierPanel(screen, chart, style, args -> send.accept("modifySelection", args));
        for (int i = 0; i < searches.length; i++) {
            var search = new AETextField(style, font, 0, 0, FIELD_WIDTH, 12);
            search.setPlaceholder(tr(i == 0 ? "input" : i == 1 ? "output" : "provider"));
            if (i == 2)
                search.setTooltipMessage(ObjectLists.singleton(GuiText.PatternAccessTerminalProviderSearchTooltip.text()));
            else search.setTerminalSearchTooltip(i == 0 ? GuiText.PatternAccessTerminalSearchTooltipInput
                : GuiText.PatternAccessTerminalSearchTooltipOutput);
            search.setMaxStringLength(128);
            search.setResponder(_ -> searchChanged());
            searches[i] = search;
        }
    }

    private static String tr(String key, Object... args) {
        return I18n.format("gui.ae2.starmap.controls." + key, args);
    }

    private static Rectangle virtual(Rectangle rect) {
        return new Rectangle(rect.x * SCALE, rect.y * SCALE, rect.width * SCALE, rect.height * SCALE);
    }

    public void layout(int virtualWidth, int virtualHeight) {
        if (this.virtualWidth == virtualWidth && height == virtualHeight / SCALE) return;
        this.virtualWidth = virtualWidth;
        width = virtualWidth / SCALE;
        height = virtualHeight / SCALE;
        int x = centeredX(FIELD_WIDTH * 3 + 12);
        for (int i = 0; i < fields.length; i++) {
            var field = fields[i];
            field.setBounds(x, 10, FIELD_WIDTH, 12);
            searches[i].move(field.x, field.y);
            x += FIELD_WIDTH + 6;
        }
        //noinspection SuspiciousNameCombination
        previous.setBounds(fields[0].x - FIELD_HEIGHT - 3, 8, FIELD_HEIGHT, FIELD_HEIGHT);
        //noinspection SuspiciousNameCombination
        next.setBounds(fields[2].x + FIELD_WIDTH + 3, 8, FIELD_HEIGHT, FIELD_HEIGHT);
        resultButton.setBounds(next.x + next.width + 3, next.y, font.getStringWidth(tr("results")) + 10, FIELD_HEIGHT);
        resultList.setBounds(fields[0].x, next.y + next.height + 2, FIELD_WIDTH * 3 + 12, 0);
        int total = 0;
        for (int i = 0; i < selectionButtons.length; i++) {
            int w = switch (i) {
                case 0 -> Math.max(font.getStringWidth(tr("highlight")), font.getStringWidth(tr("onlyMatches")));
                case 1 -> font.getStringWidth(tr("selectAll"));
                case 2 -> font.getStringWidth(tr("selectNone"));
                default -> font.getStringWidth(tr("modify", "99999"));
            };
            selectionButtons[i].width = w + 12;
            total += w + 15;
        }
        x = centeredX(total - 3);
        for (var r : selectionButtons) {
            r.setBounds(x, 28, r.width, FIELD_HEIGHT);
            x += r.width + 3;
        }
        placeButtons();
        placePopup();
    }

    @NotNull
    public AETextField[] getSearches() {
        return searches;
    }

    private int centeredX(int logicalWidth) {
        return Math.round((virtualWidth / (float) SCALE - logicalWidth) / 2);
    }

    private void placeButtons() {
        int groupWidth = 0;
        for (int i = 0; i < FILTERS.length; i++) {
            filterText[i] = tr(FILTERS[i]);
            filterButtons[i].width = Math.max(39, font.getStringWidth(filterText[i]) + 12);
            groupWidth += filterButtons[i].width;
        }
        int jeiWidth = Math.max(31, font.getStringWidth(tr("jei")) + 12);
        int gap = 6;
        groupWidth += 2 * (filterButtons.length - 1) + gap + jeiWidth + 24;
        int x = centeredX(groupWidth);
        int y = height - 8 - BUTTON_HEIGHT;
        for (var button : filterButtons) {
            button.setBounds(x, y, button.width, BUTTON_HEIGHT);
            x += button.width + 2;
        }
        jeiButton.setBounds(x - 2 + gap, y, jeiWidth, BUTTON_HEIGHT);
        helpButton.setBounds(jeiButton.x + jeiWidth + 6, y, 18, BUTTON_HEIGHT);
    }

    public void draw(int mouseX, int mouseY, int filter, boolean jei) {
        int x = mouseX / SCALE;
        int y = mouseY / SCALE;
        modifier.layout(width, height);
        GlStateManager.pushMatrix();
        try {
            GlStateManager.scale(SCALE, SCALE, 1);
            GlStateManager.disableDepth();
            GlStateManager.disableLighting();
            for (var search : searches) search.drawTextBox();
            for (int i = 0; i < FILTERS.length; i++) {
                drawButton(filterButtons[i], filterText[i], i == filter, x, y);
            }
            drawButton(jeiButton, tr("jei"), jei, x, y);
            drawButton(helpButton, "?", help, x, y);
            drawButton(selectionButtons[0], tr(chart.resultsOnly() ? "onlyMatches" : "highlight"), chart.resultsOnly(), x, y);
            drawButton(selectionButtons[1], tr("selectAll"), false, x, y);
            drawButton(selectionButtons[2], tr("selectNone"), false, x, y);
            var edit = selectionButtons[3];
            StarmapPanelPaint.button(tr("modify", chart.selectionSize()), edit.x, edit.y, edit.width, edit.height,
                chart.selectionSize() > 0, edit.contains(x, y));
            if (chart.hasMatches()) {
                drawButton(previous, "<", false, x, y);
                drawButton(next, ">", false, x, y);
                drawButton(resultButton, tr("results"), resultsOpen, x, y);
            } else if (chart.searching()) {
                String text = tr(chart.searchReady() ? "noMatch" : "loadingSearch");
                font.drawStringWithShadow(text, (width - font.getStringWidth(text)) / 2f, 48, MUTED);
            }
            if (detail != null || help) {
                GuiRenderLayers.beginGuiLayer();
                drawPopup(x, y);
            }
            if (resultsOpen && chart.hasMatches()) {
                GuiRenderLayers.beginGuiLayer();
                drawResults(x, y);
            }
            if (modifier.isOpen()) {
                GuiRenderLayers.beginGuiLayer();
                modifier.draw(x, y);
            }
            if (System.currentTimeMillis() < noticeUntil) drawNotice();
        } finally {
            GlStateManager.popMatrix();
        }
    }

    private void drawButton(Rectangle bounds, String label, boolean active, int mx, int my) {
        StarmapPanelPaint.button(label, bounds.x, bounds.y, bounds.width, bounds.height, true,
            active || bounds.contains(mx, my));
    }

    private void drawNotice() {
        int w = 0;
        for (String line : noticeLines) w = Math.max(w, font.getStringWidth(line));
        int h = noticeLines.size() * (font.FONT_HEIGHT + 2) + 10;
        var bounds = new Rectangle((width - w - 14) / 2, jeiButton.y - h - 4, w + 14, h);
        StarmapChromeSkin.panel(bounds);
        int y = bounds.y + 5;
        for (String line : noticeLines) {
            font.drawStringWithShadow(line, bounds.x + 7, y, TEXT);
            y += font.FONT_HEIGHT + 2;
        }
    }

    public void notice(String localizedText) {
        noticeLines = font.listFormattedStringToWidth(localizedText, Math.clamp(width - 36, 60, 360));
        noticeUntil = System.currentTimeMillis() + 3500L + Math.min(6500L, noticeLines.size() * 650L);
    }

    public void detail(NBTTagCompound event, StarmapChart.Node node, int x, int y) {
        resultsOpen = false;
        this.help = false;
        this.detail = event;
        this.detailNode = node;
        this.sourceOffset = 0;
        anchorX = x / SCALE;
        anchorY = y / SCALE;
        placePopup();
    }

    public void anchorDetail(StarmapChart.Node node) {
        if (detail == null) return;
        detailNode = node;
        int x = (int) node.screenX(), y = (int) node.screenY();
        if (anchorX == x / SCALE && anchorY == y / SCALE) return;
        anchorX = x / SCALE;
        anchorY = y / SCALE;
        placePopup();
    }

    public void closeDetail() {
        detail = null;
        detailNode = null;
    }

    public boolean closePopup() {
        if (modifier.isOpen()) {
            modifier.close();
            return true;
        }
        if (resultsOpen) {
            resultsOpen = false;
            return true;
        }
        if (!help && detail == null) return false;
        help = false;
        closeDetail();
        return true;
    }

    private boolean material() {
        return detail != null && detail.getBoolean("material");
    }

    private boolean draft() {
        return detail != null && detail.getBoolean("draft");
    }

    private NBTTagList sources() {
        return Objects.requireNonNull(detail).getTagList("sources", 10);
    }

    private void placePopup() {
        if (help) {
            int w = Math.min(width - 18, 326);
            var lines = new ObjectArrayList<String>();
            for (String instruction : INSTRUCTIONS) {
                lines.addAll(font.listFormattedStringToWidth(tr("help." + instruction), w - 16));
            }
            helpLines = lines;
            int h = 28 + lines.size() * (font.FONT_HEIGHT + 4);
            popup.setBounds(centeredX(w), helpButton.y - h - 4, w, h);
        } else if (detail != null) {
            int w = Math.min(width - 16, 207);
            int n = material() || draft() ? 0 : sources().tagCount();
            int h = 46 + Math.min(MAX_SOURCES, n) * SOURCE_HEIGHT + (material() ? 0 : BUTTON_HEIGHT + 3);
            int x = anchorX + 17;
            if (x + w > width - 6) x = anchorX - w - 17;
            int y = Math.max(28, Math.min(anchorY - 8, helpButton.y - h - 5));
            popup.setBounds(Math.max(6, Math.min(x, width - w - 6)), y, w, h);
        } else {
            return;
        }
        variantButton.setBounds(popup.x + popup.width - 90, popup.y + 4, 68, 13);
        closeButton.setBounds(popup.x + popup.width - 18, popup.y + 4, 14, 12);
        actionButton.setBounds(popup.x + 8, popup.y + popup.height - BUTTON_HEIGHT - 6, popup.width - 16, BUTTON_HEIGHT);
    }

    private void drawPopup(int x, int y) {
        StarmapChromeSkin.panel(popup);
        boolean variants = !help && detailNode.canSwitchVariant();
        String heading = help ? tr("help") : detailNode.item().getDisplayName().getFormattedText();
        if (variants) drawButton(variantButton, tr("variant", detailNode.variantCount()), false, x, y);
        font.drawStringWithShadow(font.trimStringToWidth(heading, popup.width - (variants ? 101 : 29)), popup.x + 7, popup.y + 7, TEXT);
        drawButton(closeButton, "×", false, x, y);
        int rowY = popup.y + 23;
        int left = popup.x + 8;
        if (help) {
            for (String line : helpLines) {
                font.drawStringWithShadow(line, left, rowY, MUTED);
                rowY += font.FONT_HEIGHT + 4;
            }
        } else if (detail != null && material()) {
            font.drawStringWithShadow(tr("stock", detail.getLong("stock")), left, rowY, GOLD);
        } else {
            var list = sources();
            int last = Math.min(sourceOffset + MAX_SOURCES, list.tagCount());
            String subtitle = draft() ? tr("saved") : tr("providers");
            if (!draft() && list.tagCount() > MAX_SOURCES) {
                subtitle += "  " + (sourceOffset + 1) + "–" + last + "/" + list.tagCount();
            }
            font.drawStringWithShadow(subtitle, left, rowY, MUTED);
            rowY += SOURCE_HEIGHT;
            for (int i = sourceOffset; i < last; i++) {
                var source = list.getCompoundTagAt(i);
                String count = "×" + source.getInteger("count");
                boolean readOnly = source.getBoolean("readonly");
                if (readOnly) count += " " + tr("readOnly");
                int end = popup.x + popup.width - 8;
                font.drawStringWithShadow(count, end - font.getStringWidth(count), rowY, readOnly ? GOLD : MUTED);
                String name = font.trimStringToWidth(source.getString("name"), end - left - font.getStringWidth(count) - 5);
                font.drawStringWithShadow(name, left, rowY, TEXT);
                rowY += SOURCE_HEIGHT;
            }
            drawButton(actionButton, tr(draft() ? "remove" : "extract"), false, x, y);
        }
    }

    private void updateResultBounds() {
        int count = chart.matchCount();
        resultOffset = Math.clamp(resultOffset, 0, Math.max(0, count - PAGE_SIZE));
        resultList.height = 8 + Math.min(count, PAGE_SIZE) * RESULT_HEIGHT + (count > PAGE_SIZE ? BUTTON_HEIGHT : 0);
        if (count == 0) resultsOpen = false;
    }

    private int resultAt(int x, int y) {
        if (!resultsOpen || !resultList.contains(x, y)) return -1;
        int row = Math.floorDiv(y - resultList.y - 4, RESULT_HEIGHT);
        return row >= 0 && row < Math.min(PAGE_SIZE, chart.matchCount()) ? resultOffset + row : -1;
    }

    private Rectangle resultPageButton(boolean forward) {
        return new Rectangle(resultList.x + (forward ? resultList.width - 23 : 5),
            resultList.y + 4 + PAGE_SIZE * RESULT_HEIGHT, 18, BUTTON_HEIGHT);
    }

    private void drawResults(int x, int y) {
        StarmapChromeSkin.panel(resultList);
        int left = resultList.x + 5;
        for (int row = 0; row < Math.min(chart.matchCount(), PAGE_SIZE); row++) {
            int index = resultOffset + row;
            var node = chart.matchAt(index);
            int top = resultList.y + 4 + row * RESULT_HEIGHT;
            AEKeyRendering.drawInGui(Minecraft.getMinecraft(), left, top + 3, node.item());
            String kind = tr(node.draft() ? "draft" : "live");
            int right = resultList.x + resultList.width - 6;
            int labelX = right - font.getStringWidth(kind);
            font.drawStringWithShadow(kind, labelX, top + 1, MUTED);
            String name = node.item().getDisplayName().getUnformattedText() + " ×" + node.item().formatAmount(node.amount(), AmountFormat.SLOT);
            int color = resultAt(x, y) == index || chart.isCurrentMatch(node) ? GOLD : TEXT;
            font.drawStringWithShadow(font.trimStringToWidth(name, labelX - left - 24), left + 20, top + 1, color);
            String inputs = tr("resultInputs", node.ingredients());
            font.drawStringWithShadow(font.trimStringToWidth(inputs, right - left - 20), left + 20, top + 12, MUTED);
        }
        if (chart.matchCount() > PAGE_SIZE) {
            var back = resultPageButton(false);
            var forward = resultPageButton(true);
            drawButton(back, "<", false, x, y);
            drawButton(forward, ">", false, x, y);
            String range = (resultOffset + 1) + "–" + (resultOffset + PAGE_SIZE) + " / " + chart.matchCount();
            font.drawStringWithShadow(range, (int) resultList.getCenterX() - font.getStringWidth(range) / 2f,
                back.y + 4, MUTED);
        }
    }

    boolean clickMatch(int mouseX, int mouseY, int button) {
        int x = mouseX / SCALE, y = mouseY / SCALE;
        updateResultBounds();
        if (modifier.isOpen() || !chart.hasMatches()) return false;
        if (resultButton.contains(x, y)) {
            if (button == 0) {
                resultsOpen = !resultsOpen;
                resultOffset = Math.max(0, chart.currentMatchIndex() / PAGE_SIZE * PAGE_SIZE);
                updateResultBounds();
                closeDetail();
                help = false;
            }
            return true;
        }
        if (previous.contains(x, y) || next.contains(x, y)) {
            if (button == 0) {
                chart.stepMatch(previous.contains(x, y) ? -1 : 1);
                if (resultsOpen) {
                    resultOffset = Math.max(0, chart.currentMatchIndex() / PAGE_SIZE * PAGE_SIZE);
                    updateResultBounds();
                }
            }
            return true;
        }
        if (resultsOpen && resultList.contains(x, y)) {
            if (button != 0) return true;
            int index = resultAt(x, y);
            if (index >= 0) {
                chart.jumpToMatch(index);
                resultsOpen = false;
            } else if (chart.matchCount() > PAGE_SIZE) {
                if (resultPageButton(false).contains(x, y)) resultOffset -= PAGE_SIZE;
                if (resultPageButton(true).contains(x, y)) resultOffset += PAGE_SIZE;
                updateResultBounds();
            }
            return true;
        }
        if (!fields[0].contains(x, y) && !fields[1].contains(x, y)) resultsOpen = false;
        return false;
    }

    public boolean click(int mouseX, int mouseY, int button) {
        int x = mouseX / SCALE;
        int y = mouseY / SCALE;
        if (modifier.isOpen() && modifier.bounds().contains(x, y)) {
            modifier.click(x, y, button);
            return true;
        }
        if (modifier.isOpen()) modifier.blur();
        for (int i = 0; i < selectionButtons.length; i++) {
            if (!selectionButtons[i].contains(x, y)) continue;
            if (button == 0) {
                blurSearch();
                switch (i) {
                    case 0 -> {
                        closeDetail();
                        chart.toggleSearchMode();
                    }
                    case 1 -> chart.selectVisible();
                    case 2 -> {
                        chart.clearSelection();
                        modifier.close();
                    }
                    case 3 -> {
                        if (chart.selectionSize() > 0) {
                            closeEditor.run();
                            closeDetail();
                            help = resultsOpen = false;
                            modifier.open();
                            modifier.layout(width, height);
                        }
                    }
                }
            }
            return true;
        }
        if (jeiButton.contains(x, y)) {
            if (button == 0) toggleJei.run();
            return true;
        }
        for (int i = 0; i < fields.length; i++) {
            if (!fields[i].contains(x, y)) continue;
            blurSearch();
            var field = searches[i];
            field.setFocused(true);
            screen.prefetchSearch();
            if (button == 1) {
                field.setText("");
                searchChanged();
            } else if (button == 0) {
                field.mouseClicked(x, y, button);
            }
            return true;
        }
        blurSearch();
        if ((detail != null || help) && popup.contains(x, y)) {
            if (!help && detailNode.canSwitchVariant() && variantButton.contains(x, y)) {
                if (button == 0 || button == 1) screen.choosePattern(detailNode, virtual(variantButton), false);
            } else if (button == 0 && closeButton.contains(x, y)) closePopup();
            else if (button == 0 && detail != null && !material() && actionButton.contains(x, y)) {
                var args = new NBTTagCompound();
                args.setTag("definition", detail.getCompoundTag("definition").copy());
                args.setBoolean("draft", draft());
                send.accept(draft() ? "remove" : "extract", args);
                closeDetail();
            }
            return true;
        }
        if (helpButton.contains(x, y)) {
            if (button == 0) {
                closeDetail();
                help = !help;
                placePopup();
            }
            return true;
        }
        for (int i = 0; i < filterButtons.length; i++) {
            if (filterButtons[i].contains(x, y)) {
                if (button == 0) setFilter.accept(i);
                return true;
            }
        }
        return false;
    }

    String searchText(int index) {
        return searches[index].getText();
    }

    private void searchChanged() {
        setSearch.run();
        resultOffset = 0;
        updateResultBounds();
    }

    public boolean key(char typed, int key) {
        if (modifier.key(typed, key)) return true;
        if (key == Keyboard.KEY_ESCAPE && resultsOpen) {
            resultsOpen = false;
            return true;
        }
        for (int i = 0; i < searches.length; i++) {
            var search = searches[i];
            if (!search.isFocused()) continue;
            if (key == Keyboard.KEY_ESCAPE || key == Keyboard.KEY_RETURN || key == Keyboard.KEY_NUMPADENTER)
                blurSearch();
            else if (key == Keyboard.KEY_TAB) {
                search.setFocused(false);
                screen.prefetchSearch();
                searches[Math.floorMod(i + (Keyboard.isKeyDown(Keyboard.KEY_LSHIFT) || Keyboard.isKeyDown(Keyboard.KEY_RSHIFT) ? -1 : 1), searches.length)].setFocused(true);
            } else {
                search.textboxKeyTyped(typed, key);
            }
            return true;
        }
        return false;
    }

    public boolean scroll(int mouseX, int mouseY, int delta) {
        if (resultsOpen && resultList.contains(mouseX / SCALE, mouseY / SCALE)) {
            resultOffset -= Integer.signum(delta);
            updateResultBounds();
            return true;
        }
        if (detail == null && !help || !popup.contains(mouseX / SCALE, mouseY / SCALE)) return false;
        if (!help && !material() && !draft()) {
            int max = Math.max(0, sources().tagCount() - MAX_SOURCES);
            sourceOffset = Math.clamp(sourceOffset - Integer.signum(delta), 0, max);
        }
        return true;
    }

    public void tick() {
        updateResultBounds();
        for (var field : searches) field.updateCursorCounter();
        if (modifier.typing()) modifier.tick();
    }

    public boolean isTyping() {
        return modifier.typing() || searches[0].isFocused() || searches[1].isFocused() || searches[2].isFocused();
    }

    public void blurSearch() {
        for (var field : searches) {
            if (field.isFocused()) field.setFocused(false);
        }
    }

    public Rectangle jeiToggleBounds() {
        return virtual(jeiButton);
    }

    public boolean jeiToggleAt(int x, int y) {
        return jeiButton.contains(x / SCALE, y / SCALE);
    }

    public boolean contains(int x, int y) {
        int localX = x / SCALE;
        int localY = y / SCALE;
        if (modifier.isOpen() && modifier.bounds().contains(localX, localY)) return true;
        for (var r : selectionButtons) if (r.contains(localX, localY)) return true;
        if (resultsOpen && resultList.contains(localX, localY)) return true;
        if ((detail != null || help) && popup.contains(localX, localY)) return true;
        if (jeiButton.contains(localX, localY) || helpButton.contains(localX, localY)) return true;
        if (chart.hasMatches() && (previous.contains(localX, localY) || next.contains(localX, localY) || resultButton.contains(localX, localY)))
            return true;
        for (var field : fields) if (field.contains(localX, localY)) return true;
        for (var filter : filterButtons) if (filter.contains(localX, localY)) return true;
        return false;
    }

    public List<Rectangle> exclusionAreas() {
        var result = new ObjectArrayList<Rectangle>();
        for (var r : selectionButtons) result.add(virtual(r));
        if (modifier.isOpen()) result.add(virtual(modifier.bounds()));
        if (chart.hasMatches()) {
            result.add(virtual(previous));
            result.add(virtual(next));
            result.add(virtual(resultButton));
            if (resultsOpen) result.add(virtual(resultList));
        }
        for (var rect : fields) result.add(virtual(rect));
        for (var rect : filterButtons) result.add(virtual(rect));
        result.add(virtual(jeiButton));
        result.add(virtual(helpButton));
        if (detail != null || help) result.add(virtual(popup));
        return result;
    }

    public List<String> tooltip(int mouseX, int mouseY) {
        int x = mouseX / SCALE;
        int y = mouseY / SCALE;
        if (modifier.isOpen() && modifier.bounds().contains(x, y)) {
            return modifier.tooltip(x, y);
        }
        if (selectionButtons[1].contains(x, y))
            return ObjectLists.singleton(tr(chart.searching() ? "allMatches" : "allVisible"));
        if (jeiButton.contains(x, y)) return ObjectLists.singleton(tr("jei.tip"));
        if (helpButton.contains(x, y)) return ObjectLists.singleton(tr("help"));
        if (chart.hasMatches()) {
            int row = resultAt(x, y);
            if (row >= 0) {
                var node = chart.matchAt(row);
                var lines = new ObjectArrayList<String>();
                lines.addAll(font.listFormattedStringToWidth(tr("resultOutputs", node.products()), width / 2));
                lines.addAll(font.listFormattedStringToWidth(tr("resultInputs", node.ingredients()), width / 2));
                return lines;
            }
            if (previous.contains(x, y)) return ObjectLists.singleton(tr("previous"));
            if (next.contains(x, y)) return ObjectLists.singleton(tr("next"));
        }
        for (var search : searches) {
            if (search.isMouseOver(x, y))
                return CollectionLoops.mapImmutable(search.getTooltipMessage(), ITextComponent::getFormattedText);
        }
        if (detail != null && detailNode.canSwitchVariant() && variantButton.contains(x, y))
            return ObjectLists.singleton(tr("chooseVariant"));
        if (detail != null && !draft() && !material() && popup.contains(x, y)) {
            int offset = y - popup.y - 23 - SOURCE_HEIGHT;
            int index = sourceOffset + Math.floorDiv(offset, SOURCE_HEIGHT);
            if (offset >= 0 && index < Math.min(sourceOffset + MAX_SOURCES, sources().tagCount())) {
                return ObjectLists.singleton(sources().getCompoundTagAt(index).getString("name"));
            }
        }
        return ObjectLists.emptyList();
    }
}
