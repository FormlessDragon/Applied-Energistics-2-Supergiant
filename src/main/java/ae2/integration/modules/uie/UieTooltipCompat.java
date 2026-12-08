package ae2.integration.modules.uie;

import ae2.api.storage.cells.IStackTooltipDataProvider;
import ae2.client.gui.StackTooltipRenderer;
import ae2.items.storage.StorageCellTooltipComponent;
import neofontrender.api.client.tooltip.NfrTooltipApi;
import neofontrender.api.text.StructuredTextApi;
import neofontrender.api.text.route.TextRenderRouteApi;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Registers native AE2 tooltip content with UIE's layout pipeline.
 */
@SideOnly(Side.CLIENT)
public final class UieTooltipCompat {
    private static final boolean LOADED = Loader.isModLoaded("neofontrender_ui_enhancements");

    private UieTooltipCompat() {
    }

    public static void init() {
        if (LOADED) {
            Backend.init();
        }
    }

    public static boolean isRendering() {
        return LOADED && Backend.isRendering();
    }

    // Keep references to the optional API behind the mod-presence check.
    public static final class Backend {
        public static final String ANCHOR = NfrTooltipApi.visualAnchorLine("items", "ae2");
        private static final NfrTooltipApi.DocumentProvider PROVIDER = Backend::createDocument;
        private static final NfrTooltipApi.DocumentFinalizer FINALIZER = Backend::normalizeDocument;
        private static boolean initialized;

        private Backend() {
        }

        static void init() {
            if (initialized) return;
            StructuredTextApi.register(new NativeTooltipText());
            TextRenderRouteApi.register(new NativeTooltipText.Route());
            NfrTooltipApi.registerDocumentProvider(PROVIDER);
            NfrTooltipApi.registerDocumentFinalizer(FINALIZER);
            initialized = true;
        }

        static boolean isRendering() {
            return NfrTooltipApi.isModernRender();
        }

        static Optional<NfrTooltipApi.TooltipDocument> createDocument(ItemStack stack, List<String> lines) {
            if (stack == null || stack.isEmpty()
                || !(stack.getItem() instanceof IStackTooltipDataProvider provider)
                || findAnchor(lines) < 0) {
                return Optional.empty();
            }
            return provider.getTooltipImage(stack).filter(data -> data.getRowCount() > 0)
                           .map(data -> NfrTooltipApi.TooltipDocument.builder(stack, lines).add(new NativeContent(data)).build());
        }

        static NfrTooltipApi.TooltipDocument normalizeDocument(NfrTooltipApi.TooltipDocument document) {
            return normalizeDocument(document, Minecraft.getMinecraft().fontRenderer);
        }

        static NfrTooltipApi.TooltipDocument normalizeDocument(NfrTooltipApi.TooltipDocument document, FontRenderer font) {
            StorageCellTooltipComponent data = null;
            for (var node : document.nodes) {
                if (node instanceof NativeContent(StorageCellTooltipComponent data1)) {
                    data = data1;
                    break;
                }
            }
            if (data == null || findAnchor(document.lines) < 0) return document;

            List<String> lines = new ArrayList<>();
            boolean addedContent = false;
            for (String line : document.lines) {
                if (StackTooltipRenderer.isReservedTooltipLine(line) || ANCHOR.equals(line)) {
                    if (!addedContent) lines.addAll(NativeTooltipText.encode(data, font));
                    addedContent = true;
                } else {
                    lines.add(line);
                }
            }
            return new NfrTooltipApi.TooltipDocument(document.stack, lines, document.nodes);
        }

        public static int findAnchor(List<String> lines) {
            for (int i = 0; i < lines.size(); i++) {
                if (ANCHOR.equals(lines.get(i)) || StackTooltipRenderer.isReservedTooltipLine(lines.get(i))) return i;
            }
            return -1;
        }

        /**
         * Zero-size document contribution activates UIE's public document pipeline.
         */
        public record NativeContent(StorageCellTooltipComponent data) implements NfrTooltipApi.VisualNode {
            @Override
            public NfrTooltipApi.Kind kind() {
                return NfrTooltipApi.Kind.GROUP;
            }
        }
    }
}
