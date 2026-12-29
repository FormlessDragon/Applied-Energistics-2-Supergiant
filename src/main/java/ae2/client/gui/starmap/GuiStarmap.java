package ae2.client.gui.starmap;

import ae2.api.client.AEKeyRendering;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.starmap.StarmapPatternForm;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.GuiRenderLayers;
import ae2.client.gui.me.items.GuiSetProcessingPatternAmount;
import ae2.client.gui.me.patternaccess.ProviderSelectionOverlay;
import ae2.client.gui.widgets.AETextField;
import ae2.container.me.starmap.ContainerStarmap;
import ae2.container.me.starmap.StarmapSessionRows;
import ae2.container.slot.AppEngSlot;
import ae2.container.slot.FakeSlot;
import ae2.core.AELog;
import ae2.core.definitions.AEBlocks;
import ae2.core.definitions.AEItems;
import ae2.core.network.clientbound.IProviderSelectionPageReceiver;
import ae2.core.network.clientbound.OpenGuiPacket;
import ae2.text.TextComponentItemStack;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.resources.I18n;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.ClickType;
import net.minecraft.inventory.Slot;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.client.event.GuiContainerEvent;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.client.config.GuiUtils;
import net.minecraftforge.fml.common.Loader;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import java.awt.Rectangle;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * A display-pixel-based container screen. The chart camera only transforms stars and their connections.
 */
public final class GuiStarmap extends AEBaseGui<ContainerStarmap> implements IProviderSelectionPageReceiver {
    private static final Int2ObjectLinkedOpenHashMap<CachedMap> maps =
        new Int2ObjectLinkedOpenHashMap<>();
    private static StarmapJeiBridge overlay = StarmapJeiBridge.NONE;
    private static ReturnState previousState;
    private static long cachedLanguage;
    private static WeakReference<NetHandlerPlayClient> cachedConnection =
        new WeakReference<>(null);
    private final InventoryPlayer inventory;
    private final StarmapControls controls;
    private final StarmapPatternPicker patterns = new StarmapPatternPicker(this::choosePattern, this::requestVariants);
    private final StarmapEditorPanels editor;
    private final StarmapTerminalPanel terminal;
    private final StarmapInventoryPanel bag;
    private final boolean hasJei = Loader.isModLoaded("jei");
    private boolean openingSubScreen;
    private StarmapChart chart = new StarmapChart();
    private StarmapViewport viewport;
    private boolean jei;
    private boolean watchingGraph;
    private boolean searchWanted, searchRequested;
    private List<NBTTagCompound> pendingSearch;
    private int searchOffset;
    private long loadingRevision, drawnRevision = -1;
    private long openedAt = System.nanoTime(), sessionAt, firstFrameAt, receivedAt;
    private boolean openingMeasured, reusedMap;
    private ReturnState resuming;
    private boolean resumeRequested, resumeAsScratch;
    private StarmapSessionRows.Change pendingChange;
    private boolean viewReady;
    private NBTTagCompound openingView;
    private long openingViewRevision;
    private NBTTagCompound savedView;
    private int ticks;
    private long lastPanelFrame;
    private float panelTime;
    private boolean duplicateDraft;
    private StarmapChart.Node selected;
    private AEItemKey follow;
    private boolean followDraft;
    private int followDeadline;
    private Press press = Press.NONE;
    private AEKey dragResource;
    private StarmapChart.Node pressedNode;
    private int downX, downY, lastX, lastY;
    private boolean moved;
    private double glideX, glideY;
    private long dragSample, glideFrame;

    public GuiStarmap(ContainerStarmap container, InventoryPlayer inventory) {
        super(container, inventory);
        this.inventory = inventory;
        terminal = new StarmapTerminalPanel(this, container);
        bag = new StarmapInventoryPanel(container, inventory);
        bag.setTerminalInteraction(terminal.interactions());
        editor = new StarmapEditorPanels(this, this::locate);
        controls = new StarmapControls(this, this::filter, this::toggleJei, this::searchFields, chart, container::sendCommand, this::closeEditor);
    }

    public static void installJei(StarmapJeiBridge bridge) {
        overlay = bridge;
    }

    public static void clearNetworkCache() {
        maps.clear();
        previousState = null;
        cachedConnection.clear();
    }

    private static @Nullable AEItemKey readDefinition(NBTTagCompound event, String key) {
        return event.hasKey(key, 10) ? AEItemKey.fromTag(event.getCompoundTag(key)) : null;
    }

