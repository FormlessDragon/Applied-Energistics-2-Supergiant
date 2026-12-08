/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2015, AlgorithmX2, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.client.gui.me.common;

import ae2.api.client.AEKeyRendering;
import ae2.api.config.PinDisplayMode;
import ae2.api.stacks.AmountFormat;
import ae2.client.gui.GuiRenderLayers;
import ae2.client.gui.style.Blitter;
import ae2.client.gui.style.TerminalStyle;
import ae2.container.me.common.GridInventoryEntry;
import ae2.core.AEConfig;
import ae2.core.AELog;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import org.lwjgl.opengl.GL11;

import java.awt.Color;
import java.util.List;

public final class TerminalGridRenderer {
    private static final int RAINBOW_BORDER_PIXELS = 72;
    private static final int RAINBOW_BORDER_ALPHA = 220;

    private TerminalGridRenderer() {
    }

    public static void drawBackground(TerminalStyle style, Repo repo, List<RepoSlot> slots, PinDisplayMode mode,
                                      int rows, int width, int offsetX, int offsetY) {
        style.getHeader().dest(offsetX, offsetY).blit();
        int y = offsetY + style.getHeader().getSrcHeight();
        style.getFirstRow().dest(offsetX, y).blit();
        y += style.getFirstRow().getSrcHeight();
        for (int row = 0; row < Math.max(0, rows - 2); row++) {
            style.getRow().dest(offsetX, y).blit();
            y += style.getRow().getSrcHeight();
        }
        style.getLastRow().dest(offsetX, y).blit();
        y += style.getLastRow().getSrcHeight();
        var bottom = style.getBottom();
        int w = bottom.getSrcWidth(), h = bottom.getSrcHeight();
        if (w == width) {
            bottom.dest(offsetX, y).blit();
        } else {
            int u = bottom.getSrcX(), v = bottom.getSrcY();
            bottom.copy().src(u, v, 4, h).dest(offsetX, y).blit();
            bottom.copy().src(u + 4, v, w - 8, h).dest(offsetX + 4, y, width - 8, h).blit();
            bottom.copy().src(u + w - 4, v, 4, h).dest(offsetX + width - 4, y).blit();
        }

        int pinnedRowCount = repo.getPinnedRowCount();
        for (int row = 0; row < pinnedRowCount; row++) {
            Blitter.texture("guis/terminal.png")
                   .src(0, 204, 162, 18)
                   .dest(offsetX + 7, offsetY + style.getHeader().getSrcHeight() + row * 18)
                   .blit();
        }

        if (mode == PinDisplayMode.SORT_TOP) {
            drawUserPins(slots, style, offsetX, offsetY);
        }
    }

    private static void drawUserPins(List<RepoSlot> slots, TerminalStyle style, int offsetX, int offsetY) {
        for (RepoSlot slot : slots) {
            if (slot.isUserPinSlot()) {
                int column = slot.getRepoViewIndex() % style.getSlotsPerRow();
                Blitter.texture("guis/terminal.png")
                       .src(column * 18, 204, 18, 18)
                       .dest(offsetX + slot.xPos - 1, offsetY + slot.yPos - 1)
                       .blit();
            }
        }
    }

    public static void drawPinDecorations(Repo repo, List<RepoSlot> slots, PinBorder border) {
        for (RepoSlot slot : slots) {
            GridInventoryEntry entry = slot.getEntry();
            if (entry == null || entry.what() == null
                || repo.getPinReason(entry) != PinnedKeys.PinReason.CRAFTING) {
                continue;
            }

            boolean animated = PendingCraftingJobs.hasPendingJob(entry.what());
            border.draw(slot.xPos - 1, slot.yPos - 1, animated);
        }
    }

    public static void renderRainbowBorder(int x, int y, boolean animated) {
        float phase = animated ? (Minecraft.getSystemTime() % 2400L) / 2400.0F : 0.0F;

        GlStateManager.pushMatrix();
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
            GL11.GL_ONE, GL11.GL_ZERO);
        GlStateManager.translate(0.0F, 0.0F, GuiRenderLayers.REPOSITORY_ITEM);

