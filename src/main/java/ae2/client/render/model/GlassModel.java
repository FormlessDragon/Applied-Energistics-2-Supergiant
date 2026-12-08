/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2014, AlgorithmX2, All rights reserved.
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

package ae2.client.render.model;

import ae2.client.render.BasicUnbakedModel;
import com.google.common.collect.ImmutableSet;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.common.model.IModelState;
import org.jetbrains.annotations.NotNull;


import java.util.Collection;
import java.util.function.Function;

/**
 * Model class for the connected texture glass model.
 */
public class GlassModel implements BasicUnbakedModel {
    @Override
    public @NotNull Collection<ResourceLocation> getTextures() {
        return ImmutableSet.<ResourceLocation>builder()
                           .add(GlassBakedModel.TEXTURE_A, GlassBakedModel.TEXTURE_B, GlassBakedModel.TEXTURE_C,
                               GlassBakedModel.TEXTURE_D)
                           .add(GlassBakedModel.TEXTURES_FRAME)
                           .build();
    }

    @Override
    public @NotNull IBakedModel bake(@NotNull IModelState state, @NotNull VertexFormat format,
                                     @NotNull Function<ResourceLocation, TextureAtlasSprite> bakedTextureGetter) {
        return new GlassBakedModel(format, bakedTextureGetter);
    }
}