    @SuppressWarnings("deprecation")
    private void openNetwork() {
        long language = net.minecraft.util.text.translation.I18n.getLastTranslationUpdateTimeInMilliseconds();
        if (cachedConnection.get() != mc.getConnection() || cachedLanguage != language) {
            cachedLanguage = language;
            maps.clear();
            previousState = null;
            cachedConnection = new WeakReference<>(mc.getConnection());
        }
        resuming = container.isReturnedFromSubScreen() && previousState != null
            && previousState.device().equals(container.deviceId()) ? previousState : null;
        previousState = null;
        resumeRequested = false;
        if (resuming != null) {
            var fields = controls.getSearches();
            for (int i = 0; i < fields.length; i++) fields[i].setText(resuming.searches()[i]);
        }
        if (sessionAt != 0) openedAt = System.nanoTime();
        sessionAt = System.nanoTime();
        firstFrameAt = receivedAt = 0;
        openingMeasured = false;
        var cached = maps.remove(container.networkId());
        reusedMap = cached != null;
        chart.cancelLoading();
        chart = cached == null ? new StarmapChart() : cached.chart();
        if (cached == null) chart.deferSearch();
        else if (resuming == null) {
            var removed = cached.rows().removeSessionRows(false);
            chart.resetInteraction();
            if (!removed.removed().isEmpty()) chart.applyChange(removed, Long.MAX_VALUE);
        }
        pendingSearch = null;
        searchRequested = chart.searchReady();
        controls.chart = chart;
        controls.modifier.chart = chart;
        chart.setViewport(viewport.width(), viewport.height());
        selected = null;
        follow = null;
        pendingChange = null;
        watchingGraph = cached != null;
        drawnRevision = cached == null ? -1 : cached.rows().revision();
        boolean sameDevice = cached != null && cached.device().equals(container.deviceId());
        if (cached != null && !sameDevice) {
            var overlay = cached.rows().removeSessionRows(true);
            if (!overlay.removed().isEmpty()) chart.applyChange(overlay, Long.MAX_VALUE);
            drawnRevision = cached.rows().revision();
        }
        container.requestSnapshot(cached == null ? null : cached.rows(), cached == null ? 0 : cached.revision(),
            cached == null ? null : cached.blocks(), sameDevice, sameDevice ? cached.drafts() : 0, chart.searchReady());
        chart.setSearch(controls.searchText(0), controls.searchText(1), controls.searchText(2));
        if (searchWanted && !searchRequested) prefetchSearch();
    }

    private void cacheNetwork(boolean preserveInteraction) {
        if (cachedConnection.get() == null || cachedConnection.get() != mc.getConnection() || container.networkId() < 0 || !container.graphReady() || pendingChange != null
            || drawnRevision != container.graphRevision() || pendingSearch != null) return;
        var rows = container.sessionRows();
        if (!preserveInteraction) {
            var local = rows.removeSessionRows(false);
            chart.resetInteraction();
            if (!local.removed().isEmpty()) chart.applyChange(local, Long.MAX_VALUE);
        }
        maps.putAndMoveToLast(container.networkId(), new CachedMap(chart, rows, container.clientRevision(), container.clientBlocks(),
            container.deviceId(), container.clientDraftVersion()));
        while (maps.size() > 4) maps.removeFirst();
    }

    public AETextField[] getTextFields() {
        return controls.getSearches();
    }

    private void stopGlide() {
        glideX = glideY = 0;
        glideFrame = 0;
    }

    private void dragMap(int x, int y, long now) {
        int dx = x - lastX, dy = y - lastY;
        if (dx == 0 && dy == 0) return;
        chart.pan(lastX, lastY, x, y);
        double seconds = Math.max(.008, (now - dragSample) * 1e-9);
        double scale = Math.min(1 / seconds, 480 / Math.hypot(dx, dy));
        glideX = dx * scale;
        glideY = dy * scale;
        lastX = x;
        lastY = y;
        dragSample = now;
    }

    private void advanceGlide(long now) {
        if (glideFrame == 0) return;
        double decay = Math.exp(-(now - glideFrame) / 65_000_000d);
        double dt = .065 * (1 - decay);
        double x = viewport.width() / 2d, y = viewport.height() / 2d;
        chart.pan(x, y, x + glideX * dt, y + glideY * dt);
        glideFrame = now;
        glideX *= decay;
        glideY *= decay;
        if (Math.hypot(glideX, glideY) < 3) stopGlide();
    }

