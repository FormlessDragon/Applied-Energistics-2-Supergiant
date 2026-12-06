package ae2.client.gui.starmap;

import ae2.api.client.AEKeyRendering;
import ae2.api.client.starmap.StarmapClientEditors;
import ae2.api.client.starmap.StarmapEditorPanel;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.starmap.StarmapEncoder;
import ae2.api.starmap.StarmapEncoders;
import ae2.api.starmap.StarmapPatternForm;
import ae2.client.Point;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.Icon;
import ae2.client.gui.me.patternaccess.ProviderSelectionOverlay;
import ae2.client.gui.me.patternencode.PatternUploadButton;
import ae2.client.gui.style.Blitter;
import ae2.client.gui.style.GuiStyle;
import ae2.client.gui.style.GuiStyleManager;
import ae2.container.SlotSemantic;
import ae2.container.SlotSemantics;
import ae2.container.me.starmap.ContainerStarmap;
import ae2.container.slot.AppEngSlot;
import ae2.container.slot.SlotBackgroundIcon;
import ae2.core.definitions.AEItems;
import ae2.core.localization.ButtonToolTips;
import ae2.util.CollectionLoops;
import ae2.util.ConfigInventory;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.resources.I18n;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.text.ITextComponent;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.BufferUtils;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GL11;

import java.awt.Rectangle;
import java.nio.IntBuffer;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** The editor has its own fixed pixel scale inside the dispatcher's virtual viewport. */
public final class StarmapEditorPanels {
    private static final float UNIT = StarmapViewport.PANEL_SCALE;
    private static final int WIDTH = 176, HEIGHT = 108, MENU_ROWS = 7;
    // Local y=4 is the first row of the native encoding footer (pattern.png, y=71).
    private static final Rectangle BOARD = new Rectangle(8, 19, 124, 66);
    private static final Rectangle VARIANT = new Rectangle(102, 4, 63, 12);
    private static final Rectangle MODE = new Rectangle(173, 10, 22, 22);
    private static final Rectangle LOCATE = new Rectangle(120, 89, 47, 12);
    private final Rectangle body = new Rectangle(0, 0, WIDTH, HEIGHT);
    private final GuiStarmap screen;
    private final GuiStyle encodingStyle = GuiStyleManager.loadStyleDoc("/screens/terminals/pattern_encoding_terminal.json");
    private final Blitter encodingFooter = Objects.requireNonNull(encodingStyle.getTerminalStyle(), "Missing pattern encoding terminal style").getBottom();
    private final Rectangle footerBounds = new Rectangle(0, 4, encodingFooter.getSrcWidth(), encodingFooter.getSrcHeight());
    private final ConfigInventory footerInventory = ConfigInventory.configStacks(2).allowOverstacking(true).build();
    private final AppEngSlot blankSlot = footerSlot(0, SlotSemantics.BLANK_PATTERN, SlotBackgroundIcon.BLANK_PATTERN);
    private final AppEngSlot resultSlot = footerSlot(1, SlotSemantics.ENCODED_PATTERN, SlotBackgroundIcon.ENCODED_PATTERN);

    private AppEngSlot footerSlot(int index, SlotSemantic semantic, SlotBackgroundIcon icon) {
        var pos = encodingStyle.getSlots().get(semantic.id()).resolve(footerBounds);
        var slot = new AppEngSlot(footerInventory.createGuiWrapper(), index, pos.x(), pos.y());
        slot.setBackgroundIcon(icon);
        return slot;
    }


    private final Rectangle uploadBounds = new Rectangle(
            (blankSlot.xPos + resultSlot.xPos + 16 - PatternUploadButton.SIZE) / 2,
            (blankSlot.yPos + resultSlot.yPos + 16 - PatternUploadButton.SIZE) / 2,
            PatternUploadButton.SIZE, PatternUploadButton.SIZE);
    private final Rectangle saveBounds = new Rectangle(108, 89, 59, 14);

    private enum Menu {
        NONE,
        TYPES
    }

