package ae2.client.gui;

import ae2.api.client.AEKeyRendering;
import ae2.api.stacks.AmountFormat;
import ae2.api.stacks.GenericStack;
import ae2.api.storage.cells.IStackTooltipDataProvider;
import ae2.client.gui.me.common.StackSizeRenderer;
import ae2.core.AEConfig;
import ae2.core.localization.GuiText;
import ae2.integration.Integrations;
import ae2.integration.modules.uie.UieTooltipCompat;
import ae2.items.misc.GenericResourcePackageItem;
import ae2.items.storage.StorageCellTooltipComponent;
import ae2.util.CollectionLoops;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.RenderItem;
import net.minecraft.item.ItemStack;
import net.minecraftforge.client.event.RenderTooltipEvent;
import net.minecraftforge.event.entity.player.ItemTooltipEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.GL11;

import java.util.List;

@SideOnly(Side.CLIENT)
public class StackTooltipRenderer {
    public static final StackTooltipRenderer INSTANCE = new StackTooltipRenderer();
    private static final float TOOLTIP_IMAGE_Z_LEVEL = GuiRenderLayers.TOOLTIP_IMAGE;
    private static final float TOOLTIP_CONTENT_TEXT_Z_LEVEL = GuiRenderLayers.TOOLTIP_IMAGE_TEXT;

    private static final char SECTION_SIGN = 167;
    private static final String RESERVED_LINE_PREFIX = new String(
        new char[]{SECTION_SIGN, '0', SECTION_SIGN, 'r', SECTION_SIGN, '0', SECTION_SIGN, 'r'});
    private static final int ROW_HEIGHT = TooltipImageLayout.ROW_HEIGHT;
    private static final int SLOT_STEP = 17;
    private static final int UPGRADES_LABEL_GAP = 2;

    private StackTooltipRenderer() {
    }

    private static int getHeight(StorageCellTooltipComponent data) {
        return data.getRowCount() * ROW_HEIGHT;
    }

    public static int getWidth(StorageCellTooltipComponent data, FontRenderer font) {
        int width = 0;

        if (!data.content().isEmpty()) {
            int contentWidth = data.content().size() * SLOT_STEP;
            if (data.hasMoreContent()) {
                contentWidth += getEllipsisWidth(font);
            }
            width = Math.max(width, contentWidth);
        }

        if (!data.upgrades().isEmpty()) {
            int upgradesWidth = font.getStringWidth(getUpgradesLabel())
                + UPGRADES_LABEL_GAP
                + data.upgrades().size() * SLOT_STEP;
            width = Math.max(width, upgradesWidth);
        }

        return width;
    }

    public static int getHeight(StorageCellTooltipComponent data, FontRenderer font, int width) {
        var layout = new TooltipImageLayout(0, 0, Math.max(16, width));
        int height = data.content().isEmpty() ? 0 : layout.contentHeight(data.content().size(),
            data.hasMoreContent() ? getEllipsisWidth(font) : 0);
        return height + (data.upgrades().isEmpty() ? 0 : ROW_HEIGHT);
    }

    private static int getReservedLineCount(StorageCellTooltipComponent data) {
        return Math.max(data.getRowCount(), (getHeight(data) + 9) / 10);
    }

    private static String createSpacer(FontRenderer font, int width) {
        // Thaumcraft treats four ASCII spaces as an aspect anchor. NBSP has the same
        // invisible width in Forge's font renderer without matching that anchor.
        int spaceWidth = Math.max(1, font.getStringWidth("\u00a0"));
        int chars = Math.max(1, (width + spaceWidth - 1) / spaceWidth);
        return "\u00a0".repeat(chars);
    }

    private static String createReservedLine(FontRenderer font, int width) {
        return RESERVED_LINE_PREFIX + createSpacer(font, width);
    }

    private static int getEllipsisWidth(FontRenderer font) {
        return Math.max(1, font.getStringWidth("...") + 2);
    }

    public static boolean isReservedTooltipLine(String line) {
        return line != null && line.contains(RESERVED_LINE_PREFIX);
    }

