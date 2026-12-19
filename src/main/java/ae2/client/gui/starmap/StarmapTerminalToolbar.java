package ae2.client.gui.starmap;

import ae2.api.config.Setting;
import ae2.api.config.Settings;
import ae2.api.config.SortDir;
import ae2.api.config.SortOrder;
import ae2.api.config.TerminalStyle;
import ae2.api.config.ViewItems;
import ae2.api.util.IConfigManager;
import ae2.client.Point;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.GuiRenderLayers;
import ae2.client.gui.Icon;
import ae2.client.gui.Tooltip;
import ae2.client.gui.me.common.GuiMEStorage;
import ae2.client.gui.me.common.KeyTypeSelectionWindow;
import ae2.client.gui.widgets.GridSelectionPopup;
import ae2.client.gui.widgets.IconButton;
import ae2.client.gui.widgets.SettingToggleButton;
import ae2.client.gui.widgets.SimpleIconButton;
import ae2.client.gui.widgets.ToggleButton;
import ae2.client.gui.widgets.VerticalButtonBar;
import ae2.container.me.common.ContainerMEStorage;
import ae2.core.AEConfig;
import ae2.core.localization.ButtonToolTips;
import ae2.core.localization.GuiText;
import ae2.core.network.InitNetwork;
import ae2.core.network.serverbound.ConfigValueServerPacket;
import ae2.util.Platform;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import org.jetbrains.annotations.Nullable;

import java.awt.Rectangle;
import java.util.List;
import java.util.StringJoiner;
import java.util.function.Predicate;

/**
 * Standard AE terminal sidebar rendered in the left panel's native 1x texture coordinates.
 */
final class StarmapTerminalToolbar {
    private static final Rectangle ORIGIN = new Rectangle();
    private final ContainerMEStorage container;
    private final GuiStarmap screen;
    private final Runnable refreshView;
    private final IConfigManager config;
    private final VerticalButtonBar rail = new VerticalButtonBar();
    private final ObjectArrayList<IconButton> buttons = new ObjectArrayList<>();
    private final SettingToggleButton<SortOrder> sort;
    private final SettingToggleButton<ViewItems> view;
    private final SettingToggleButton<SortDir> direction;
    private final SettingToggleButton<TerminalStyle> size;
    private final ToggleButton freeze;
    private final Rectangle railBounds;
    private final int minimumHeight;
    private GridSelectionPopup<?> settingPopup;
    private IconButton pressedButton;
    private int viewportWidth, viewportHeight;
    private Rectangle viewport = new Rectangle();
    @Nullable
    private KeyTypeSelectionWindow<?> typeWindow;

    StarmapTerminalToolbar(GuiStarmap screen, ContainerMEStorage container, Runnable refreshView, Point position) {
        this.container = container;
        this.screen = screen;
        this.refreshView = refreshView;
        this.config = container.getConfigManager();
        sort = add(new SidebarSetting<>(Settings.SORT_BY, config.getSetting(Settings.SORT_BY),
            Platform::isSortOrderAvailable, this::cycleSetting));
        view = add(new SidebarSetting<>(Settings.VIEW_MODE, config.getSetting(Settings.VIEW_MODE),
            this::cycleSetting));
        if (container.canConfigureTypeFilter()) {
            add(new SimpleIconButton(Icon.TYPE_FILTER_ALL, GuiText.ConfigureVisibleTypes.text(), this::typeTooltip,
                this::selectTypes));
        }
        direction = add(new SidebarSetting<>(Settings.SORT_DIRECTION, config.getSetting(Settings.SORT_DIRECTION),
            this::cycleSetting));
        freeze = add(new ToggleButton(Icon.LOCKED, Icon.UNLOCKED, frozen -> {
            AEConfig.instance().setTerminalDisplayFrozen(frozen);
            refreshView.run();
        }));
        freeze.setTooltipOn(ObjectList.of(ButtonToolTips.TerminalDisplayFreeze.text(),
            ButtonToolTips.TerminalDisplayFreezeOn.text()));
        freeze.setTooltipOff(ObjectList.of(ButtonToolTips.TerminalDisplayFreeze.text(),
            ButtonToolTips.TerminalDisplayFreezeOff.text()));
        size = add(new SidebarSetting<>(Settings.TERMINAL_STYLE, AEConfig.instance().getTerminalStyle(),
            this::cycleSize));
        rail.setPosition(position);
        minimumHeight = position.y() + rail.getMinimumHeight();
        rail.updateBeforeRender();
        var zones = new ObjectArrayList<Rectangle>();
        rail.addExclusionZones(zones, ORIGIN);
        railBounds = zones.getFirst();
    }