    private final ProviderSelectionOverlay<?> picker;
    private final Minecraft mc = Minecraft.getMinecraft();
    private final PatternUploadButton uploadButton;
    private boolean uploadPressed;
    private String uploadTarget;
    private StarmapPatternForm targetForm;
    private int targetRevision;
    private long nextTargetQuery;

    private final ContainerStarmap container;
    private final BiConsumer<String, NBTTagCompound> send;
    private final Consumer<AEItemKey> locate;
    private StarmapPatternForm base, form;
    private StarmapEditorPanel board;
    private AEItemKey definition;
    private AEItemKey duplicate;
    private int writable, readOnly;
    private long blanks;
    private String origin;
    private Menu menu = Menu.NONE;
    private int first, menuCursor;
    private boolean awaitingTargets, keyboardSelection;
    private StarmapPatternForm requestedTargets;
    private ItemStack preview = ItemStack.EMPTY;
    private int previewRevision;
    private long previewAt;
    private boolean previewQueued;
    private GenericStack result;
    private int left, top, displayWidth, displayHeight;
    private StarmapViewport viewport;
    private final IntBuffer clipBuffer = BufferUtils.createIntBuffer(16);

    public StarmapEditorPanels(
            GuiStarmap screen, Consumer<AEItemKey> locate) {
        this.screen = screen;
        uploadButton = new PatternUploadButton(this::upload, this::uploadTargetTooltip);
        var container = screen.getContainer();
        picker = new ProviderSelectionOverlay<>(screen);

        this.container = container;
        this.send = container::sendCommand;
        this.locate = locate;
    }

    private static String label(String key, Object... args) {
        return I18n.format("gui.ae2.StarmapEditor." + key, args);
    }

    public void open(
            String origin,
            @Nullable AEItemKey definition,
            StarmapPatternForm form,
            int writable,
            int readonly,
            @Nullable AEItemKey duplicate) {
        uploadTarget = null;
        targetForm = null;
        targetRevision++;
        this.definition = definition;
        this.origin = origin;
        this.base = form;
        this.form = form;
        this.writable = writable;
        this.readOnly = readonly;
        this.duplicate = duplicate;
        resetMenu();
        createBoard();
        if (definition == null) {
            preview();
        } else {
            previewRevision++;
            previewQueued = false;
            setPreview(definition.toStack(1));
        }
    }

    @Nullable State snapshot() {
        return isOpen() ? new State(origin, definition, base, form, duplicate) : null;
    }

    boolean restore(State state, boolean scratch) {
        if (!scratch && (!Objects.equals(definition, state.definition()) || !base.equals(state.base()))) return false;
        if (scratch) base = state.base();
        form = state.form();
        duplicate = state.duplicate();
        createBoard();
        preview();
        return true;
    }

    record State(String origin, @Nullable AEItemKey definition, StarmapPatternForm base,
                 StarmapPatternForm form, @Nullable AEItemKey duplicate) {
        boolean resumesSource() {
            return "live".equals(origin) || "readonly".equals(origin) || "draft".equals(origin);
        }
    }

    public void close() {
        blurText();
        base = null;
        form = null;
        board = null;
        context = null;
        duplicate = null;
        previewQueued = false;
        setPreview(ItemStack.EMPTY);
        resetMenu();
    }

    public boolean isOpen() {
        return form != null;
    }

    public @Nullable StarmapPatternForm form() {
        return form;
    }

    public void updateCounts(int writable, int readonly) {
        this.writable = writable;
        this.readOnly = readonly;
    }

    public void setBlankCount(long count) {
        if (blanks == count) return;
        blanks = Math.max(0, count);
        footerInventory.setStack(0, blanks > 0 ? new GenericStack(AEItemKey.of(AEItems.BLANK_PATTERN.asItem()), blanks) : null);
    }

    private @Nullable StarmapChart.Node variant() {
        if (definition == null || !("live".equals(origin) || "readonly".equals(origin) || "draft".equals(origin))) return null;
        var node = screen.editorVariant(definition, "draft".equals(origin));
        return node != null && node.canSwitchVariant() ? node : null;
    }

