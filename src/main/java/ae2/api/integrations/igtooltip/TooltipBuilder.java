/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2022 TeamAppliedEnergistics
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to
 * use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
 * the Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER
 * IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
 * CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package ae2.api.integrations.igtooltip;

import ae2.api.integrations.igtooltip.styles.EntityStyle;
import ae2.api.integrations.igtooltip.styles.IconStyle;
import ae2.api.integrations.igtooltip.styles.ItemStyle;
import ae2.api.integrations.igtooltip.styles.LayoutStyle;
import ae2.api.integrations.igtooltip.styles.ProgressStyle;
import ae2.api.integrations.igtooltip.styles.TextStyle;
import ae2.core.localization.LocalizationEnum;
import net.minecraft.entity.Entity;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.text.TextFormatting;

import java.util.Optional;

/**
 * Abstraction for building an in-game tooltip for supported integrations.
 */
public interface TooltipBuilder {
    /**
     * Returns an optional backend capability. Native contexts and all child builders are valid only during
     * the current body callback. The common API does not depend on any tooltip mod.
     */
    default <T> Optional<T> extension(Class<T> type) {
        return Optional.empty();
    }

    /**
     * Creates a child layout. Text-only backends flatten layouts in insertion order.
     */
    default TooltipBuilder horizontal(LayoutStyle style) {
        return this;
    }

    default TooltipBuilder horizontal() {
        return horizontal(new LayoutStyle());
    }

    default TooltipBuilder vertical(LayoutStyle style) {
        return this;
    }

    default TooltipBuilder vertical() {
        return vertical(new LayoutStyle());
    }

    default void text(String text, TextStyle style) {
        addLine(text);
    }

    default void text(String text) {
        text(text, new TextStyle());
    }

    /**
     * Adds an icon, omitted by text-only backends. Use itemLabel for a textual fallback.
     */
    default void item(ItemStack stack, ItemStyle style) {
    }

    default void item(ItemStack stack) {
        item(stack, new ItemStyle());
    }

    default void itemLabel(ItemStack stack, TextStyle style) {
        if (!stack.isEmpty()) {
            addLine(stack.getDisplayName());
        }
    }

    default void itemLabel(ItemStack stack) {
        itemLabel(stack, new TextStyle());
    }

    /**
     * Adds an entity image, omitted by text-only backends.
     */
    default void entity(String entityId, EntityStyle style) {
    }

    default void entity(String entityId) {
        entity(entityId, new EntityStyle());
    }

    default void entity(Entity entity, EntityStyle style) {
    }

    default void entity(Entity entity) {
        entity(entity, new EntityStyle());
    }

    /**
     * Source rectangle is in texture pixels; destination and texture sizes belong to the style.
     */
    default void icon(ResourceLocation texture, int u, int v, int width, int height, IconStyle style) {
    }

    default void icon(ResourceLocation texture, int u, int v, int width, int height) {
        icon(texture, u, v, width, height, new IconStyle());
    }

    /**
     * Values are passed to graphical backends without narrowing. Text backends show the same label.
     */
    default void progress(long current, long maximum, ProgressStyle style) {
        if (!Boolean.FALSE.equals(style.showText())) {
            addLine(style.formatText(current));
        }
    }

    default void progress(long current, long maximum) {
        progress(current, maximum, new ProgressStyle());
    }

    String localize(LocalizationEnum text);

    String localize(String translationKey);

    void addLine(String line);

    void addLine(LocalizationEnum line);

    void addLine(LocalizationEnum line, TextFormatting formatting);

    void addLabel(LocalizationEnum label, String value);

    void addLabel(LocalizationEnum label, String value, TextFormatting valueFormatting);
}
