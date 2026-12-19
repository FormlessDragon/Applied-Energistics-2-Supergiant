package ae2.client.gui.color;

import ae2.client.Point;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.Icon;
import ae2.client.gui.style.Blitter;
import ae2.client.gui.style.WidgetStyle;
import ae2.client.gui.widgets.SimpleIconButton;
import ae2.core.AppEng;
import ae2.core.localization.GuiText;
import ae2.util.ColorData;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.util.ResourceLocation;

import java.awt.Rectangle;
import java.util.function.Consumer;

public class ColorWindow extends ClickableArea {
    private static final ResourceLocation TEXTURE = AppEng.makeId("textures/guis/color_configer.png");
    private final Blitter background = Blitter.texture(TEXTURE, 200, 200).src(0, 0, 110, 95);

    private final Element[] elements;
    private final DraggableArea red;
    private final DraggableArea green;
    private final DraggableArea blue;
    private final DraggableArea alpha;
    private final ColorArea preview;
    private final GuiButton[] buttons;
    private Enum<?> configType;
    private boolean visible;

    public ColorWindow(int x, int y, int width, int height, AEBaseGui<?> parent, Runnable apply, Runnable cancel) {
        super(x, y, width, height, parent, () -> {
        });

        this.red = new DraggableArea(0, 0, 0, 0, parent);
        this.green = new DraggableArea(0, 0, 0, 0, parent);
        this.blue = new DraggableArea(0, 0, 0, 0, parent);
        this.alpha = new DraggableArea(0, 0, 0, 0, parent);
        this.preview = new ColorArea(0, 0, 0, 0, parent, () -> {});
        this.elements = new Element[]{
            new Element("color_red", this.red), new Element("color_green", this.green),
            new Element("color_blue", this.blue), new Element("color_alpha", this.alpha),
            new Element("color_preview", this.preview)
        };
        this.buttons = new GuiButton[]{
            new SimpleIconButton(Icon.ENTER, GuiText.Set.text(), apply),
            new SimpleIconButton(Icon.CLEAR, GuiText.Cancel.text(), cancel)
        };
    }

    public Enum<?> getConfigType() {
        return this.configType;
    }

    public ColorData getColor() {
        return this.preview.getColor();
    }

    private void setColor(ColorData color) {
        this.red.setValue(color.red());
        this.green.setValue(color.green());
        this.blue.setValue(color.blue());
        this.alpha.setValue(color.alpha());
        updatePreview();
    }

    public void open(Enum<?> configType, ColorData color) {
        this.configType = configType;
        setColor(color);
        setOpen(true);
    }

    public void close() {
        setOpen(false);
    }

    private void setOpen(boolean open) {
        this.visible = open;
        for (var button : this.buttons) {
            button.visible = open;
            button.enabled = open;
        }
    }

    @Override
    public boolean isVisible() {
        return this.visible;
    }

    @Override
    public void drawForegroundLayer(Rectangle bounds, Point mouse) {
    }

    @Override
    public void drawAbsoluteLayer(Rectangle bounds, Point mouse) {
        if (!this.visible) {
            return;
        }

        GlStateManager.disableDepth();
        this.background.dest(bounds.x + this.x, bounds.y + this.y).blit();
        for (Element element : this.elements) {
            element.area.draw();
        }
    }

    @Override
    public void populateScreen(Consumer<GuiButton> addWidget, Rectangle bounds, AEBaseGui<?> screen) {
        var style = screen.getStyle();
        if (style == null) {
            return;
        }

        Rectangle relativeBounds = new Rectangle(0, 0, bounds.width, bounds.height);
        for (Element element : this.elements) {
            WidgetStyle widgetStyle = style.getWidget(element.id);
            element.area.setPosition(widgetStyle.resolve(relativeBounds));
            element.area.setSize(widgetStyle.getWidth(), widgetStyle.getHeight());
        }

        positionButton(style.getWidget("color_apply"), this.buttons[0], relativeBounds, screen);
        positionButton(style.getWidget("color_cancel"), this.buttons[1], relativeBounds, screen);
        setOpen(this.visible);
        for (var button : this.buttons) addWidget.accept(button);
    }

    @Override
    public boolean clickRelative(double x, double y) {
        if (!this.visible || !isMouseOverRelative(x, y)) {
            return false;
        }

        for (Element element : this.elements) {
            if (element.area.clickRelative(x, y)) {
                updatePreview();
                return true;
            }
        }
        return true;
    }

    @Override
    public boolean onMouseDown(Point mousePos, int button) {
        if (!this.visible) {
            return false;
        }
        if (isMouseOverButton(mousePos)) {
            return false;
        }
        clickRelative(mousePos.x(), mousePos.y());
        return true;
    }

    @Override
    public boolean wantsAllMouseDownEvents() {
        return true;
    }

    @Override
    public void releaseRelative(double x, double y) {
        for (Element element : this.elements) {
            element.area.releaseRelative(x, y);
        }
    }

    @Override
    public boolean onMouseUp(Point mousePos, int button) {
        if (isMouseOverButton(mousePos)) {
            return false;
        }
        releaseRelative(mousePos.x(), mousePos.y());
        return this.visible;
    }

    @Override
    public boolean wantsAllMouseUpEvents() {
        return true;
    }

    @Override
    public boolean onMouseDrag(Point mousePos, int button) {
        for (Element element : this.elements) {
            if (element.area instanceof DraggableArea draggable) {
                float before = draggable.getValue();
                draggable.dragRelative(mousePos.x(), mousePos.y());
                if (draggable.getValue() != before) updatePreview();
            }
        }
        return this.visible;
    }

    private void updatePreview() {
        this.preview.setColor(new ColorData(this.alpha.getValue(), this.red.getValue(),
            this.green.getValue(), this.blue.getValue()));
    }

    private void positionButton(WidgetStyle widgetStyle, GuiButton button, Rectangle bounds, AEBaseGui<?> screen) {
        Point position = widgetStyle.resolve(bounds);
        button.x = screen.getGuiLeft() + position.x();
        button.y = screen.getGuiTop() + position.y();
        button.width = widgetStyle.getWidth();
        button.height = widgetStyle.getHeight();
    }

    private boolean isMouseOverButton(Point mousePos) {
        int absoluteX = this.screen.getGuiLeft() + mousePos.x();
        int absoluteY = this.screen.getGuiTop() + mousePos.y();
        for (GuiButton button : this.buttons) {
            if (button.visible && absoluteX >= button.x && absoluteY >= button.y
                && absoluteX < button.x + button.width && absoluteY < button.y + button.height) {
                return true;
            }
        }
        return false;
    }

    private record Element(String id, DrawableArea area) {
    }
}