    private boolean locked() {
        return "readonly".equals(origin) || ("live".equals(origin) && writable == 0);
    }

    private boolean needsConfirm() {
        return ("draft".equals(origin) || "live".equals(origin))
                && !base.equals(form);
    }

    private boolean canCopy() {
        return !preview.isEmpty() && !needsConfirm();
    }

    private boolean canUpload() {
        return !preview.isEmpty() && !(locked() && needsConfirm());
    }

    private void resetMenu() {
        uploadPressed = false;
        picker.close();
        menu = Menu.NONE;
        first = 0;
        menuCursor = 0;
        awaitingTargets = false;
        keyboardSelection = false;
        requestedTargets = null;
    }

    ProviderSelectionOverlay<?> providerPicker() {
        return picker;
    }

    public void targets(String mappingText, boolean processing) {
        if (!isOpen() || !awaitingTargets || !form.equals(requestedTargets)) {
            container.closeProviderSelection();
            return;
        }
        awaitingTargets = false;
        picker.open("", mappingText, processing);
    }

    private void createBoard() {
        blurText();
        context = new BoardContext();
        board = StarmapClientEditors.create(form.type());
        if (board == null) {
            var localFooter = new Rectangle(footerBounds);
            localFooter.translate(-BOARD.x, -BOARD.y);
            board = new StarmapRecipeBoard(form.type().equals(StarmapEncoders.CRAFTING), () -> result,
                context, screen, encodingStyle, localFooter);
        }
    }

    private void preview() {
        previewRevision++;
        boolean builtin = form.type().equals(StarmapEncoders.CRAFTING)
            || form.type().equals(StarmapEncoders.PROCESSING);
        previewQueued = !builtin;
        if (previewQueued) {
            setPreview(ItemStack.EMPTY);
            previewAt = System.nanoTime() + 90_000_000L;
        } else {
            var type = StarmapEncoders.get(form.type());
            setPreview(Objects.requireNonNull(type).encode(mc.world, form));
        }
    }

    private void requestQueuedPreview() {
        if (!previewQueued || System.nanoTime() - previewAt < 0) return;
        previewQueued = false;
        var args = new NBTTagCompound();
        args.setInteger("revision", previewRevision);
        args.setTag("form", form.save());
        send.accept("preview", args);
    }

    public void acceptPreview(int revision, @Nullable AEItemKey definition) {
        if (!isOpen() || revision != previewRevision) return;
        setPreview(definition == null ? ItemStack.EMPTY : definition.toStack(1));
    }

    private void setPreview(ItemStack stack) {
        preview = stack;
        footerInventory.setStack(1, GenericStack.fromItemStack(stack));
        result = null;
        if (!preview.isEmpty() && form.type().equals(StarmapEncoders.CRAFTING)) {
            var pattern = PatternDetailsHelper.decodePattern(preview, mc.world);
            if (pattern != null) result = pattern.getPrimaryOutput();
        }
    }

    private StarmapEditorPanel.Context context;

    private final class BoardContext implements StarmapEditorPanel.Context {
        public StarmapPatternForm form() { return form; }
        public int width() { return BOARD.width; }
        public int height() { return BOARD.height; }
        public boolean readOnly() { return this != context || !isOpen() || locked(); }

        public void setForm(StarmapPatternForm next) {
            if (readOnly() || !next.type().equals(form.type())) return;
            form = next;
            resetMenu();
            preview();
        }
    }

    private String name(ResourceLocation type) {
        if (type.equals(StarmapEncoders.CRAFTING)) return I18n.format("gui.ae2.CraftingPattern");
        if (type.equals(StarmapEncoders.PROCESSING))
            return I18n.format("gui.ae2.ProcessingPattern");
        String key = "starmap.encoder." + type.getNamespace() + "." + type.getPath();
        return I18n.hasKey(key) ? I18n.format(key) : type.toString();
    }

