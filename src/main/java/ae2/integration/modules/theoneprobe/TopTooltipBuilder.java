/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2020, AlgorithmX2, All rights reserved.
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

package ae2.integration.modules.theoneprobe;

import ae2.api.integrations.igtooltip.TooltipBuilder;
import ae2.api.integrations.igtooltip.styles.EntityStyle;
import ae2.api.integrations.igtooltip.styles.IconStyle;
import ae2.api.integrations.igtooltip.styles.ItemStyle;
import ae2.api.integrations.igtooltip.styles.LayoutStyle;
import ae2.api.integrations.igtooltip.styles.ProgressStyle;
import ae2.api.integrations.igtooltip.styles.TextStyle;
import ae2.api.integrations.theoneprobe.TopBlockContext;
import ae2.api.integrations.theoneprobe.TopEntityContext;
import ae2.core.localization.LocalizationEnum;
import mcjty.theoneprobe.api.ElementAlignment;
import mcjty.theoneprobe.api.IEntityStyle;
import mcjty.theoneprobe.api.ILayoutStyle;
import mcjty.theoneprobe.api.IProbeInfo;
import mcjty.theoneprobe.api.NumberFormat;
import net.minecraft.entity.Entity;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.text.TextFormatting;

import java.util.Objects;
import java.util.Optional;

public class TopTooltipBuilder implements TooltipBuilder {
    private final IProbeInfo probeInfo;
    private final Object context;

    public TopTooltipBuilder(IProbeInfo probeInfo) {
        this(probeInfo, null);
    }

    public TopTooltipBuilder(TopBlockContext context) {
        this(context.info(), context);
    }

    public TopTooltipBuilder(TopEntityContext context) {
        this(context.info(), context);
    }

    private TopTooltipBuilder(IProbeInfo probeInfo, Object context) {
        this.probeInfo = Objects.requireNonNull(probeInfo);
        this.context = context;
    }

    @Override
    public <T> Optional<T> extension(Class<T> type) {
        return type.isInstance(context) ? Optional.of(type.cast(context)) : Optional.empty();
    }

    private TopTooltipBuilder child(IProbeInfo info) {
        if (context instanceof TopBlockContext block) {
            return new TopTooltipBuilder(new TopBlockContext(block.mode(), info, block.player(), block.world(),
                block.state(), block.hit()));
        }
        if (context instanceof TopEntityContext entity) {
            return new TopTooltipBuilder(new TopEntityContext(entity.mode(), info, entity.player(), entity.world(),
                entity.entity(), entity.hit()));
        }
        return new TopTooltipBuilder(info);
    }

    @Override
    public TooltipBuilder horizontal(LayoutStyle style) {
        return child(probeInfo.horizontal(layoutStyle(style)));
    }

    @Override
    public TooltipBuilder vertical(LayoutStyle style) {
        return child(probeInfo.vertical(layoutStyle(style)));
    }

    private ILayoutStyle layoutStyle(LayoutStyle style) {
        var nativeStyle = probeInfo.defaultLayoutStyle();
        if (style.hasBorderColor()) nativeStyle.borderColor(style.borderColor());
        if (style.spacing() != null) nativeStyle.spacing(style.spacing());
        if (style.alignment() != null) {
            nativeStyle.alignment(switch (style.alignment()) {
                case TOP_LEFT -> ElementAlignment.ALIGN_TOPLEFT;
                case CENTER -> ElementAlignment.ALIGN_CENTER;
                case BOTTOM_RIGHT -> ElementAlignment.ALIGN_BOTTOMRIGHT;
            });
        }
        return nativeStyle;
    }

    @Override
    public void text(String text, TextStyle style) {
        probeInfo.text(text, probeInfo.defaultTextStyle());
    }

    @Override
    public void item(ItemStack stack, ItemStyle style) {
        var nativeStyle = probeInfo.defaultItemStyle();
        if (style.width() != null) nativeStyle.width(style.width());
        if (style.height() != null) nativeStyle.height(style.height());
        probeInfo.item(stack, nativeStyle);
    }

    @Override
    public void itemLabel(ItemStack stack, TextStyle style) {
        probeInfo.itemLabel(stack, probeInfo.defaultTextStyle());
    }

    private IEntityStyle entityStyle(EntityStyle style) {
        var nativeStyle = probeInfo.defaultEntityStyle();
        if (style.width() != null) nativeStyle.width(style.width());
        if (style.height() != null) nativeStyle.height(style.height());
        if (style.scale() != null) nativeStyle.scale(style.scale());
        return nativeStyle;
    }

    @Override
    public void entity(String entityId, EntityStyle style) {
        probeInfo.entity(entityId, entityStyle(style));
    }

    @Override
    public void entity(Entity entity, EntityStyle style) {
        probeInfo.entity(entity, entityStyle(style));
    }

    @Override
    public void icon(ResourceLocation texture, int u, int v, int width, int height, IconStyle style) {
        var nativeStyle = probeInfo.defaultIconStyle();
        if (style.width() != null) nativeStyle.width(style.width());
        if (style.height() != null) nativeStyle.height(style.height());
        if (style.textureWidth() != null) nativeStyle.textureWidth(style.textureWidth());
        if (style.textureHeight() != null) nativeStyle.textureHeight(style.textureHeight());
        probeInfo.icon(texture, u, v, width, height, nativeStyle);
    }

    @Override
    public void progress(long current, long maximum, ProgressStyle style) {
        var nativeStyle = probeInfo.defaultProgressStyle();
        if (style.width() != null) nativeStyle.width(style.width());
        if (style.height() != null) nativeStyle.height(style.height());
        if (style.borderColor() != null) nativeStyle.borderColor(style.borderColor());
        if (style.backgroundColor() != null) nativeStyle.backgroundColor(style.backgroundColor());
        if (style.filledColor() != null) nativeStyle.filledColor(style.filledColor());
        if (style.alternateFilledColor() != null) nativeStyle.alternateFilledColor(style.alternateFilledColor());
        if (style.showText() != null) nativeStyle.showText(style.showText());
        if (style.prefix() != null) nativeStyle.prefix(style.prefix());
        if (style.suffix() != null) nativeStyle.suffix(style.suffix());
        if (style.lifeBar() != null) nativeStyle.lifeBar(style.lifeBar());
        if (style.armorBar() != null) nativeStyle.armorBar(style.armorBar());
        if (style.numberFormat() != null) {
            nativeStyle.numberFormat(NumberFormat.valueOf(style.numberFormat().name()));
        }
        probeInfo.progress(current, maximum, nativeStyle);
    }

    @Override
    public String localize(LocalizationEnum text) {
        return TopTooltipFormatter.localize(text);
    }

    @Override
    public String localize(String translationKey) {
        return TopTooltipFormatter.localize(translationKey);
    }

    @Override
    public void addLine(String line) {
        probeInfo.text(line);
    }

    @Override
    public void addLine(LocalizationEnum line) {
        addLine(TopTooltipFormatter.localize(line));
    }

    @Override
    public void addLine(LocalizationEnum line, TextFormatting formatting) {
        addLine(TopTooltipFormatter.style(TopTooltipFormatter.localize(line), formatting));
    }

    @Override
    public void addLabel(LocalizationEnum label, String value) {
        addLabel(label, value, TextFormatting.WHITE);
    }

    @Override
    public void addLabel(LocalizationEnum label, String value, TextFormatting valueFormatting) {
        addLine(TopTooltipFormatter.labeledValue(label, value, valueFormatting));
    }
}
