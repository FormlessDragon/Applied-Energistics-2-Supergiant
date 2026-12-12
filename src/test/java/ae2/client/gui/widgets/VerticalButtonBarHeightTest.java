package ae2.client.gui.widgets;

import ae2.client.Point;
import ae2.client.gui.WidgetContainer;
import net.minecraft.client.gui.GuiButton;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerticalButtonBarHeightTest {
    @Test
    void positionsTheToggleBeforeTheFirstFrameAndAfterResizing() {
        var widgets = new WidgetContainer();
        var toolbar = new VerticalButtonBar();
        toolbar.setPosition(new Point(3, 1));
        var first = new GuiButton(0, 0, 0, 16, 16, "");
        var toggle = new GuiButton(1, 0, 0, 16, 16, "");
        toolbar.add(first);
        toolbar.add(toggle);
        widgets.add("toolbar", toolbar);
        widgets.populateScreen(_ -> {}, new Rectangle(130, 52, 200, 150), null);
        assertEquals(115, toggle.x);
        assertEquals(77, toggle.y);
        var bounds = toolbar.getBounds();
        first.visible = false;
        widgets.updateBeforeRender();
        assertSame(bounds, toolbar.getBounds());
        assertEquals(55, toggle.y);
        widgets.populateScreen(_ -> {}, new Rectangle(80, 20, 200, 150), null);
        assertEquals(65, toggle.x);
        assertEquals(23, toggle.y);
    }

    @Test
    void emptyOrHiddenToolbarHasNoMinimumHeight() {
        var toolbar = new VerticalButtonBar();
        assertEquals(0, toolbar.getMinimumHeight());

        var button = new GuiButton(0, 0, 0, 16, 16, "");
        button.visible = false;
        toolbar.add(button);
        assertEquals(0, toolbar.getMinimumHeight());
    }

    @Test
    void measuresVisibleButtonHeightsBeforeFirstLayout() {
        var toolbar = new VerticalButtonBar();
        toolbar.add(new GuiButton(0, 0, 0, 16, 16, ""));
        var button = new GuiButton(1, 0, 0, 16, 24, "");
        toolbar.add(button);

        assertEquals(58, toolbar.getMinimumHeight());

        toolbar.updateBeforeRender();
        assertTrue(toolbar.getMinimumHeight() > toolbar.getBounds().height + 3);

        button.visible = false;
        assertEquals(28, toolbar.getMinimumHeight());
    }
}