    void setViewport(Rectangle area) {
        if (viewport.equals(area)) return;
        viewport = new Rectangle(area);
        viewportWidth = area.x + area.width;
        viewportHeight = area.y + area.height;
        if (typeWindow != null) typeWindow.setEmbeddedViewport(viewport);
    }

    boolean draggingPopup() {
        return typeWindow != null && typeWindow.wantsAllMouseUpEvents();
    }

    boolean drag(Point mouse, int button) {
        return typeWindow != null && typeWindow.onMouseDrag(mouse, button);
    }

    void release(Point mouse, int button) {
        var pressed = pressedButton;
        pressedButton = null;
        if (pressed != null) pressed.mouseReleased(mouse.x(), mouse.y());
        else if (typeWindow != null && typeWindow.onMouseUp(mouse, button)) refreshView.run();
    }

    boolean hasSettingPopup() {
        return settingPopup != null;
    }

    private void selectTypes() {
        if (GuiScreen.isShiftKeyDown()) {
            GuiMEStorage.cycleVisibleKeyTypes(container);
            refreshView.run();
        } else if (!closePopup()) {
            if (typeWindow == null)
                typeWindow = new KeyTypeSelectionWindow<>(screen, GuiText.ConfigureVisibleTypes.text());
            typeWindow.setEmbeddedViewport(viewport);
            typeWindow.openAt(new Point(0, 4));
        }
    }

    int minimumHeight() {
        return minimumHeight;
    }

    private <B extends IconButton> B add(B button) {
        rail.add(button);
        buttons.add(button);
        return button;
    }

    private List<ITextComponent> typeTooltip() {
        var names = new StringJoiner(", ");
        for (var type : container.getClientKeyTypeSelection().enabledSet()) {
            names.add(type.getDescription().getFormattedText());
        }
        return ObjectList.of(GuiText.ConfigureVisibleTypes.text(), new TextComponentString(names.toString()));
    }

    boolean closePopup() {
        if (settingPopup != null) {
            settingPopup = null;
            return true;
        }
        if (typeWindow == null || !typeWindow.isVisible()) return false;
        typeWindow.close();
        return true;
    }

    void draw(int mouseX, int mouseY, float partialTicks) {
        sort.set(config.getSetting(Settings.SORT_BY));
        view.set(config.getSetting(Settings.VIEW_MODE));
        view.setValidValues(ViewItems.FLOWING, container.flowTrackingActive);
        direction.set(config.getSetting(Settings.SORT_DIRECTION));
        size.set(AEConfig.instance().getTerminalStyle());
        freeze.setState(AEConfig.instance().isTerminalDisplayFrozen());
        var mc = Minecraft.getMinecraft();
        Object[] elements = buttons.elements();
        for (int i = 0, size = buttons.size(); i < size; i++) {
            ((IconButton) elements[i]).drawButton(mc, mouseX, mouseY, partialTicks);
        }
    }

    private <T extends Enum<T>> void cycleSetting(SettingToggleButton<T> button, boolean backwards) {
        T value = button.getNextValue(backwards);
        config.putSetting(button.getSetting(), value);
        button.set(value);
        InitNetwork.sendToServer(new ConfigValueServerPacket(container.windowId, button.getSetting(), value));
        refreshView.run();
    }

    private void cycleSize(SettingToggleButton<TerminalStyle> button, boolean backwards) {
        var nextSize = button.getNextValue(backwards);
        AEConfig.instance().setTerminalStyle(nextSize);
        button.set(nextSize);
        refreshView.run();
    }