    private void select(ResourceLocation id) {
        resetMenu();
        if (id.equals(form.type())) return;
        if (locked()) origin = "copy";
        var inputs = inputsFor(id);
        var outputs = form.outputs();
        if (form.type().equals(StarmapEncoders.CRAFTING) && result != null)
            outputs = ObjectLists.singleton(result);
        form = new StarmapPatternForm(id, inputs, outputs, new NBTTagCompound());
        createBoard();
        preview();
    }

    private List<GenericStack> inputsFor(ResourceLocation id) {
        List<GenericStack> inputs = form.inputs();
        if (id.equals(StarmapEncoders.CRAFTING)) {
            var grid = new ObjectArrayList<GenericStack>();
            for (int i = 0; i < Math.min(9, inputs.size()); i++) {
                var v = inputs.get(i);
                grid.add(
                        v == null || !(v.what() instanceof AEItemKey)
                                ? null
                                : new GenericStack(v.what(), 1));
            }
            inputs = grid;
        }
        return inputs;
    }

    private String footerText = "";

    private String saveLabel() {
        return label("live".equals(origin) ? "applyChanges" : "saveDraft");
    }

    private String statusText() {
        return switch (origin) {
            case "live" -> label("counts", writable, readOnly);
            case "readonly" -> label("readOnly");
            case "material" -> "";
            case "copy" -> label("copy");
            case "unsaved" -> duplicate == null ? "" : label("duplicate");
            default -> duplicate != null ? label("duplicate") : label("draft");
        };
    }

    public void layout(int width, int height, float progress) {
        if (viewport == null
                || displayWidth != mc.displayWidth
                || displayHeight != mc.displayHeight) {
            displayWidth = mc.displayWidth;
            displayHeight = mc.displayHeight;
            viewport = StarmapViewport.from(mc);
        }
        picker.setViewport(StarmapViewport.panelCoordinate(width), StarmapViewport.panelCoordinate(height), UNIT * viewport.pixelScale());
        if (!isOpen()) return;
        footerText = statusText();
        boolean secondRow = !locked() && (duplicate != null || mc.fontRenderer.getStringWidth(footerText) > saveBounds.x - 13);
        saveBounds.y = secondRow ? 105 : 89;
        body.height = secondRow ? HEIGHT + 16 : HEIGHT;
        int target = Math.round(width * .89f - UNIT * WIDTH);
        left = Math.round(target + (1 - progress) * (width - target + 4));
        top = Math.round(height * .43f - body.height * UNIT / 2f);
    }

    private Rectangle virtual(Rectangle r) {
        return StarmapViewport.panelBounds(left, top, r);
    }

    private int x(int v) {
        return StarmapViewport.panelCoordinate(v - left);
    }

    private int y(int v) {
        return StarmapViewport.panelCoordinate(v - top);
    }

    private int count() {
        return StarmapEncoders.all().size();
    }

    private Rectangle popup() {
        int rows = Math.clamp(count(), 1, MENU_ROWS);
        return new Rectangle(
                WIDTH + 21 - 131,
                30,
                131,
                rows * 17 + 8);
    }

    public List<Rectangle> exclusionAreas() {
        if (!isOpen()) return ObjectLists.emptyList();
        var rects = new ObjectArrayList<Rectangle>(3);
        rects.add(virtual(body));
        rects.add(virtual(MODE));
        if (menu != Menu.NONE) rects.add(virtual(popup()));
        if (picker.isVisible()) {
            var bounds = picker.getBounds();
            bounds.grow(6, 6);
            rects.add(StarmapViewport.panelBounds(0, 0, bounds));
        }
        return rects;
    }

    public boolean contains(int vx, int vy) {
        if (!isOpen()) return false;
        int x = x(vx), y = y(vy);
        return body.contains(x, y)
                || MODE.contains(x, y)
                || menu != Menu.NONE && popup().contains(x, y);
    }

    private void button(String title, Rectangle r, boolean enabled, int x, int y) {
        StarmapPanelPaint.button(title, r.x, r.y, r.width, r.height, enabled, r.contains(x, y));
    }

