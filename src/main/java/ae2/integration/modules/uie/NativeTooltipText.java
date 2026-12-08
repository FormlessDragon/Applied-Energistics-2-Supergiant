package ae2.integration.modules.uie;

import ae2.client.gui.StackTooltipRenderer;
import ae2.client.gui.TooltipImageLayout;
import ae2.items.storage.StorageCellTooltipComponent;
import neofontrender.api.text.route.TextInlineBounds;
import neofontrender.api.text.route.TextRenderRoute;
import neofontrender.api.text.route.TextRenderRouteLayout;
import neofontrender.api.text.route.TextRenderRouteRequest;
import neofontrender.text.InlineContent;
import neofontrender.text.InlineLayout;
import neofontrender.text.StructuredText;
import neofontrender.text.pipeline.StructuredTextMiddleware;
import neofontrender.text.pipeline.StructuredTextRewriter;
import neofontrender.text.pipeline.TextPipelinePlugin;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Public NFR extension: native AE2 cells are atomic inline objects, never rasterized item substitutes.
 */
final class NativeTooltipText implements TextPipelinePlugin, StructuredTextMiddleware {
    static final String ID = "ae2:cell_tooltip";
    private static final String KIND = "ae2:cell_tooltip_part";
    private static final Pattern TOKEN = Pattern.compile("<ae2:cell ([0-9a-f]+):([0-9]+)/>");
    private static final AtomicLong NEXT_ID = new AtomicLong();
    // Tooltips and route layouts are cached by NFR. Bound retained snapshots as well;
    // immutable parts already captured by a layout remain valid after eviction.
    private static final Map<String, List<Part>> SNAPSHOTS = new LinkedHashMap<>(256, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, List<Part>> eldest) {
            return size() > 256;
        }
    };

    static List<String> encode(StorageCellTooltipComponent data, FontRenderer font) {
        List<Part> parts = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        String id = Long.toHexString(NEXT_ID.incrementAndGet());
        StringBuilder content = new StringBuilder();
        for (var stack : data.content()) {
            append(content, id, parts, new Part(new StorageCellTooltipComponent(List.of(), List.of(stack),
                false, data.showAmounts()), false, TooltipImageLayout.ROW_HEIGHT));
        }
        if (data.hasMoreContent()) {
            append(content, id, parts, new Part(new StorageCellTooltipComponent(List.of(), List.of(), true, false),
                false, Math.max(1, font.getStringWidth("...") + 2)));
        }
        if (!content.isEmpty()) lines.add(content.toString());
        StringBuilder upgrades = new StringBuilder();
        for (int i = 0; i < data.upgrades().size(); i++) {
            var upgrade = new StorageCellTooltipComponent(List.of(data.upgrades().get(i)), List.of(), false, false);
            // Measure labels before route selection, where NFR deliberately bypasses
            // nested text measurements to prevent recursive route dispatch.
            int width = i == 0 ? StackTooltipRenderer.getWidth(upgrade, font) : TooltipImageLayout.ROW_HEIGHT;
            append(upgrades, id, parts, new Part(upgrade, i == 0, width));
        }
        if (!upgrades.isEmpty()) lines.add(upgrades.toString());
        synchronized (SNAPSHOTS) {
            SNAPSHOTS.put(id, List.copyOf(parts));
        }
        return lines;
    }

    private static void append(StringBuilder text, String id, List<Part> parts, Part part) {
        text.append("<ae2:cell ").append(id).append(':').append(parts.size()).append("/>");
        parts.add(part);
    }

    private static Part find(String id, String index) {
        try {
            int i = Integer.parseInt(index);
            synchronized (SNAPSHOTS) {
                var parts = SNAPSHOTS.get(id);
                return parts != null && i >= 0 && i < parts.size() ? parts.get(i) : null;
            }
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Collection<? extends StructuredTextMiddleware> structuredMiddlewares() {
        return List.of(this);
    }

    @Override
    public StructuredText process(StructuredText input) {
        var matcher = TOKEN.matcher(input.plainText());
        List<StructuredTextRewriter.Replacement> replacements = new ArrayList<>();
        while (matcher.find()) {
            if (find(matcher.group(1), matcher.group(2)) == null) continue;
            var descriptor = new InlineContent(KIND, matcher.group(), "AE2 storage cell content", false, null,
                Map.of(), InlineLayout.legacy(TooltipImageLayout.ROW_HEIGHT, false));
            replacements.add(StructuredTextRewriter.inline(matcher.start(), matcher.end(), descriptor));
        }
        return StructuredTextRewriter.rewrite(input, replacements, ID);
    }

    record Part(StorageCellTooltipComponent data, boolean upgradeLabel, int width) {
        void draw(FontRenderer font, float x, float y) {
            GlStateManager.pushMatrix();
            try {
                GlStateManager.translate(x, y, 0);
                StackTooltipRenderer.INSTANCE.drawTooltipComponent(Minecraft.getMinecraft(), font, data,
                    new TooltipImageLayout(0, 0, Math.max(16, width)), upgradeLabel);
            } finally {
                GlStateManager.popMatrix();
            }
        }
    }

    static final class Route implements TextRenderRoute {
        @Override
        public String id() {
            return ID;
        }

        @Override
        public int priority() {
            return 1000;
        }

        @Override
        public boolean supports(TextRenderRouteRequest request) {
            var spans = request.structuredText().inlineSpans();
            if (spans.isEmpty()) return false;
            for (var span : spans) if (!KIND.equals(span.content().kind())) return false;
            return request.structuredText().plainText().replace("\uFFFC", "").isEmpty();
        }

        @Override
        public TextRenderRouteLayout layout(TextRenderRouteRequest request) {
            List<PlacedPart> parts = new ArrayList<>();
            int x = 0;
            for (var span : request.structuredText().inlineSpans()) {
                var matcher = TOKEN.matcher(span.content().key());
                if (!matcher.matches()) return null;
                var part = find(matcher.group(1), matcher.group(2));
                if (part == null) return null;
                int width = part.width();
                parts.add(new PlacedPart(part, matcher.group(), x, width));
                x += width;
            }
            return new Layout(request, parts, x);
        }
    }

    record PlacedPart(Part part, String token, int x, int width) {
    }

    static final class Layout implements TextRenderRouteLayout {
        private final TextRenderRouteRequest request;
        private final List<PlacedPart> parts;
        private final List<TextInlineBounds> bounds;
        private final int width;

        Layout(TextRenderRouteRequest request, List<PlacedPart> parts, int width) {
            this.request = request;
            this.parts = List.copyOf(parts);
            this.width = width;
            List<TextInlineBounds> measured = new ArrayList<>();
            int search = 0;
            for (int i = 0; i < parts.size(); i++) {
                var part = parts.get(i);
                int start = request.source().indexOf(part.token(), search);
                int end = start + part.token().length();
                measured.add(new TextInlineBounds(start, end, part.x(), 0, part.width(), height(),
                    request.structuredText().inlineSpans().get(i).content()));
                search = end;
            }
            bounds = List.copyOf(measured);
        }

        @Override
        public String routeId() {
            return ID;
        }

        @Override
        public boolean handled() {
            return true;
        }

        @Override
        public String source() {
            return request.source();
        }

        @Override
        public StructuredText structuredText() {
            return request.structuredText();
        }

        @Override
        public float advance() {
            return width;
        }

        @Override
        public float height() {
            return TooltipImageLayout.ROW_HEIGHT;
        }

        @Override
        public List<TextInlineBounds> inlineBounds() {
            return bounds;
        }

        List<PlacedPart> parts() {
            return parts;
        }

        @Override
        public void draw(float x, float y) {
            for (var part : parts) part.part().draw(request.font(), x + part.x(), y);
        }

        @Override
        public int sourceIndexAt(float localX) {
            for (var bound : bounds) {
                if (localX < bound.x() + bound.width() / 2) return bound.sourceStart();
                if (localX < bound.x() + bound.width()) return bound.sourceEnd();
            }
            return source().length();
        }

        @Override
        public float widthToSource(int sourceIndex) {
            for (var bound : bounds) {
                if (sourceIndex <= bound.sourceStart()) return bound.x();
                if (sourceIndex < bound.sourceEnd()) return bound.x() + bound.width();
            }
            return width;
        }

        @Override
        public int sourceIndexFitting(float maximumWidth) {
            int end = 0;
            for (var bound : bounds) {
                if (bound.x() + bound.width() > maximumWidth) break;
                end = bound.sourceEnd();
            }
            return end;
        }

        @Override
        public int sourceStartFittingReverse(float maximumWidth) {
            int start = source().length();
            for (int i = bounds.size() - 1; i >= 0; i--) {
                var bound = bounds.get(i);
                if (width - bound.x() > maximumWidth) break;
                start = bound.sourceStart();
            }
            return start;
        }

        @Override
        public int sizeToWidth(float maximumWidth, boolean cjkLineBreak) {
            int fitting = sourceIndexFitting(maximumWidth);
            // A slot is indivisible. Even a viewport narrower than one icon must
            // consume its complete source token, never expose markup as text.
            return fitting > 0 ? fitting : bounds.getFirst().sourceEnd();
        }
    }
}