    void drawBackground(int mouseX, int mouseY) {
        rail.drawBackgroundLayer(ORIGIN, new Point(mouseX, mouseY));
    }

    void drawPopup(int mouseX, int mouseY) {
        var mouse = new Point(mouseX, mouseY);
        if (settingPopup != null) {
            GuiRenderLayers.beginGuiLayer();
            settingPopup.render(Minecraft.getMinecraft(), mouseX, mouseY);
        }
        if (typeWindow != null && typeWindow.isVisible()) {
            GuiRenderLayers.beginGuiLayer();
            typeWindow.updateBeforeRender(mouse);
            typeWindow.drawAbsoluteLayer(ORIGIN, mouse);
        }
    }

    boolean contains(int x, int y) {
        return railBounds.contains(x, y)
            || settingPopup != null && settingPopup.contains(x, y)
            || typeWindow != null && typeWindow.blocksMouseInteraction(x, y);
    }

    Rectangle bounds() {
        var bounds = new Rectangle(railBounds);
        if (settingPopup != null) bounds.add(settingPopup.bounds());
        if (typeWindow != null && typeWindow.isVisible()) bounds.add(typeWindow.getBounds());
        return bounds;
    }

    boolean click(int mouseX, int mouseY, int mouseButton) {
        if (settingPopup != null) {
            var popup = settingPopup;
            settingPopup = null;
            if (mouseButton == 0 || mouseButton == 1) popup.mousePressed(mouseX, mouseY);
            return true;
        }
        var mouse = new Point(mouseX, mouseY);
        if (typeWindow != null && typeWindow.blocksMouseInteraction(mouseX, mouseY)) {
            if (mouseButton == 0) {
                typeWindow.onMouseDown(mouse, mouseButton);
            }
            return true;
        }
        if (!railBounds.contains(mouseX, mouseY)) return false;
        if (mouseButton != 0 && mouseButton != 1) return true;
        var mc = Minecraft.getMinecraft();
        Object[] elements = buttons.elements();
        for (int i = 0, size = buttons.size(); i < size; i++) {
            var button = (IconButton) elements[i];
            if (!button.getTooltipArea().contains(mouseX, mouseY)) continue;
            if (button instanceof SidebarSetting<?> setting) {
                if (setting.click(mouseX, mouseY, mouseButton)) pressedButton = button;
            } else if (button.mousePressed(mc, mouseX, mouseY)) {
                button.playPressSound(mc.getSoundHandler());
                pressedButton = button;
            }
            break;
        }
        return true;
    }

    List<String> tooltip(int mouseX, int mouseY) {
        if (settingPopup != null) {
            var lines = new ObjectArrayList<String>();
            for (var line : settingPopup.getTooltip(mouseX, mouseY)) lines.add(line.getFormattedText());
            return lines;
        }
        Tooltip tip = typeWindow != null && typeWindow.blocksTooltips(mouseX, mouseY)
            ? typeWindow.getTooltip(mouseX, mouseY) : rail.getTooltip(mouseX, mouseY);
        if (tip == null) return ObjectLists.emptyList();
        var lines = new ObjectArrayList<String>(tip.content().size());
        for (var line : tip.content()) lines.add(line.getFormattedText());
        return lines;
    }

    private final class SidebarSetting<T extends Enum<T>> extends SettingToggleButton<T> {
        SidebarSetting(Setting<T> setting, T value, IHandler<SettingToggleButton<T>> handler) {
            this(setting, value, ignored -> true, handler);
        }

        SidebarSetting(Setting<T> setting, T value, Predicate<T> available, IHandler<SettingToggleButton<T>> handler) {
            super(setting, value, available, handler);
        }

        @Override
        protected void openSelectionPopup(AEBaseGui<?> host) {
            closePopup();
            settingPopup = createSelectionPopup(0, 0, viewportWidth, viewportHeight);
        }

        boolean click(int x, int y, int button) {
            var mc = Minecraft.getMinecraft();
            if (!super.mousePressed(mc, x, y, button, screen)) return false;
            playPressSound(mc.getSoundHandler());
            return true;
        }
    }
}