    public void draw(int vx, int vy) {
        if (!isOpen()) return;
        requestQueuedPreview();
        int mx = x(vx), my = y(vy);
        GlStateManager.pushMatrix();
        try {
            GlStateManager.translate(left, top, 0);
            GlStateManager.scale(UNIT, UNIT, 1);
            GlStateManager.disableLighting();
            GlStateManager.disableDepth();
            GlStateManager.color(1, 1, 1, 1);
            StarmapPanelPaint.frame(0, 0, WIDTH, body.height);
            encodingFooter.copy().src(encodingFooter.getSrcX() + 4, encodingFooter.getSrcY(), WIDTH - 8, 84)
                .dest(4, 4).blit();
            mc.fontRenderer.drawString(I18n.format("gui.ae2.PatternEncoding"), 8, 7, 0x404040);
            var variant = variant();
            if (variant != null) button(label("variant", variant.variantCount()),
                VARIANT, base.equals(form), mx, my);
            boolean menuCoversSlot = menu != Menu.NONE && popup().contains(mx, my);
            drawBoard(menuCoversSlot ? -100000 : mx, menuCoversSlot ? -100000 : my);
            int statusWidth = (duplicate == null ? WIDTH - 7 : LOCATE.x - 3) - 9;
            mc.fontRenderer.drawString(mc.fontRenderer.trimStringToWidth(footerText, statusWidth), 9, 92, 0x404040);
            if (duplicate != null) button(label("locate"), LOCATE, true, mx, my);
            if (!locked()) button(saveLabel(), saveBounds, !preview.isEmpty(), mx, my);
            screen.drawEditorSlot(blankSlot, !menuCoversSlot && AEBaseGui.isMouseOverSlot(blankSlot, mx, my));
            uploadButton.x = uploadBounds.x;
            uploadButton.y = uploadBounds.y;
            uploadButton.enabled = canUpload();
            uploadButton.drawButton(mc, mx, my, mc.getRenderPartialTicks());
            screen.drawEditorSlot(resultSlot, !menuCoversSlot && AEBaseGui.isMouseOverSlot(resultSlot, mx, my));
            StarmapPanelPaint.icon(
                    Icon.TAB_BUTTON_BACKGROUND, MODE.x, MODE.y, MODE.width, MODE.height);
            var type = StarmapEncoders.get(form.type());
            if (type != null) StarmapPanelPaint.icon(type.icon(), MODE.x + 3, MODE.y + 3, 16, 16);
            if (menu != Menu.NONE) drawMenu(mx, my);
        } finally {
            GlStateManager.popMatrix();
        }
    }

    boolean choosingProvider() {
        return picker.isVisible();
    }

    void tick() {
        picker.tick();
    }

    private static Point pickerMouse(int x, int y) {
        return new Point(StarmapViewport.panelCoordinate(x), StarmapViewport.panelCoordinate(y));
    }

    void drawPicker(int x, int y) {
        if (!picker.isVisible()) return;
        GuiStarmap.beginGuiLayer();
        GlStateManager.pushMatrix();
        try {
            GlStateManager.scale(UNIT, UNIT, 1);
            picker.updateBeforeRender();
            picker.drawAbsoluteLayer(new Rectangle(0, 0, StarmapViewport.panelCoordinate(viewport.width()),
                StarmapViewport.panelCoordinate(viewport.height())), pickerMouse(x, y));
        } finally {
            GlStateManager.popMatrix();
        }
    }

    private Rectangle boardArea() {
        // The native multiplier buttons extend five pixels past the mode texture.
        return board instanceof StarmapRecipeBoard && form.type().equals(StarmapEncoders.PROCESSING)
            ? PROCESSING_AREA : BOARD;
    }

    private static final Rectangle PROCESSING_AREA = new Rectangle(BOARD.x, BOARD.y, 129, BOARD.height);