    private void receiveEvents() {
        if (container.takeNewSession()) openNetwork();
        if (receivedAt == 0 && container.snapshotComplete()) receivedAt = System.nanoTime();
        long deadline = System.nanoTime() + 3_000_000L;
        if (container.incomingRows() != null) chart.preload(container.incomingRows(), deadline);
        if (!watchingGraph) {
            if (container.graphReady()) {
                pendingChange = container.startGraphUpdates();
                loadingRevision = container.graphRevision();
                watchingGraph = true;
            }
        } else if (pendingChange == null) {
            pendingChange = container.pollGraphUpdates();
            loadingRevision = container.graphRevision();
        }
        if (pendingChange != null && chart.applyChange(pendingChange, deadline)) {
            drawnRevision = loadingRevision;
            pendingChange = null;
            if (selected != null) {
                selected = selected.material() ? chart.findMaterial(selected.item())
                    : chart.current(selected);
                if (selected == null) controls.closeDetail();
                else if (editor.isOpen()) chart.prefer(selected);
                checkDetail();
            }
        }
        var search = container.takeSearchUpdates();
        if (search != null) {
            pendingSearch = search;
            searchOffset = 0;
        }
        if (pendingChange == null && drawnRevision == container.graphRevision()) {
            if (pendingSearch != null) {
                searchOffset = chart.acceptSearch(pendingSearch, searchOffset, deadline);
                if (searchOffset == pendingSearch.size()) pendingSearch = null;
            }
            if (pendingSearch == null && container.searchLoaded()) chart.finishSearch();
        }
        boolean variantsChanged = false;
        for (var event = container.pollEvent(); event != null; event = container.pollEvent()) {
            switch (event.getString("event")) {
                case "reset" -> {
                    chart.clearSelection();
                    controls.modifier.close();
                    hideEditor();
                    controls.closeDetail();
                    selected = null;
                    follow = null;
                }
                case "view" -> {
                    var view = resuming == null ? event.getCompoundTag("view") : resuming.view();
                    openingView = view;
                    openingViewRevision = drawnRevision;
                    chart.restoreView(view);
                    jei = hasJei && (resuming == null ? view.getBoolean("jei") : resuming.jei());
                    viewReady = true;
                }
                case "editor" -> {
                    controls.modifier.close();
                    openEditor(event);
                }
                case "detail" -> {
                    var def = AEItemKey.fromTag(event.getCompoundTag("definition"));
                    var node = def == null ? null : chart.find(def, event.getBoolean("draft"));
                    if (node != null && node.visible()) {
                        var sources = event.getTagList("sources", 10);
                        for (int i = 0; i < sources.tagCount(); i++) {
                            var source = sources.getCompoundTagAt(i);
                            source.setString("name", StarmapChart.localizeProvider(source.getString("name")));
                        }
                        selected = node;
                        controls.detail(event, node, (int) node.screenX(), (int) node.screenY());
                    }
                }
                case "uploadTarget" -> editor.acceptUploadTarget(event.getInteger("revision"),
                    StarmapChart.localizeProvider(event.getString("name")));
                case "variantItem" -> {
                    var definition = readDefinition(event, "definition");
                    if (definition != null) {
                        chart.bind(event.getUniqueId("ref"), definition);
                        variantsChanged = true;
                    }
                }
                case "preview" ->
                    editor.acceptPreview(event.getInteger("revision"), readDefinition(event, "definition"));
                case "counts" -> editor.updateCounts(event.getInteger("writable"), event.getInteger("readonly"));
                case "targets" -> editor.targets(event.getString("mapping"), event.getBoolean("processing"));
                case "notice" -> {
                    String text = I18n.format(event.getString("key"), event.getInteger("changed"), event.getInteger("skipped"));
                    var retained = event.getTagList("retained", 8);
                    StringBuilder message = new StringBuilder(text);
                    for (int i = 0; i < retained.tagCount(); i++)
                        message.append("\n").append(StarmapChart.localizeProvider(retained.getStringTagAt(i)));
                    controls.notice(message.toString());
                }
            }
        }
        if (variantsChanged) patterns.refreshItems();
        if (openingView != null && container.snapshotComplete() && drawnRevision == container.graphRevision() && pendingChange == null) {
            if (openingViewRevision != drawnRevision) chart.restoreView(openingView);
            openingView = null;
        }
        if (resuming != null && !resumeRequested && container.snapshotComplete()
            && pendingChange == null && drawnRevision == container.graphRevision()) resumeEditor(resuming);
        if (follow != null) {
            var node = chart.find(follow, followDraft);
            if (node != null) {
                selected = node;
                chart.prefer(node);
                if (node.visible()) {
                    stopGlide();
                    chart.center(node);
                }
                follow = null;
            } else if (ticks > followDeadline) follow = null;
        }
    }

    @Override
    public void initGui() {
        xSize = width;
        ySize = height;
        super.initGui();
        guiLeft = guiTop = 0;
        viewport = StarmapViewport.from(mc);
        chart.setViewport(viewport.width(), viewport.height());
        Keyboard.enableRepeatEvents(true);
        layout();
    }

    private void layout() {
        int w = viewport.width(), h = viewport.height();
        controls.layout(w, h);
        if (!editor.isOpen()) return;
        float progress = panelTime * panelTime * (3 - 2 * panelTime);
        terminal.layout(w, h, progress);
        editor.layout(w, h, progress);
        bag.layout(w, h, progress);
    }

    private void filter(int value) {
        chart.setFilter(value);
        checkDetail();
    }

    void prefetchSearch() {
        searchWanted = true;
        if (!searchRequested && container.networkId() >= 0) {
            searchRequested = true;
            container.requestSearch();
        }
    }

    private void searchFields() {
        prefetchSearch();
        stopGlide();
        chart.setSearch(controls.searchText(0), controls.searchText(1), controls.searchText(2));
        checkDetail();
    }

    private void checkDetail() {
        if (selected != null && !selected.visible()) controls.closeDetail();
    }

    private void locate(AEItemKey key) {
        var node = chart.find(key, duplicateDraft);
        if (node != null && node.visible()) activate(node, true);
        else controls.notice(I18n.format("gui.ae2.starmap.hidden"));
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        ticks++;
        receiveEvents();
        terminal.tick();
        editor.tick();
        controls.tick();
        if (ticks % 15 == 0) saveView();
    }

