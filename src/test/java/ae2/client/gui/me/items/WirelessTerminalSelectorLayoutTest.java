package ae2.client.gui.me.items;

import ae2.client.gui.me.items.WirelessUniversalTerminalSelectorWindow.Layout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WirelessTerminalSelectorLayoutTest {
    @Test
    void sixAlternativesFitInTwoRows() {
        assertEquals(new Layout(3, 2, 2, 58, 52), Layout.fit(6, 100, 100));
    }

    @ParameterizedTest
    @CsvSource({"0, 100, 100", "1, 21, 100", "1, 100, 33"})
    void emptyOrTooSmallHasNoHitArea(int count, int width, int height) {
        var layout = Layout.fit(count, width, height);
        assertEquals(0, layout.width());
        assertEquals(0, layout.height());
        assertEquals(-1, layout.buttonIndex(3, 12, 0, count));
    }

    @ParameterizedTest
    @CsvSource({"1, 22, 34", "5, 100, 100", "7, 40, 49", "12, 22, 34", "23, 120, 68"})
    void gridLookupMatchesVisibleButtonRectangles(int count, int width, int height) {
        var layout = Layout.fit(count, width, height);
        assertTrue(layout.height() <= height);
        for (int row = 0; row < layout.visibleRows(); row++) {
            // IconButton draws a 20-pixel background, shifted down one pixel on hover.
            // The selector scales it by 0.75 and translates it down one GUI pixel.
            double renderedBottom = 12 + row * 18 + 1 + (20 + 1) * 0.75;
            assertTrue(renderedBottom <= layout.height() - 4,
                "The hovered button background must stay above the panel's bottom border");
        }
        for (int first = 0; first <= layout.rows() - layout.visibleRows(); first++) {
            for (int y = -1; y <= layout.height(); y++) {
                for (int x = -1; x <= layout.width(); x++) {
                    int expected = -1;
                    for (int i = 0; i < layout.columns() * layout.visibleRows(); i++) {
                        int index = first * layout.columns() + i;
                        int left = 3 + i % layout.columns() * 18;
                        int top = 12 + i / layout.columns() * 18;
                        if (index < count && x >= left && x < left + 16 && y >= top && y < top + 16) {
                            expected = index;
                            break;
                        }
                    }
                    assertEquals(expected, layout.buttonIndex(x, y, first, count));
                }
            }
        }
    }
}