        Tessellator tessellator = Tessellator.getInstance();
        BufferBuilder buffer = tessellator.getBuffer();
        buffer.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        for (int i = 0; i < RAINBOW_BORDER_PIXELS; i++) {
            int color = Color.HSBtoRGB((i / (float) RAINBOW_BORDER_PIXELS + phase) % 1.0F, 0.95F, 1.0F);
            int r = color >> 16 & 0xFF;
            int g = color >> 8 & 0xFF;
            int b = color & 0xFF;
            addRainbowBorderPixel(buffer, x, y, i, r, g, b);
        }
        tessellator.draw();

        GlStateManager.enableTexture2D();
        GlStateManager.enableDepth();
        GlStateManager.disableBlend();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.popMatrix();
    }

    private static void restoreGuiStateAfterRepoItem() {
        RenderHelper.disableStandardItemLighting();
        GlStateManager.colorMask(true, true, true, true);
        GlStateManager.enableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();
        GlStateManager.enableBlend();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
    }

    private static void addRainbowBorderPixel(BufferBuilder buffer, int x, int y, int index, int red, int green,
                                              int blue) {
        int side = index / 18;
        int offset = index % 18;
        int px;
        int py;
        switch (side) {
            case 0 -> {
                px = x + offset;
                py = y;
            }
            case 1 -> {
                px = x + 17;
                py = y + offset;
            }
            case 2 -> {
                px = x + 17 - offset;
                py = y + 17;
            }
            default -> {
                px = x;
                py = y + 17 - offset;
            }
        }
        addColoredQuad(buffer, px, py, px + 1, py + 1, red, green, blue);
    }

    private static void addColoredQuad(BufferBuilder buffer, int left, int top, int right, int bottom,
                                       int red, int green, int blue) {
        buffer.pos(left, bottom, 0).color(red, green, blue, RAINBOW_BORDER_ALPHA).endVertex();
        buffer.pos(right, bottom, 0).color(red, green, blue, RAINBOW_BORDER_ALPHA).endVertex();
        buffer.pos(right, top, 0).color(red, green, blue, RAINBOW_BORDER_ALPHA).endVertex();
        buffer.pos(left, top, 0).color(red, green, blue, RAINBOW_BORDER_ALPHA).endVertex();
    }

    public static boolean craftOnly(GridInventoryEntry entry, boolean craftableView) {
        return entry.craftable() && (craftableView || GuiScreen.isAltKeyDown() || entry.storedAmount() <= 0);
    }

    public static void drawSlot(Minecraft mc, RepoSlot slot, boolean craftableView) {
        GridInventoryEntry entry = slot.getEntry();
        if (entry == null || entry.what() == null) {
            return;
        }

        try {
            AEKeyRendering.drawInGui(mc, slot.xPos, slot.yPos, entry.what());
        } catch (Exception err) {
            AELog.warn("[AppEng] AE prevented crash while drawing slot: " + err);
        }
        restoreGuiStateAfterRepoItem();

        GlStateManager.pushMatrix();
        GlStateManager.translate(0.0F, 0.0F, GuiRenderLayers.REPOSITORY_AMOUNT);
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();

        boolean craftable = entry.craftable();
        boolean useLargeFonts = AEConfig.instance().isUseLargeFonts();
        if (craftOnly(entry, craftableView)) {
            StackSizeRenderer.renderSizeLabel(mc.fontRenderer, slot.xPos, slot.yPos, "+");
        } else {
            AmountFormat format = useLargeFonts ? AmountFormat.SLOT_LARGE_FONT : AmountFormat.SLOT;
            String amount = slot.formattedAmount(entry, format);
            StackSizeRenderer.renderSizeLabel(mc.fontRenderer, slot.xPos, slot.yPos, amount, useLargeFonts);
            if (craftable) {
                StackSizeRenderer.renderSizeLabel(mc.fontRenderer, slot.xPos - 11, slot.yPos - 11, "+", false);
            }
        }

        GlStateManager.enableDepth();
        GlStateManager.enableLighting();
        GlStateManager.popMatrix();
        restoreGuiStateAfterRepoItem();
    }

    @FunctionalInterface
    public interface PinBorder {
        void draw(int x, int y, boolean animated);
    }
}