    private static void renderContentRow(Minecraft minecraft, FontRenderer font, TooltipImageLayout layout,
                                         StorageCellTooltipComponent data) {
        var content = data.content();
        int size = content.size();
        for (int i = 0; i < size; i++) {
            AEKeyRendering.drawInGui(minecraft, layout.cellX(i), layout.cellY(i), content.get(i).what());
        }

        GlStateManager.pushMatrix();
        try {
            GlStateManager.translate(0.0F, 0.0F, TOOLTIP_CONTENT_TEXT_Z_LEVEL - TOOLTIP_IMAGE_Z_LEVEL);
            if (data.hasMoreContent()) {
                int index = size;
                int moreWidth = getEllipsisWidth(font);
                font.drawStringWithShadow("...", layout.moreX(index, moreWidth) + 2,
                    layout.moreY(index, moreWidth) + 2, 0xFFFFFF);
            }

            if (data.showAmounts()) {
                boolean useLargeFonts = AEConfig.instance().isUseLargeFonts();
                AmountFormat format = useLargeFonts ? AmountFormat.SLOT_LARGE_FONT : AmountFormat.SLOT;
                for (int i = 0; i < size; i++) {
                    var stack = content.get(i);
                    var amount = stack.what().formatAmount(stack.amount(), format);
                    StackSizeRenderer.renderSizeLabel(font, layout.cellX(i), layout.cellY(i), amount, useLargeFonts);
                }
            }
        } finally {
            GlStateManager.popMatrix();
        }
    }

    private static void renderUpgradesRow(RenderItem renderItem, FontRenderer font, int x, int y,
                                          StorageCellTooltipComponent data, boolean showLabel) {
        var label = showLabel ? getUpgradesLabel() : "";
        int labelY = y + (16 - font.FONT_HEIGHT) / 2;

        int xOffset = showLabel ? font.getStringWidth(label) + UPGRADES_LABEL_GAP : 0;
        TooltipGlState previousGlState = TooltipGlState.capture();
        for (ItemStack upgrade : data.upgrades()) {
            renderItem.renderItemAndEffectIntoGUI(upgrade, x + xOffset, y);
            renderItem.renderItemOverlayIntoGUI(font, upgrade, x + xOffset, y, null);
            xOffset += SLOT_STEP;
        }

        GlStateManager.pushMatrix();
        try {
            GlStateManager.translate(0.0F, 0.0F, TOOLTIP_CONTENT_TEXT_Z_LEVEL - TOOLTIP_IMAGE_Z_LEVEL);
            GlStateManager.disableLighting();
            GlStateManager.disableDepth();
            GlStateManager.enableBlend();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            font.drawString(label, x, labelY, 0x7E7E7E);
        } finally {
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            previousGlState.restore();
            GlStateManager.popMatrix();
        }
    }

    private static String getUpgradesLabel() {
        return GuiText.StorageCellTooltipUpgrades.getLocal();
    }

    private static void setBlend(boolean enabled) {
        if (enabled) {
            GlStateManager.enableBlend();
        } else {
            GlStateManager.disableBlend();
        }
    }

    private static void setColorMaterial(boolean enabled) {
        if (enabled) {
            GlStateManager.enableColorMaterial();
        } else {
            GlStateManager.disableColorMaterial();
        }
    }

    private static void setDepth(boolean enabled) {
        if (enabled) {
            GlStateManager.enableDepth();
        } else {
            GlStateManager.disableDepth();
        }
    }

    private static void setLight(int light, boolean enabled) {
        if (enabled) {
            GlStateManager.enableLight(light);
        } else {
            GlStateManager.disableLight(light);
        }
    }

