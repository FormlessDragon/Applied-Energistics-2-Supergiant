/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2021, TeamAppliedEnergistics, All rights reserved.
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

package ae2.client.gui.widgets;

import ae2.client.Point;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.ICompositeWidget;
import ae2.client.gui.Tooltip;
import ae2.client.gui.style.Blitter;
import ae2.core.AppEng;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.gui.GuiButton;
import org.jetbrains.annotations.Nullable;

import java.awt.Rectangle;
import java.util.List;
import java.util.function.Consumer;

public class VerticalButtonBar implements ICompositeWidget {
    private static final Blitter BACKGROUND = Blitter.texture(
        AppEng.makeId("textures/guis/sprites/vertical_buttons_bg.png"), 21, 26);
    private static final int BACKGROUND_WIDTH = 21;
    private static final int BACKGROUND_HEIGHT = 26;
    private static final int BACKGROUND_TOP_BORDER = 2;
    private static final int BACKGROUND_BOTTOM_BORDER = 4;
    private static final int VERTICAL_SPACING = 6;
    private static final int MARGIN = 2;

    private final ObjectArrayList<GuiButton> buttons = new ObjectArrayList<>();
    private final Rectangle bounds = new Rectangle();
    private Point screenOrigin = Point.ZERO;
    private Point position = Point.ZERO;

    public void add(GuiButton button) {
        buttons.add(button);
    }

    public int getMinimumHeight() {
        int height = 0;
        Object[] elements = this.buttons.elements();
        for (int i = 0, size = this.buttons.size(); i < size; i++) {
            var button = (GuiButton) elements[i];
            if (button.visible) {
                height += button.height + VERTICAL_SPACING;
            }
        }
        // Include the background padding and leave the screen one pixel taller.
        return height == 0 ? 0 : MARGIN + height + BACKGROUND_BOTTOM_BORDER;
    }

    @Override
    public void setPosition(Point position) {
        this.position = position;
    }

    @Override
    public void setSize(int width, int height) {
    }

    @Override
    public Rectangle getBounds() {
        return bounds;
    }

    @Override
    public void updateBeforeRender() {
        layoutButtons();
    }

    private void layoutButtons() {
        int currentY = position.y() + MARGIN;
        int maxWidth = 0;

        Object[] elements = this.buttons.elements();
        for (int i = 0, size = this.buttons.size(); i < size; i++) {
            var button = (GuiButton) elements[i];
            if (!button.visible) {
                continue;
            }

            button.x = screenOrigin.x() + position.x() - MARGIN - button.width;
            button.y = screenOrigin.y() + currentY;

            currentY += button.height + VERTICAL_SPACING;
            maxWidth = Math.max(button.width, maxWidth);
        }

        if (maxWidth == 0) {
            bounds.setBounds(0, 0, 0, 0);
        } else {
            int boundX = position.x() - maxWidth - 2 * MARGIN;
            int boundY = position.y();
            bounds.setBounds(boundX, boundY, maxWidth + 2 * MARGIN, currentY - boundY);
        }
    }

    @Override
    public void populateScreen(Consumer<GuiButton> addWidget, Rectangle bounds, AEBaseGui<?> screen) {
        this.screenOrigin = Point.fromTopLeft(bounds);
        // Dependent widgets can position themselves against the toolbar during screen initialization.
        layoutButtons();
        Object[] elements = this.buttons.elements();
        for (int i = 0, size = this.buttons.size(); i < size; i++) {
            var button = (GuiButton) elements[i];
            if (button instanceof TabButton tabButton) {
                tabButton.setFocused(false);
            } else if (button instanceof AECheckbox checkbox) {
                checkbox.setFocused(false);
            } else if (button instanceof IconButton iconButton) {
                iconButton.setFocused(false);
            }
            addWidget.accept(button);
        }
    }

    @Override
    public void drawBackgroundLayer(Rectangle bounds, Point mouse) {
        if (this.bounds.isEmpty()) return;

        int x = bounds.x + this.bounds.x - 2;
        int y = bounds.y + this.bounds.y - 1;
        int width = this.bounds.width + 1;
        int height = this.bounds.height + 4;
        int middleHeight = height - BACKGROUND_TOP_BORDER - BACKGROUND_BOTTOM_BORDER;
        var buffer = BACKGROUND.beginBatch();
        BACKGROUND.src(0, 0, BACKGROUND_WIDTH, BACKGROUND_TOP_BORDER)
                  .dest(x, y, width, BACKGROUND_TOP_BORDER)
                  .appendTo(buffer);
        BACKGROUND.src(0, BACKGROUND_TOP_BORDER, BACKGROUND_WIDTH,
                      BACKGROUND_HEIGHT - BACKGROUND_TOP_BORDER - BACKGROUND_BOTTOM_BORDER)
                  .dest(x, y + BACKGROUND_TOP_BORDER, width, middleHeight)
                  .appendTo(buffer);
        BACKGROUND.src(0, BACKGROUND_HEIGHT - BACKGROUND_BOTTOM_BORDER, BACKGROUND_WIDTH, BACKGROUND_BOTTOM_BORDER)
                  .dest(x, y + height - BACKGROUND_BOTTOM_BORDER, width, BACKGROUND_BOTTOM_BORDER)
                  .appendTo(buffer);
        Blitter.endBatch();
    }

    @Override
    public void addExclusionZones(List<Rectangle> exclusionZones, Rectangle screenBounds) {
        if (this.bounds.isEmpty()) return;

        exclusionZones.add(new Rectangle(
            screenBounds.x + this.bounds.x - 2,
            screenBounds.y + this.bounds.y - 1,
            this.bounds.width + 1,
            this.bounds.height + 4));
    }

    @Nullable
    @Override
    public Tooltip getTooltip(int mouseX, int mouseY) {
        int x = this.screenOrigin.x() + mouseX;
        int y = this.screenOrigin.y() + mouseY;
        Object[] elements = this.buttons.elements();
        for (int i = 0, size = this.buttons.size(); i < size; i++) {
            var button = (GuiButton) elements[i];
            if (y >= button.y && y < button.y + button.height
                && button instanceof ITooltip tooltip && tooltip.isTooltipAreaVisible()
                && tooltip.getTooltipArea().contains(x, y)) {
                return new Tooltip(tooltip.getTooltipMessage());
            }
        }
        return null;
    }
}