    private void drawBoard(int mx, int my) {
        Rectangle clip = viewport.scissorBounds(virtual(boardArea()));
        int x = clip.x, y = clip.y, right = clip.x + clip.width, upper = clip.y + clip.height;
        GL11.glPushAttrib(GL11.GL_SCISSOR_BIT);
        GlStateManager.pushMatrix();
        try {
            if (GL11.glIsEnabled(GL11.GL_SCISSOR_TEST)) {
                clipBuffer.clear();
                GL11.glGetInteger(GL11.GL_SCISSOR_BOX, clipBuffer);
                right = Math.min(right, clipBuffer.get(0) + clipBuffer.get(2));
                upper = Math.min(upper, clipBuffer.get(1) + clipBuffer.get(3));
                x = Math.max(x, clipBuffer.get(0));
                y = Math.max(y, clipBuffer.get(1));
            }
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
            GL11.glScissor(x, y, Math.max(0, right - x), Math.max(0, upper - y));
            GlStateManager.translate(BOARD.x, BOARD.y, 0);
            board.draw(context, mx - BOARD.x, my - BOARD.y, mc.getRenderPartialTicks());
        } finally {
            GlStateManager.popMatrix();
            GL11.glPopAttrib();
        }
    }

    private void drawMenu(int mx, int my) {
        var r = popup();
        StarmapPanelPaint.frame(r.x, r.y, r.width, r.height);
        if (count() == 0) {
            mc.fontRenderer.drawString(label("empty"), r.x + 5, r.y + 8, 0x404040);
            return;
        }
        for (int i = first; i < Math.min(count(), first + MENU_ROWS); i++) {
            int y = r.y + 4 + (i - first) * 17;
            boolean highlighted = keyboardSelection ? i == menuCursor : r.contains(mx, my) && my >= y && my < y + 16;
            var type = StarmapEncoders.all().get(i);
            StarmapPanelPaint.icon(type.icon(), r.x + 5, y + 1, 14, 14);
            StarmapPanelPaint.button(name(type.id()), r.x + 21, y, r.width - 25, 16, true, highlighted);
        }
    }

    private ITextComponent uploadTargetTooltip() {
        long now = System.currentTimeMillis();
        if (!form.equals(targetForm) || now >= nextTargetQuery) {
            if (!form.equals(targetForm)) uploadTarget = null;
            targetForm = form;
            nextTargetQuery = now + 500;
            var tag = new NBTTagCompound();
            tag.setTag("form", form.save());
            tag.setInteger("revision", ++targetRevision);
            send.accept("uploadTarget", tag);
        }
        return uploadTarget == null ? ButtonToolTips.PatternUploadResolvingTarget.text()
            : uploadTarget.isEmpty() ? ButtonToolTips.PatternUploadNoTarget.text()
            : ButtonToolTips.PatternUploadTarget.text(uploadTarget);
    }

    void acceptUploadTarget(int revision, String name) {
        if (isOpen() && revision == targetRevision && form.equals(targetForm)) uploadTarget = name;
    }

    private void upload(boolean chooseProvider) {
        if (!canUpload()) return;
        if (chooseProvider) {
            awaitingTargets = true;
            requestedTargets = form;
        }
        command(chooseProvider ? "targets" : "upload");
    }

    private void command(String name) {
        var tag = new NBTTagCompound();
        tag.setTag("form", form.save());
        tag.setBoolean("copy", "copy".equals(origin));
        if (name.equals("take")) tag.setBoolean("shift", GuiScreen.isShiftKeyDown());
        send.accept(name, tag);
    }

    private void choose(int i) {
        if (i < 0 || i >= count()) return;
        select(StarmapEncoders.all().get(i).id());
    }

