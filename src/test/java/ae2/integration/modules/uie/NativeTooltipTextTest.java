package ae2.integration.modules.uie;

import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.GenericStack;
import ae2.items.storage.StorageCellTooltipComponent;
import neofontrender.api.text.StructuredTextApi;
import neofontrender.api.text.route.TextRenderRouteApi;
import neofontrender.api.text.route.TextRenderRouteRequest;
import neofontrender.text.SourceMap;
import neofontrender.text.StructuredText;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.resources.I18n;
import net.minecraft.client.resources.Locale;
import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.FluidRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativeTooltipTextTest {
    private static FontRenderer font;
    private static Object previousLocale;

    @BeforeAll
    static void bootstrap() throws Exception {
        Bootstrap.register();
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        font = (HeadlessFont) ((Unsafe) field.get(null)).allocateInstance(HeadlessFont.class);
        var locale = I18n.class.getDeclaredField("i18nLocale");
        locale.setAccessible(true);
        previousLocale = locale.get(null);
        locale.set(null, new Locale());
    }

    @AfterAll
    static void cleanup() throws Exception {
        var locale = I18n.class.getDeclaredField("i18nLocale");
        locale.setAccessible(true);
        locale.set(null, previousLocale);
    }

    private static StorageCellTooltipComponent content(int count) {
        return new StorageCellTooltipComponent(List.of(), Collections.nCopies(count,
            new GenericStack(AEFluidKey.of(FluidRegistry.WATER), Long.MAX_VALUE)), false, true);
    }

    private static StructuredText literal(String text) {
        int[] boundaries = new int[text.length() + 1];
        for (int i = 0; i < boundaries.length; i++) boundaries[i] = i;
        return new StructuredText(text, text, List.of(), List.of(), List.of(),
            new SourceMap(text.length(), boundaries, boundaries));
    }

    private static NativeTooltipText.Layout layout(String source) {
        var parsed = new NativeTooltipText().process(literal(source));
        var request = new TextRenderRouteRequest(font, source, parsed, 8, 0xFFFFFFFF, true, false);
        var route = new NativeTooltipText.Route();
        assertTrue(route.supports(request));
        return (NativeTooltipText.Layout) route.layout(request);
    }

    @Test
    void publicMiddlewareRegistrationParsesInlineContentAndRetainsSourceMappings() {
        var source = NativeTooltipText.encode(content(3), font).getFirst();
        try (var registration = StructuredTextApi.register(new NativeTooltipText())) {
            assertTrue(StructuredTextApi.middlewareIds().contains(NativeTooltipText.ID));
            var parsed = StructuredTextApi.parse(source);
            assertEquals("\uFFFC\uFFFC\uFFFC", parsed.plainText());
            assertEquals(3, parsed.inlineSpans().size());
            assertTrue(parsed.appliedMiddlewareIds().contains(NativeTooltipText.ID));
            assertEquals(0, parsed.sourceMap().sourceStart(0));
            assertEquals(source.length(), parsed.sourceMap().sourceEnd(3));
            assertFalse(parsed.inlineSpans().getFirst().content().resolved());
        }
    }

    @Test
    void nativeSlotsWrapOnlyAtCompleteTokensAndKeepTheirOriginalSize() {
        String source = NativeTooltipText.encode(content(5), font).getFirst();
        List<String> wrapped = new ArrayList<>();
        String remaining = source;
        while (!remaining.isEmpty()) {
            int end = layout(remaining).sizeToWidth(34, true);
            wrapped.add(remaining.substring(0, end));
            remaining = remaining.substring(end);
        }
        assertEquals(3, wrapped.size());
        assertEquals(source, String.join("", wrapped));
        for (int i = 0; i < wrapped.size(); i++) {
            var row = layout(wrapped.get(i));
            assertEquals(i == 2 ? 17 : 34, row.advance());
            assertEquals(17, row.height());
            assertEquals(i == 2 ? 1 : 2, row.inlineBounds().size());
        }
        var narrow = layout(source);
        assertEquals(narrow.inlineBounds().getFirst().sourceEnd(), narrow.sizeToWidth(1, true));
        assertEquals(0, narrow.sourceIndexFitting(1));
        assertTrue(narrow.sizeToWidth(1, true) > 1);
    }

    @Test
    void publicRouteDispatcherSelectsNativeRendererAndWrapsItsSourceWithoutInjection() {
        var source = NativeTooltipText.encode(content(5), font).getFirst();
        try (var middleware = StructuredTextApi.register(new NativeTooltipText());
             var renderer = TextRenderRouteApi.register(new NativeTooltipText.Route())) {
            var selected = TextRenderRouteApi.layout(font, source);
            assertEquals(NativeTooltipText.ID, selected.routeId());
            assertTrue(selected.handled());
            assertEquals(85, selected.advance());
            var wrapped = TextRenderRouteApi.wrap(font, source, 34);
            assertEquals(3, wrapped.size());
            assertEquals(source, String.join("", wrapped));
            for (var line : wrapped) {
                var row = TextRenderRouteApi.layout(font, line);
                assertEquals(NativeTooltipText.ID, row.routeId());
                assertTrue(row.advance() <= 34);
                assertEquals(17, row.height());
            }
        }
    }

    @Test
    void nativeQuantityFluidAndUpgradeSemanticsArePreservedAcrossMiddlewareAndLayout() {
        var fluid = new GenericStack(AEFluidKey.of(FluidRegistry.WATER), Long.MAX_VALUE);
        var upgrade = new ItemStack(new Item(), 3);
        var data = new StorageCellTooltipComponent(List.of(upgrade, upgrade), List.of(fluid), true, true);
        var lines = NativeTooltipText.encode(data, font);
        assertEquals(2, lines.size());
        var content = layout(lines.getFirst());
        assertEquals(2, content.inlineBounds().size());
        assertEquals(17 + font.getStringWidth("...") + 2, content.advance());
        var upgrades = layout(lines.getLast());
        int firstWidth = (int) upgrades.inlineBounds().getFirst().width();
        var firstRow = layout(lines.getLast().substring(0, upgrades.sizeToWidth(firstWidth, true)));
        var secondRow = layout(lines.getLast().substring(upgrades.sizeToWidth(firstWidth, true)));
        assertTrue(firstRow.advance() > 17);
        assertEquals(17, secondRow.advance());
        assertTrue(content.parts().getFirst().part().data().showAmounts());
        assertSame(fluid, content.parts().getFirst().part().data().content().getFirst());
        assertEquals(Long.MAX_VALUE, content.parts().getFirst().part().data().content().getFirst().amount());
        assertSame(upgrade, upgrades.parts().getFirst().part().data().upgrades().getFirst());
        assertTrue(upgrades.parts().getFirst().part().upgradeLabel());
        assertFalse(upgrades.parts().getLast().part().upgradeLabel());
    }

    @Test
    void routeDoesNotClaimOrdinaryTextOrStaleUnknownTokens() {
        var middleware = new NativeTooltipText();
        var route = new NativeTooltipText.Route();
        for (String source : List.of("ordinary text", "<ae2:cell 0:999/>", "<ae2:cell bad:9999999999999/>")) {
            var input = literal(source);
            assertSame(input, middleware.process(input));
            assertFalse(route.supports(new TextRenderRouteRequest(font, source, input, 8, -1, false, false)));
        }
    }

    @Test
    void hitTestingAndReverseTrimmingRespectAtomicSourceBoundaries() {
        var row = layout(NativeTooltipText.encode(content(3), font).getFirst());
        var bounds = row.inlineBounds();
        assertEquals(bounds.get(0).sourceStart(), row.sourceIndexAt(0));
        assertEquals(bounds.get(0).sourceEnd(), row.sourceIndexAt(16));
        assertEquals(bounds.get(1).sourceEnd(), row.sourceIndexFitting(34));
        assertEquals(bounds.get(1).sourceStart(), row.sourceStartFittingReverse(34));
        assertEquals(34, row.widthToSource(bounds.get(1).sourceEnd()));
    }

    private static final class HeadlessFont extends FontRenderer {
        private HeadlessFont() {
            super(null, null, null, false);
        }

        @Override
        public int getStringWidth(String text) {
            return text.length() * 6;
        }
    }
}