    private void resumeEditor(ReturnState saved) {
        var old = saved.selected();
        selected = old == null ? null : old.material() ? chart.findMaterial(old.item()) : chart.current(old);
        if (selected != null) chart.prefer(selected);
        var state = saved.editor();
        if (state == null) {
            resuming = null;
            return;
        }
        var args = new NBTTagCompound();
        boolean draft = "draft".equals(state.origin());
        var key = state.definition();
        boolean existing = key != null && state.resumesSource() && chart.find(key, draft) != null;
        resumeRequested = true;
        resumeAsScratch = !existing;
        if (existing) {
            args.setTag("definition", Objects.requireNonNull(key).toTag());
            args.setBoolean("draft", draft);
            container.sendCommand("edit", args);
        } else if ("material".equals(state.origin()) && selected != null && selected.material()) {
            args.setTag("item", selected.item().toTagGeneric());
            container.sendCommand("material", args);
        } else {
            var point = saved.workspace() == null ? chart.importPoint() : saved.workspace();
            args.setDouble("anchorX", point.x());
            args.setDouble("anchorY", point.y());
            container.sendCommand("blank", args);
        }
    }

    @Override
    public ProviderSelectionOverlay<?> getProviderSelectionOverlay() {
        return editor.providerPicker();
    }

    private void openEditor(NBTTagCompound event) {
        stopGlide();
        if (!editor.isOpen()) {
            panelTime = 0;
            lastPanelFrame = 0;
        }
        String origin = event.getString("origin");
        var def = readDefinition(event, "definition");
        var duplicate = readDefinition(event, "duplicate");
        duplicateDraft = event.getBoolean("duplicateDraft");
        editor.open(origin, def, StarmapPatternForm.read(event.getCompoundTag("form")),
            event.getInteger("writable"), event.getInteger("readonly"), duplicate);
        terminal.setVisible(true);
        controls.closeDetail();
        chart.clearWorkspace();
        follow = null;
        if (origin.equals("unsaved")) {
            selected = null;
            var point = event.hasKey("anchorX") && event.hasKey("anchorY")
                ? new StarmapChart.MapPoint(event.getDouble("anchorX"), event.getDouble("anchorY"))
                : chart.importPoint();
            chart.openWorkspace(point);
        } else if (duplicate == null && def != null) {
            follow = def;
            followDraft = origin.equals("draft");
            followDeadline = ticks + 80;
        } else if (origin.equals("material") && selected != null) {
            chart.center(selected);
        }
        if (resumeRequested && resuming != null) {
            var state = resuming.editor();
            if (state != null && !editor.restore(state, resumeAsScratch)) {
                controls.notice(I18n.format("gui.ae2.Starmap.stale"));
            }
            panelTime = 1;
            lastPanelFrame = 0;
            resumeRequested = false;
            resuming = null;
        }
        layout();
    }

    void editPatternAmount(GenericStack stack, Consumer<GenericStack> setter) {
        switchToScreen(new GuiSetProcessingPatternAmount(this, stack, setter,
            TextComponentItemStack.of(AEBlocks.PATTERN_STARMAP_DISPATCHER.stack())));
    }

    private void closeEditor() {
        resuming = null;
        resumeRequested = false;
        if (editor.isOpen()) container.sendCommand("close", new NBTTagCompound());
        hideEditor();
    }

    public void prepareLocalSubScreen() {
        if (!OpenGuiPacket.isServerGuiSwitchSource(this) && mc.player != null && mc.player.openContainer == container) {
            openingSubScreen = true;
            press = Press.NONE;
            stopGlide();
        }
    }

    private void hideEditor() {
        patterns.close();
        chart.clearWorkspace();
        editor.close();
        terminal.setVisible(false);
        follow = null;
        press = Press.NONE;
    }

    private void saveView() {
        if (!viewReady || openingView != null) return;
        var view = chart.saveView();
        view.setBoolean("jei", jei);
        if (!view.equals(savedView)) {
            var args = new NBTTagCompound();
            args.setTag("view", view);
            container.sendCommand("view", args);
            savedView = view;
        }
    }

    @Override
    protected void beforeSwitchToScreen(AEBaseGui<?> screen) {
        openingSubScreen = true;
        press = Press.NONE;
        stopGlide();
    }

    @Override
    public void onGuiClosed() {
        if (!openingSubScreen) {
            chart.cancelLoading();
            saveView();
            boolean returning = OpenGuiPacket.isServerGuiSwitchSource(this) && container.deviceId() != null;
            if (returning) {
                var fields = controls.getSearches();
                var searches = new String[fields.length];
                for (int i = 0; i < fields.length; i++) searches[i] = fields[i].getText();
                previousState = new ReturnState(Objects.requireNonNull(container.deviceId()), editor.snapshot(),
                    selected, searches, chart.currentView(), jei, chart.workspacePoint());
            } else {
                previousState = null;
                closeEditor();
            }
            cacheNetwork(returning);
        }
        openingSubScreen = false;
        controls.blurSearch();
        terminal.blur();
        Keyboard.enableRepeatEvents(false);
        super.onGuiClosed();
    }

    void activate(StarmapChart.Node node, boolean edit) {
        resuming = null;
        resumeRequested = false;
        selected = node;
        chart.prefer(node);
        controls.closeDetail();
        if (node.inactive()) return;
        var args = new NBTTagCompound();
        if (node.material()) {
            if (edit) {
                args.setTag("item", node.item().toTagGeneric());
                container.sendCommand("material", args);
            } else {
                closeEditor();
                args.setBoolean("material", true);
                args.setLong("stock", terminal.amount(node.item()));
                controls.detail(args, node, (int) node.screenX(), (int) node.screenY());
            }
        } else {
            if (!edit) closeEditor();
            if (node.id.key() instanceof UUID ref) {
                args.setInteger("row", node.rowId);
                args.setUniqueId("ref", ref);
            } else args.setTag("definition", Objects.requireNonNull(node.definition()).toTag());
            args.setBoolean("draft", node.draft());
            container.sendCommand(edit ? "edit" : "detail", args);
        }
    }