    private static void setLighting(boolean enabled) {
        if (enabled) {
            GlStateManager.enableLighting();
        } else {
            GlStateManager.disableLighting();
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void appendTooltipRows(ItemTooltipEvent event) {
        var stack = event.getItemStack();

        var unwrapped = GenericStack.unwrapItemStack(stack);
        if (unwrapped != null && !(stack.getItem() instanceof GenericResourcePackageItem)) {
            event.getToolTip().clear();
            for (var line : AEKeyRendering.getTooltip(unwrapped.what())) {
                event.getToolTip().add(line.getFormattedText());
            }
            return;
        }

        if (stack.isEmpty() || !(stack.getItem() instanceof IStackTooltipDataProvider provider)) {
            Integrations.hei().appendIngredientActionTooltip(event);
            return;
        }

        var data = provider.getTooltipImage(stack).orElse(null);
        if (data == null || data.getRowCount() == 0) {
            Integrations.hei().appendIngredientActionTooltip(event);
            return;
        }

        var font = Minecraft.getMinecraft().fontRenderer;
        String spacer = createReservedLine(font, getWidth(data, font));
        int lineCount = getReservedLineCount(data);
        for (int i = 0; i < lineCount; i++) {
            event.getToolTip().add(spacer);
        }
        Integrations.hei().appendIngredientActionTooltip(event);
    }

    @SubscribeEvent
    public void drawTooltipImage(RenderTooltipEvent.PostText event) {
        TooltipImageLayout layout = TooltipImageLayout.vanilla(event.getX(), event.getY(), event.getWidth(), event.getLines());
        if (layout != null)
            drawTooltipImage(Minecraft.getMinecraft(), event.getFontRenderer(), event.getStack(), layout);
    }

    public void drawTooltipImage(Minecraft minecraft, FontRenderer font, ItemStack stack, int tooltipX, int tooltipY,
                                 int tooltipHeight, List<String> tooltipLines) {
        TooltipImageLayout layout = TooltipImageLayout.vanilla(tooltipX, tooltipY,
            CollectionLoops.maxInt(tooltipLines, font::getStringWidth).orElse(16), tooltipLines);
        if (layout != null) drawTooltipImage(minecraft, font, stack, layout);
    }

    private void drawTooltipImage(Minecraft minecraft, FontRenderer font, ItemStack stack, TooltipImageLayout layout) {
        // UIE also publishes PostText events. Our public text route already drew
        // this component at the position supplied by UIE's layout.
        if (UieTooltipCompat.isRendering()) {
            return;
        }
        if (stack.isEmpty() || !(stack.getItem() instanceof IStackTooltipDataProvider provider)) {
            return;
        }

        var data = provider.getTooltipImage(stack).orElse(null);
        if (data == null || data.getRowCount() == 0) {
            return;
        }

        drawTooltipComponent(minecraft, font, data, layout);
    }

    /**
     * Shared native drawing path for Forge tooltips and UIE's positioned visual block.
     */
    public void drawTooltipComponent(Minecraft minecraft, FontRenderer font, StorageCellTooltipComponent data,
                                     TooltipImageLayout layout) {
        drawTooltipComponent(minecraft, font, data, layout, true);
    }

    /**
     * A wrapped upgrade row only includes the label before its first upgrade.
     */
    public void drawTooltipComponent(Minecraft minecraft, FontRenderer font, StorageCellTooltipComponent data,
                                     TooltipImageLayout layout, boolean showUpgradesLabel) {
        TooltipGlState previousGlState = TooltipGlState.capture();
        var renderItem = minecraft.getRenderItem();
        float previousRenderItemZLevel = renderItem.zLevel;

        GlStateManager.pushMatrix();
        try {
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.translate(0.0F, 0.0F, TOOLTIP_IMAGE_Z_LEVEL);
            GlStateManager.enableBlend();
            GlStateManager.enableDepth();
            RenderHelper.enableGUIStandardItemLighting();
            renderItem.zLevel = 0.0F;

            if (!data.content().isEmpty() || data.hasMoreContent()) {
                renderContentRow(minecraft, font, layout, data);
            }
            if (!data.upgrades().isEmpty()) {
                int y = data.content().isEmpty() ? layout.y()
                    : layout.y() + layout.contentHeight(data.content().size(),
                    data.hasMoreContent() ? getEllipsisWidth(font) : 0);
                int rowWidth = (showUpgradesLabel ? font.getStringWidth(getUpgradesLabel()) + UPGRADES_LABEL_GAP : 0)
                    + data.upgrades().size() * SLOT_STEP;
                float scale = Math.min(1.0F, layout.width() / (float) Math.max(1, rowWidth));
                GlStateManager.pushMatrix();
                try {
                    GlStateManager.translate(layout.x(), y, 0);
                    // Only X/Y scale: the shared depth budget must stay independent of tooltip width.
                    GlStateManager.scale(scale, scale, 1);
                    renderUpgradesRow(renderItem, font, 0, 0, data, showUpgradesLabel);
                } finally {
                    GlStateManager.popMatrix();
                }
            }
        } finally {
            renderItem.zLevel = previousRenderItemZLevel;
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            previousGlState.restore();
            GlStateManager.popMatrix();
        }
    }

    private record TooltipGlState(boolean lighting, boolean light0, boolean light1, boolean colorMaterial,
                                  boolean depth, boolean blend) {
        static TooltipGlState capture() {
            return new TooltipGlState(
                GL11.glIsEnabled(GL11.GL_LIGHTING),
                GL11.glIsEnabled(GL11.GL_LIGHT0),
                GL11.glIsEnabled(GL11.GL_LIGHT1),
                GL11.glIsEnabled(GL11.GL_COLOR_MATERIAL),
                GL11.glIsEnabled(GL11.GL_DEPTH_TEST),
                GL11.glIsEnabled(GL11.GL_BLEND));
        }

        void restore() {
            setLighting(lighting);
            setLight(0, light0);
            setLight(1, light1);
            setColorMaterial(colorMaterial);
            setDepth(depth);
            setBlend(blend);
        }
    }
}
