package ae2.client.gui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TooltipImageLayoutTest {
    private static final String RESERVED = "\u00a70\u00a7r\u00a70\u00a7r\u00a0\u00a0";

    @Test
    void nativeImagesFollowFinalWrappedLinesAndClampedTooltipOrigin() {
        var lines = List.of("wrapped title 1", "wrapped title 2", "bytes", "types", RESERVED, RESERVED);
        var layout = TooltipImageLayout.vanilla(11, 4, 140, lines);
        assertNotNull(layout);
        assertEquals(11, layout.x());
        assertEquals(46, layout.y());
        assertNull(TooltipImageLayout.vanilla(11, 4, 140, List.of("ordinary item")));
    }

    @Test
    void modernAnchorsAreNotTreatedAsFixedHeightVanillaRows() {
        assertNull(TooltipImageLayout.vanilla(20, 30, 160,
            List.of("title", "<nfr:anchor family=\"items\" producer=\"ae2\"/>")));
    }

    @Test
    void contentAndEllipsisStayWithinNarrowTooltipColumn() {
        var layout = new TooltipImageLayout(300, 200, 34);
        assertEquals(2, layout.columns());
        assertEquals(300, layout.cellX(2));
        assertEquals(217, layout.cellY(2));
        assertEquals(34, layout.contentHeight(3, true));
        for (int i = 0; i < 4; i++) {
            assertTrue(layout.cellX(i) + 16 <= layout.x() + layout.width());
        }
        var compact = new TooltipImageLayout(10, 20, 27);
        assertEquals(17, compact.contentHeight(1, 10));
        assertEquals(27, compact.moreX(1, 10));
        assertEquals(20, compact.moreY(1, 10));
        assertEquals(34, compact.contentHeight(1, 14));
    }

    @Test
    void tooltipDepthBudgetLeavesRoomForForeignItemModelsAndCountOverlays() {
        assertTrue(GuiRenderLayers.REPOSITORY_ITEM < GuiRenderLayers.FLOATING_WINDOW);
        assertTrue(GuiRenderLayers.FLOATING_WINDOW < GuiRenderLayers.SEARCH_ASSIST);
        assertTrue(GuiRenderLayers.SEARCH_ASSIST < GuiRenderLayers.CONFIRMATION);
        assertTrue(GuiRenderLayers.CONFIRMATION < GuiRenderLayers.TOOLTIP);
        assertTrue(GuiRenderLayers.TOOLTIP + 500 + 150 < 1000);
        assertTrue(GuiRenderLayers.TOOLTIP + 500 + 200 < 1000);
        assertTrue(GuiRenderLayers.TOOLTIP + GuiRenderLayers.TOOLTIP_IMAGE + 150 < 1000);
        assertTrue(GuiRenderLayers.TOOLTIP + GuiRenderLayers.TOOLTIP_IMAGE_TEXT
            + GuiRenderLayers.ITEM_AMOUNT < 1000);
    }
}
