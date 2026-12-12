package ae2.client.gui;

import ae2.client.Point;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WidgetContainerTest {
    @Test
    void topmostBlockerHidesTheMouseOnlyFromUnderlyingWidgets() {
        var widgets = new WidgetContainer();
        var underneath = new Layer(true);
        var window = new Layer(true);
        var above = new Layer(false);
        widgets.add("underneath", underneath);
        widgets.add("window", window);
        widgets.add("above", above);
        widgets.populateScreen(_ -> {}, new Rectangle(110, 20, 200, 160), null);
        var mouse = new Point(-15, 5);
        var blocker = widgets.getMouseInteractionBlocker(mouse);
        assertSame(window, blocker);
        widgets.drawTextFields(mouse, blocker);
        assertTrue(underneath.mouse.x() < 0);
        assertEquals(new Point(95, 25), window.mouse);
        assertSame(window.mouse, above.mouse);
    }

    private static final class Layer implements ICompositeWidget {
        private final boolean blocks;
        private Point mouse;

        Layer(boolean blocks) {
            this.blocks = blocks;
        }

        @Override
        public void setPosition(Point position) {}

        @Override
        public void setSize(int width, int height) {}

        @Override
        public Rectangle getBounds() {
            return new Rectangle(-20, 0, 30, 30);
        }

        @Override
        public boolean blocksMouseInteraction(int mouseX, int mouseY) {
            return this.blocks && getBounds().contains(mouseX, mouseY);
        }

        @Override
        public void drawAbsoluteLayer(Rectangle bounds, Point mouse) {
            this.mouse = mouse;
        }
    }
}