    @Override
    public void drawScreen(int guiX, int guiY, float partialTicks) {
        receiveEvents();
        if (editor.isOpen() && panelTime < 1) {
            long now = System.nanoTime();
            // Only presented frames advance the entrance, including after loading the editor textures.
            if (lastPanelFrame != 0) {
                long elapsed = Math.min(now - lastPanelFrame, 50_000_000L);
                panelTime = Math.min(1, panelTime + elapsed / 420_000_000f);
            }
            lastPanelFrame = now;
        }
        layout();
        int x = (int) viewport.mouseX(Mouse.getX()), y = (int) viewport.mouseY(Mouse.getY());
        long now = System.nanoTime();
        advanceGlide(now);
        if (press == Press.MAP && Mouse.isButtonDown(0)) {
            moved |= Math.abs(x - downX) + Math.abs(y - downY) > 4;
            if (moved) dragMap(x, y, now);
        }
        chart.animateZoom(System.nanoTime());
        boolean overlay = overJei(guiX, guiY);
        boolean blocked = terminal.draggingPopup() || patterns.isOpen() || editor.choosingProvider() || overlay || controls.contains(x, y) || overPanels(x, y);
        GlStateManager.pushMatrix();
        GlStateManager.scale(viewport.renderScale(), viewport.renderScale(), 1);
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();
        chart.draw(blocked ? -100000 : x, blocked ? -100000 : y, selected, terminal::amount);
        GlStateManager.popMatrix();

        GuiStarmap.overlay.draw(this);
        // Independent GUI layers share the framebuffer, but their item models must not share depth.
        GuiRenderLayers.beginGuiLayer();
        GlStateManager.enableDepth();
        GlStateManager.color(1, 1, 1, 1);
        MinecraftForge.EVENT_BUS.post(new GuiScreenEvent.BackgroundDrawnEvent(this));
        GuiRenderLayers.beginGuiLayer();
        GlStateManager.pushMatrix();
        GlStateManager.scale(viewport.renderScale(), viewport.renderScale(), 1);
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();
        if (editor.isOpen()) {
            editor.setBlankCount(terminal.amount(AEItemKey.of(AEItems.BLANK_PATTERN.asItem())));
            terminal.render(x, y, partialTicks);
            bag.draw(x, y);
            boolean editorHover = !patterns.isOpen() && !overlay && !controls.contains(x, y) && !editor.choosingProvider();
            editor.draw(editorHover ? x : -100000, editorHover ? y : -100000);
        }
        if (selected != null && selected.visible()) controls.anchorDetail(selected);
        controls.draw(x, y, chart.filter(), jeiEnabled());
        terminal.drawPopup(x, y);
        editor.drawPicker(x, y);
        patterns.draw(x, y);
        GlStateManager.popMatrix();
        restoreStateForVanillaItemRender();
        MinecraftForge.EVENT_BUS.post(new GuiContainerEvent.DrawForeground(this, guiX, guiY));
        GlStateManager.pushMatrix();
        GlStateManager.scale(viewport.renderScale(), viewport.renderScale(), 1);
        drawCursor(x, y, overlay);
        GlStateManager.popMatrix();
        GlStateManager.enableLighting();
        GlStateManager.enableDepth();
        RenderHelper.enableStandardItemLighting();
        GlStateManager.color(1, 1, 1, 1);
        recordOpening();
    }

    private void recordOpening() {
        if (openingMeasured || sessionAt == 0) return;
        long now = System.nanoTime();
        if (firstFrameAt == 0 && (chart.count(0) > 0 || container.snapshotComplete() && watchingGraph && pendingChange == null)) {
            firstFrameAt = now;
        }
        if (firstFrameAt == 0 || receivedAt == 0 || pendingChange != null || drawnRevision != container.graphRevision() || pendingSearch != null)
            return;
        openingMeasured = true;
        String format = "Starmap grid %d: cached=%s, patterns=%d, session=%d ms, first frame=%d ms, snapshot received=%d ms, complete=%d ms";
        if (now - openedAt >= 2_000_000_000L || AELog.isDebugLogEnabled()) {
            AELog.info(format, container.networkId(), reusedMap, chart.count(0), (sessionAt - openedAt) / 1_000_000,
                (firstFrameAt - openedAt) / 1_000_000, (receivedAt - openedAt) / 1_000_000, (now - openedAt) / 1_000_000);
        }
    }

    @Override
    public void renderSlotHighlight(Slot slot) {
        super.renderSlotHighlight(slot);
    }

    void clickModifierSlot(Slot slot, int button) {
        resetSlotDrag();
        handleMouseClick(slot, slot.slotNumber, button, ClickType.PICKUP);
    }

    void drawEditorSlot(Slot slot, boolean hovered) {
        if (slot instanceof AppEngSlot aeSlot) drawAppEngSlotBackground(aeSlot);
        restoreStateForVanillaItemRender();
        drawSlot(slot);
        if (hovered) renderSlotHighlight(slot);
        RenderHelper.disableStandardItemLighting();
        GlStateManager.disableDepth();
        GlStateManager.color(1, 1, 1, 1);
    }