    public boolean click(int vx, int vy, int button) {
        if (!isOpen()) return false;
        int mx = x(vx), my = y(vy);
        if (picker.isVisible()) {
            if (!picker.onMouseDown(pickerMouse(vx, vy), button)) picker.close();
            return true;
        }
        if (menu != Menu.NONE || !boardArea().contains(mx, my)) blurText();
        if (menu != Menu.NONE && popup().contains(mx, my)) {
            var r = popup();
            if (button == 0 && my >= r.y + 4 && my < r.y + r.height - 4)
                choose(first + (my - r.y - 4) / 17);
            return true;
        }
        var currentVariant = variant();
        if (currentVariant != null && VARIANT.contains(mx, my)) {
            if (base.equals(form) && (button == 0 || button == 1)) screen.choosePattern(currentVariant, virtual(VARIANT), true);
            return true;
        }
        if (MODE.contains(mx, my)) {
            if (button == 1) {
                boolean show = menu != Menu.TYPES;
                resetMenu();
                if (show) menu = Menu.TYPES;
            } else if (button == 0) {
                List<StarmapEncoder> all = StarmapEncoders.all();
                int current = all.indexOf(StarmapEncoders.get(form.type()));
                if (!all.isEmpty()) select(all.get((current + 1) % all.size()).id());
            }
            return true;
        }
        resetMenu();
        if (!body.contains(mx, my)) return false;
        if (boardArea().contains(mx, my))
            board.mouseClicked(context, mx - BOARD.x, my - BOARD.y, button);
        else if (duplicate != null && LOCATE.contains(mx, my) && button == 0)
            locate.accept(duplicate);
        else if (saveBounds.contains(mx, my) && button == 0 && !locked() && !preview.isEmpty())
            command("confirm");
        else if (uploadBounds.contains(mx, my) && canUpload()) {
            if (button == 1) upload(true);
            else if (button == 0) uploadPressed = uploadButton.mousePressed(mc, mx, my);
        } else if (AEBaseGui.isMouseOverSlot(resultSlot, mx, my) && button == 0 && blanks > 0 && canCopy())
            command("take");
        return true;
    }

    public boolean scroll(int vx, int vy, int delta) {
        if (picker.isVisible()) {
            picker.onMouseWheel(pickerMouse(vx, vy), Integer.signum(delta));
            return true;
        }
        if (!contains(vx, vy)) return false;
        int mx = x(vx), my = y(vy);
        if (menu != Menu.NONE && popup().contains(mx, my)) {
            first = Math.clamp(first - Integer.signum(delta), 0, Math.max(0, count() - MENU_ROWS));
            menuCursor = first;
            keyboardSelection = false;
        } else if (boardArea().contains(mx, my))
            board.mouseScrolled(context, mx - BOARD.x, my - BOARD.y, delta);
        return true;
    }

    public boolean drag(int vx, int vy, int button, long elapsed) {
        if (picker.isVisible()) return picker.onMouseDrag(pickerMouse(vx, vy), button);
        return isOpen()
                && menu == Menu.NONE
                && board.mouseDragged(context, x(vx) - BOARD.x, y(vy) - BOARD.y, button, elapsed);
    }

    public boolean release(int vx, int vy, int button) {
        if (button == 0 && uploadPressed) {
            uploadPressed = false;
            uploadButton.mouseReleased(x(vx), y(vy));
            return true;
        }
        if (picker.isVisible()) return picker.onMouseUp(pickerMouse(vx, vy), button);
        return isOpen() && board.mouseReleased(context, x(vx) - BOARD.x, y(vy) - BOARD.y, button);
    }

    public void blurText() {
        if (board != null && board.typing(context)) board.blurText(context);
    }

    public boolean typing() {
        if (picker.isVisible()) return CollectionLoops.anyMatch(picker.getTextFields(), GuiTextField::isFocused);
        return isOpen() && menu == Menu.NONE && board.typing(context);
    }

    public boolean key(char typed, int key) {
        if (!isOpen()) return false;
        if (picker.isVisible()) {
            picker.onKeyTyped(typed, key);
            return true;
        }
        if (menu == Menu.NONE) return board.keyTyped(context, typed, key);
        if (key == Keyboard.KEY_ESCAPE) {
            resetMenu();
            return true;
        }
        if (key == Keyboard.KEY_UP || key == Keyboard.KEY_DOWN) {
            keyboardSelection = true;
            menuCursor =
                    Math.clamp(
                            menuCursor + (key == Keyboard.KEY_UP ? -1 : 1),
                            0,
                            Math.max(0, count() - 1));
            first = Math.clamp(first, Math.max(0, menuCursor - MENU_ROWS + 1), menuCursor);
        } else if (key == Keyboard.KEY_RETURN || key == Keyboard.KEY_NUMPADENTER)
            choose(menuCursor);
        return true;
    }

