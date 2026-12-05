package ae2.client.gui.starmap;

import ae2.api.config.Settings;
import ae2.api.config.SortDir;
import ae2.api.config.SortOrder;
import ae2.api.config.TerminalStyle;
import ae2.api.config.ViewItems;
import ae2.api.util.IConfigManager;
import ae2.client.Point;
import ae2.client.gui.Icon;
import ae2.client.gui.Tooltip;
import ae2.client.gui.me.common.GuiMEStorage;
import ae2.client.gui.me.common.KeyTypeSelectionWindow;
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

/** Standard AE terminal sidebar rendered in the left panel's native 1x texture coordinates. */
final class StarmapTerminalToolbar {
    private static final Rectangle ORIGIN = new Rectangle();
    private final ContainerMEStorage container;
    private final Runnable refreshView;
    private final IConfigManager config;
    private final VerticalButtonBar rail = new VerticalButtonBar();
    private final ObjectList<IconButton> buttons = new ObjectArrayList<>();
    private final SettingToggleButton<SortOrder> sort;
    private final SettingToggleButton<ViewItems> view;
    private final SettingToggleButton<SortDir> direction;
    private final SettingToggleButton<TerminalStyle> size;
    private final ToggleButton freeze;
    private final Rectangle railBounds;
    private final int minimumHeight;
    @Nullable private KeyTypeSelectionWindow<?> typeWindow;

    StarmapTerminalToolbar(ContainerMEStorage container, Runnable refreshView, Point position) {
        this.container = container;
        this.refreshView = refreshView;
        this.config = container.getConfigManager();
        sort = add(new SettingToggleButton<>(Settings.SORT_BY, config.getSetting(Settings.SORT_BY),
            Platform::isSortOrderAvailable, this::cycleSetting));
        view = add(new SettingToggleButton<>(Settings.VIEW_MODE, config.getSetting(Settings.VIEW_MODE),
            this::cycleSetting));
        if (container.canConfigureTypeFilter()) {
            add(new SimpleIconButton(Icon.TYPE_FILTER_ALL, GuiText.ConfigureVisibleTypes.text(), this::typeTooltip,
                this::selectTypes));
        }
        direction = add(new SettingToggleButton<>(Settings.SORT_DIRECTION, config.getSetting(Settings.SORT_DIRECTION),
            this::cycleSetting));
        freeze = add(new ToggleButton(Icon.LOCKED, Icon.UNLOCKED, frozen -> {
            AEConfig.instance().setTerminalDisplayFrozen(frozen);
            refreshView.run();
        }));
        freeze.setTooltipOn(ObjectList.of(ButtonToolTips.TerminalDisplayFreeze.text(),
            ButtonToolTips.TerminalDisplayFreezeOn.text()));
        freeze.setTooltipOff(ObjectList.of(ButtonToolTips.TerminalDisplayFreeze.text(),
            ButtonToolTips.TerminalDisplayFreezeOff.text()));
        size = add(new SettingToggleButton<>(Settings.TERMINAL_STYLE, AEConfig.instance().getTerminalStyle(),
            this::cycleSize));
        rail.setPosition(position);
        minimumHeight = position.y() + rail.getMinimumHeight();
        rail.updateBeforeRender();
        var zones = new ObjectArrayList<Rectangle>();
        rail.addExclusionZones(zones, ORIGIN);
        railBounds = zones.getFirst();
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

    private void selectTypes() {
        if (GuiScreen.isShiftKeyDown()) {
            GuiMEStorage.cycleVisibleKeyTypes(container);
            refreshView.run();
        } else if (!closePopup() && Minecraft.getMinecraft().currentScreen instanceof GuiStarmap screen) {
            typeWindow = new KeyTypeSelectionWindow<>(screen, GuiText.ConfigureVisibleTypes.text());
            typeWindow.openAt(new Point(0, 4));
        }
    }

    boolean closePopup() {
        if (typeWindow == null || !typeWindow.isVisible()) return false;
        typeWindow.close();
        return true;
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

    void draw(int mouseX, int mouseY, float partialTicks) {
        sort.set(config.getSetting(Settings.SORT_BY));
        view.set(config.getSetting(Settings.VIEW_MODE));
        view.setValidValues(ViewItems.FLOWING, container.flowTrackingActive);
        direction.set(config.getSetting(Settings.SORT_DIRECTION));
        size.set(AEConfig.instance().getTerminalStyle());
        freeze.setState(AEConfig.instance().isTerminalDisplayFrozen());
        var mouse = new Point(mouseX, mouseY);
        var mc = Minecraft.getMinecraft();
        for (var button : buttons) button.drawButton(mc, mouseX, mouseY, partialTicks);
        if (typeWindow != null && typeWindow.isVisible()) {
            GuiStarmap.beginGuiLayer();
            typeWindow.updateBeforeRender();
            typeWindow.drawAbsoluteLayer(ORIGIN, mouse);
        }
    }

    boolean contains(int x, int y) {
        return railBounds.contains(x, y) || typeWindow != null && typeWindow.blocksMouseInteraction(x, y);
    }

    Rectangle bounds() {
        return typeWindow != null && typeWindow.isVisible() ? railBounds.union(typeWindow.getBounds())
            : new Rectangle(railBounds);
    }

    boolean click(int mouseX, int mouseY, int mouseButton) {
        var mouse = new Point(mouseX, mouseY);
        if (typeWindow != null && typeWindow.blocksMouseInteraction(mouseX, mouseY)) {
            if (mouseButton == 0) {
                typeWindow.onMouseDown(mouse, mouseButton);
                typeWindow.onMouseUp(mouse, mouseButton);
                refreshView.run();
            }
            return true;
        }
        if (!railBounds.contains(mouseX, mouseY)) return false;
        if (mouseButton != 0 && mouseButton != 1) return true;
        var mc = Minecraft.getMinecraft();
        for (var button : buttons) {
            if (!button.getTooltipArea().contains(mouseX, mouseY)) continue;
            button.playPressSound(mc.getSoundHandler());
            if (button == size) {
                cycleSize(size, mouseButton == 1);
            } else if (button instanceof SettingToggleButton<?> setting) {
                cycleSetting(setting, mouseButton == 1);
            } else {
                button.mouseReleased(mouseX, mouseY);
            }
            break;
        }
        return true;
    }

    List<String> tooltip(int mouseX, int mouseY) {
        Tooltip tip = typeWindow != null && typeWindow.blocksTooltips(mouseX, mouseY)
            ? typeWindow.getTooltip(mouseX, mouseY) : rail.getTooltip(mouseX, mouseY);
        if (tip == null) return ObjectLists.emptyList();
        var lines = new ObjectArrayList<String>(tip.content().size());
        for (var line : tip.content()) lines.add(line.getFormattedText());
        return lines;
    }
}