    private void drawCursor(int x, int y, boolean overlay) {
        var carried = inventory.getItemStack();
        GlStateManager.pushMatrix();
        GlStateManager.scale(2, 2, 1);
        if (!carried.isEmpty()) {
            GuiRenderLayers.beginGuiLayer();
            restoreStateForVanillaItemRender();
            float previousItemZ = itemRender.zLevel;
            try {
                itemRender.zLevel = 0;
                RenderHelper.enableGUIStandardItemLighting();
                itemRender.renderItemAndEffectIntoGUI(carried, x / 2 - 8, y / 2 - 8);
                itemRender.renderItemOverlayIntoGUI(fontRenderer, carried, x / 2 - 8, y / 2 - 8, null);
            } finally {
                itemRender.zLevel = previousItemZ;
                RenderHelper.disableStandardItemLighting();
                GlStateManager.disableDepth();
                GlStateManager.color(1, 1, 1, 1);
            }
        }
        if (!overlay && (carried.isEmpty() || controls.modifier.markAt(x / 2, y / 2) != null)) {
            var lines = tooltip(x, y);
            if (!lines.isEmpty()) {
                GuiRenderLayers.beginGuiLayer();
                GuiUtils.drawHoveringText(lines, x / 2, y / 2,
                    viewport.width() / 2, viewport.height() / 2, -1, fontRenderer);
            }
        }
        GlStateManager.popMatrix();
    }

    private List<String> tooltip(int x, int y) {
        if (terminal.hasSettingPopup() || terminal.draggingPopup() || terminal.popupAt(x, y))
            return terminal.tooltip(x, y);
        if (patterns.isOpen()) return patterns.tooltip(x, y);
        if (editor.choosingProvider()) return editor.tooltip(x, y);
        if (controls.contains(x, y)) return controls.tooltip(x, y);
        if (editor.isOpen()) {
            if (editor.contains(x, y)) return editor.tooltip(x, y);
            if (terminal.bounds().contains(x, y)) return terminal.tooltip(x, y);
            if (bag.bounds().contains(x, y)) return bag.tooltip(x, y);
        }
        var node = chart.hit(x, y);
        if (node == null) return ObjectLists.emptyList();
        var lines = new ObjectArrayList<String>();
        for (var component : AEKeyRendering.getTooltip(node.item())) lines.add(component.getFormattedText());
        if (node.variantCount() > 1) lines.add(I18n.format("gui.ae2.starmap.compound", node.variantCount()));
        if (node.inactive()) lines.add(I18n.format("gui.ae2.Starmap.inactive"));
        return lines;
    }

    private boolean overPanels(int x, int y) {
        return editor.isOpen() && (terminal.bounds().contains(x, y) || editor.contains(x, y) || bag.bounds().contains(x, y));
    }

    private boolean overJei(int x, int y) {
        return jeiEnabled() && overlay.over(this, x, y);
    }

    private void openBlankEditor(int x, int y) {
        resuming = null;
        resumeRequested = false;
        var point = chart.pointAt(x, y);
        var args = new NBTTagCompound();
        args.setDouble("anchorX", point.x());
        args.setDouble("anchorY", point.y());
        container.sendCommand("blank", args);
    }

    @Nullable StarmapChart.Node editorVariant(AEItemKey key, boolean draft) {
        return chart.find(key, draft);
    }

    private void requestVariants(int[] ids) {
        var args = new NBTTagCompound();
        args.setIntArray("rows", ids);
        container.sendCommand("variantItems", args);
    }

    void choosePattern(StarmapChart.Node node, Rectangle anchor, boolean edit) {
        terminal.blur();
        editor.blurText();
        controls.blurSearch();
        patterns.open(node, new Rectangle(anchor.x / 2, anchor.y / 2, anchor.width / 2, anchor.height / 2),
            viewport.width() / 2, viewport.height() / 2, edit);
    }

    private void choosePattern(StarmapChart.Node choice, boolean edit) {
        var node = chart.current(choice);
        if (node != null && node.visible()) activate(node, edit);
        else controls.notice(I18n.format("gui.ae2.Starmap.stale"));
    }

    @Override
    protected void mouseClicked(int guiX, int guiY, int button) {
        int x = eventX(), y = eventY();
        press = Press.NONE;
        stopGlide();
        dragSample = System.nanoTime();
        moved = false;
        downX = lastX = x;
        downY = lastY = y;
        if (controls.jeiToggleAt(x, y)) {
            if (button == 0) toggleJei();
            return;
        }
        if (patterns.isOpen()) {
            patterns.click(x, y, button);
            return;
        }
        if (overJei(guiX, guiY)) return;
        if (terminal.hasSettingPopup()) {
            terminal.click(x, y, button);
            return;
        }
        if (editor.choosingProvider()) {
            editor.click(x, y, button);
            press = Press.EDITOR;
            return;
        }
        if (terminal.searchInputAt(x, y)) {
            controls.blurSearch();
            editor.blurText();
        }
        if (terminal.clickSearchHistory(x, y, button)) return;
        if (controls.clickMatch(x, y, button)) return;
        if (controls.contains(x, y)) {
            // Cleanroom updates the window IME on every GuiTextField.setFocused call.
            // Release the previous owner before the clicked field receives focus.
            terminal.blur();
            editor.blurText();
            controls.click(x, y, button);
            return;
        }
        controls.blurSearch();
        if (editor.isOpen()) {
            if (!terminal.bounds().contains(x, y)) terminal.blur();
            if (terminal.bounds().contains(x, y) && terminal.clickPopup(x, y, button)) {
                editor.blurText();
                press = Press.TERMINAL;
                return;
            }
            if (editor.click(x, y, button)) {
                if (mc.currentScreen == this) press = Press.EDITOR;
                return;
            }
            if (terminal.bounds().contains(x, y)) {
                dragResource = terminal.ingredientAt(x, y);
                if (dragResource != null && button == 0 && terminal.canDragIngredient()) press = Press.RESOURCE;
                else {
                    press = Press.TERMINAL;
                    terminal.click(x, y, button);
                }
                return;
            }
            if (bag.click(x, y, button)) {
                press = Press.BAG;
                return;
            }
        }
        if (button == 0 || button == 1) {
            press = Press.MAP;
            pressedNode = chart.hit(x, y);
        }
    }