    public @Nullable GenericStack ingredient(int vx, int vy) {
        if (!contains(vx, vy)) return null;
        int mx = x(vx), my = y(vy);
        if (menu != Menu.NONE && popup().contains(mx, my)) return null;
        if (boardArea().contains(mx, my)) return board.ingredientAt(context, mx - BOARD.x, my - BOARD.y);
        if (AEBaseGui.isMouseOverSlot(blankSlot, mx, my) && blanks > 0) return new GenericStack(AEItemKey.of(AEItems.BLANK_PATTERN.asItem()), blanks);
        return AEBaseGui.isMouseOverSlot(resultSlot, mx, my) ? GenericStack.fromItemStack(preview) : null;
    }

    public List<String> tooltip(int vx, int vy) {
        if (picker.isVisible()) {
            Point mouse = pickerMouse(vx, vy);
            var tip = picker.getTooltip(mouse.x(), mouse.y());
            var lines = new ObjectArrayList<String>();
            if (tip != null) for (var line : tip.content()) lines.add(line.getFormattedText());
            return lines;
        }
        if (!contains(vx, vy)) return ObjectLists.emptyList();
        int mx = x(vx), my = y(vy);
        if (menu != Menu.NONE && popup().contains(mx, my)) {
            var r = popup();
            if (my < r.y + 4 || my >= r.y + r.height - 4) return ObjectLists.emptyList();
            int i = first + (my - r.y - 4) / 17;
            if (i < count())
                return ObjectLists.singleton(
                        name(StarmapEncoders.all().get(i).id()));
        } else if (VARIANT.contains(mx, my) && variant() != null) {
            return ObjectLists.singleton(label(base.equals(form) ? "chooseVariant" : "saveBeforeSwitch"));
        } else if (boardArea().contains(mx, my))
            return board.tooltip(context, mx - BOARD.x, my - BOARD.y);
        else if (MODE.contains(mx, my)) return ObjectArrayList.of(name(form.type()), label("mode"));
        else if (!locked() && saveBounds.contains(mx, my)) return "live".equals(origin) && needsConfirm()
                ? ObjectArrayList.of(saveLabel(), label("replaceCopies", writable))
                : ObjectLists.singleton(saveLabel());
        else if (uploadBounds.contains(mx, my)) {
            var lines = new ObjectArrayList<String>();
            for (var line : uploadButton.getTooltipMessage()) lines.add(line.getFormattedText());
            if ("live".equals(origin) && needsConfirm()) lines.add(label("uploadCopy"));
            return lines;
        } else if (AEBaseGui.isMouseOverSlot(resultSlot, mx, my)) {
            var lines = new ObjectArrayList<String>();
            if (!preview.isEmpty())
                for (var c : AEKeyRendering.getTooltip(AEItemKey.of(preview)))
                    lines.add(c.getFormattedText());
            lines.add(needsConfirm() ? label("unconfirmed") : blanks > 0 ? label("take") : label("noBlanks"));
            return lines;
        }
        return ObjectLists.emptyList();
    }

    public List<Rectangle> ghostAreas(GenericStack ingredient) {
        if (!isOpen() || locked() || picker.isVisible() || menu != Menu.NONE) return ObjectLists.emptyList();
        var result = new ObjectArrayList<Rectangle>();
        for (var local : board.ghostAreas(context, ingredient)) {
            var clip = local.intersection(new Rectangle(0, 0, BOARD.width, BOARD.height));
            if (!clip.isEmpty()) {
                clip.translate(BOARD.x, BOARD.y);
                result.add(virtual(clip));
            }
        }
        return result;
    }

    public boolean ghost(int vx, int vy, GenericStack ingredient) {
        if (!isOpen() || locked() || picker.isVisible() || menu != Menu.NONE) return false;
        int mx = x(vx), my = y(vy);
        return boardArea().contains(mx, my)
                && board.placeGhost(context, mx - BOARD.x, my - BOARD.y, ingredient);
    }
}