    private int eventX() {
        return (int) viewport.mouseX(Mouse.getEventX());
    }

    private int eventY() {
        return (int) viewport.mouseY(Mouse.getEventY());
    }

    public Rectangle textFieldBounds(Rectangle bounds) {
        return viewport.guiBounds(new Rectangle(bounds.x * 2, bounds.y * 2, bounds.width * 2, bounds.height * 2));
    }

    @Override
    protected void mouseClickMove(int guiX, int guiY, int button, long elapsed) {
        int x = eventX(), y = eventY();
        moved |= Math.abs(x - downX) + Math.abs(y - downY) > 4;
        // Map motion is sampled once per rendered frame, independently of Minecraft ticks.
        if (controls.modifier.replacing()) controls.modifier.backpack.drag(x / 2, y / 2, button);
        if (press == Press.BAG) bag.drag(x, y, button);
        if (press == Press.EDITOR) editor.drag(x, y, button, elapsed);
        if (press == Press.TERMINAL) terminal.drag(x, y, button);
        if (moved && press != Press.MAP) {
            lastX = x;
            lastY = y;
        }
    }

    @Override
    protected void mouseReleased(int guiX, int guiY, int button) {
        int x = eventX(), y = eventY();
        controls.modifier.backpack.release(x / 2, y / 2, button);
        var capture = press;
        press = Press.NONE;
        switch (capture) {
            case BAG -> bag.release(x, y, button);
            case TERMINAL -> terminal.release(x, y, button);
            case EDITOR -> editor.release(x, y, button);
            case RESOURCE -> {
                if (!moved && terminal.bounds().contains(x, y)) terminal.click(x, y, button);
                else if (moved && editor.contains(x, y)) editor.ghost(x, y, new GenericStack(dragResource, 1));
                dragResource = null;
            }
            case MAP -> {
                if (button == 0 && moved) {
                    long now = System.nanoTime();
                    dragMap(x, y, now);
                    if (now - dragSample < 75_000_000L) glideFrame = now;
                }
                if (moved || overJei(guiX, guiY) || controls.contains(x, y) || overPanels(x, y)) return;
                if (pressedNode != null && pressedNode == chart.hit(x, y)) {
                    if (button == 0 && isCtrlKeyDown()) chart.toggleSelected(pressedNode);
                    else if (!controls.modifier.isOpen()) activate(pressedNode, button == 1);
                } else if (!controls.modifier.isOpen() && pressedNode == null) {
                    if (button == 1 && chart.hit(x, y) == null) {
                        openBlankEditor(downX, downY);
                    } else if (button == 0) {
                        closeEditor();
                        controls.closePopup();
                        selected = null;
                    }
                }
            }
        }
    }

    @Override
    public boolean handleAeMouseWheelInput() {
        int delta = Mouse.getEventDWheel();
        if (delta == 0 || viewport == null) return false;
        int x = eventX(), y = eventY();
        if (patterns.isOpen()) {
            patterns.scroll(delta);
            return true;
        }
        if (overJei((int) (x * viewport.renderScale()), (int) (y * viewport.renderScale()))) return false;
        if (terminal.hasSettingPopup() || terminal.draggingPopup()) return true;
        if (editor.choosingProvider()) return editor.scroll(x, y, delta);
        if (controls.scroll(x, y, delta) || controls.contains(x, y)) return true;
        if (editor.isOpen()) {
            if (editor.scroll(x, y, delta) || editor.contains(x, y)) return true;
            if (terminal.scroll(x, y, delta) || overPanels(x, y)) return true;
        }
        stopGlide();
        chart.queueZoom(x, y, delta);
        return true;
    }

    @Override
    protected void keyTyped(char typed, int key) throws IOException {
        if (patterns.isOpen()) {
            if (key == Keyboard.KEY_ESCAPE) patterns.close();
            return;
        }
        if (editor.choosingProvider() && editor.key(typed, key)) return;
        if (controls.key(typed, key)) return;
        int x = (int) viewport.mouseX(Mouse.getX()), y = (int) viewport.mouseY(Mouse.getY());
        if (editor.isOpen()) {
            if (key == Keyboard.KEY_ESCAPE && terminal.closePopup()) return;
            if (terminal.key(typed, key, x, y) || terminal.popupAt(x, y)) return;
            if (editor.key(typed, key) || bag.key(typed, key, x, y)) return;
        }
        if (key == Keyboard.KEY_ESCAPE) {
            if (controls.closePopup()) return;
            if (editor.isOpen()) {
                closeEditor();
                return;
            }
        }
        if (key == Keyboard.KEY_ESCAPE || mc.gameSettings.keyBindInventory.isActiveAndMatches(key)) {
            saveView();
            mc.player.closeScreen();
        }
    }

    public boolean isStarmapTextFocused() {
        return controls.isTyping() || terminal.typing() || (editor.isOpen() && editor.typing());
    }

    public boolean jeiEnabled() {
        return hasJei && jei;
    }

    public void toggleJei() {
        if (hasJei) jei = !jei;
    }

    public Rectangle jeiToggleBounds() {
        return viewport == null ? new Rectangle() : viewport.guiBounds(controls.jeiToggleBounds());
    }

    public List<Rectangle> jeiExclusions() {
        if (viewport == null) return ObjectLists.emptyList();
        var rectangles = new ObjectArrayList<Rectangle>();
        for (var area : controls.exclusionAreas()) rectangles.add(viewport.guiBounds(area));
        if (patterns.isOpen()) {
            var area = patterns.bounds();
            rectangles.add(viewport.guiBounds(new Rectangle(area.x * 2, area.y * 2, area.width * 2, area.height * 2)));
        }
        if (editor.isOpen()) {
            rectangles.add(viewport.guiBounds(terminal.bounds()));
            rectangles.add(viewport.guiBounds(bag.bounds()));
            for (var area : editor.exclusionAreas()) rectangles.add(viewport.guiBounds(area));
        }
        return rectangles;
    }

    public @Nullable GenericStack ingredientAt(int guiX, int guiY) {
        if (editor.choosingProvider() || terminal.hasSettingPopup() || terminal.draggingPopup()) return null;
        if (viewport == null) return null;
        int x = (int) viewport.fromGui(guiX), y = (int) viewport.fromGui(guiY);
        if (terminal.popupAt(x, y)) return null;
        if (patterns.isOpen()) return patterns.ingredient(x, y);
        if (controls.modifier.replacing() && controls.modifier.bounds().contains(x / 2, y / 2)) {
            return controls.modifier.ingredientAt(x / 2, y / 2);
        }
        if (controls.contains(x, y)) return null;
        if (editor.isOpen()) {
            if (editor.contains(x, y)) return editor.ingredient(x, y);
            if (bag.bounds().contains(x, y)) return bag.ingredient(x, y);
            if (terminal.bounds().contains(x, y)) {
                var item = terminal.ingredientAt(x, y);
                return item == null ? null : new GenericStack(item, 1);
            }
        }
        var node = chart.hit(x, y);
        return node == null ? null : new GenericStack(node.item(), Math.max(1, node.amount()));
    }

    public List<Rectangle> ghostAreas(GenericStack stack) {
        if (patterns.isOpen()) return ObjectLists.emptyList();
        if (controls.modifier.replacing()) {
            var result = new ObjectArrayList<Rectangle>(2);
            for (int i = 0; i < 2; i++) {
                var r = controls.modifier.ingredientBounds(i);
                result.add(viewport.guiBounds(new Rectangle(r.x * 2, r.y * 2, r.width * 2, r.height * 2)));
            }
            return result;
        }
        if (!editor.isOpen()) return ObjectLists.emptyList();
        var result = new ObjectArrayList<Rectangle>();
        for (var area : editor.ghostAreas(stack)) result.add(viewport.guiBounds(area));
        for (var area : terminal.pinAreas()) result.add(viewport.guiBounds(area));
        return result;
    }

    public @Nullable FakeSlot replacementMarkAt(int guiX, int guiY) {
        if (patterns.isOpen()) return null;
        return controls.modifier.markAt((int) viewport.fromGui(guiX) / 2, (int) viewport.fromGui(guiY) / 2);
    }

    public boolean acceptTerminalPin(int guiX, int guiY, GenericStack stack) {
        return editor.isOpen() && terminal.acceptPin((int) viewport.fromGui(guiX), (int) viewport.fromGui(guiY), stack.what());
    }

    public void acceptGhost(int guiX, int guiY, GenericStack stack) {
        if (patterns.isOpen()) return;
        var mark = replacementMarkAt(guiX, guiY);
        if (mark != null) mark.setFilterTo(GenericStack.wrapInItemStack(stack));
        else if (!acceptTerminalPin(guiX, guiY, stack) && editor.isOpen()) {
            editor.ghost((int) viewport.fromGui(guiX), (int) viewport.fromGui(guiY), stack);
        }
    }

    private enum Press {NONE, MAP, TERMINAL, RESOURCE, BAG, EDITOR}

    private record CachedMap(StarmapChart chart, StarmapSessionRows rows, long revision, int[] blocks, UUID device,
                             long drafts) {
    }

    private record ReturnState(UUID device, @Nullable StarmapEditorPanels.State editor,
                               @Nullable StarmapChart.Node selected, String[] searches,
                               NBTTagCompound view, boolean jei, @Nullable StarmapChart.MapPoint workspace) {
    }
}
