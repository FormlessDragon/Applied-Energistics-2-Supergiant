package ae2.api.integrations.igtooltip;

import ae2.api.integrations.igtooltip.providers.ServerDataProvider;
import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;

public interface CommonRegistration {
    default void addBlockData(ResourceLocation id, Class<? extends Block> blockClass,
                              ServerDataProvider<BlockTooltipTarget> provider) {
        addBlockData(id, blockClass, provider, TooltipProvider.DEFAULT_PRIORITY);
    }

    /**
     * Includes blocks without tile entities. Lower priorities run first; equal priorities retain registration order.
     */
    default void addBlockData(ResourceLocation id, Class<? extends Block> blockClass,
                              ServerDataProvider<BlockTooltipTarget> provider, int priority) {
    }

    default <T extends Entity> void addEntityData(ResourceLocation id, Class<T> entityClass,
                                                  ServerDataProvider<? super T> provider) {
        addEntityData(id, entityClass, provider, TooltipProvider.DEFAULT_PRIORITY);
    }

    default <T extends Entity> void addEntityData(ResourceLocation id, Class<T> entityClass,
                                                  ServerDataProvider<? super T> provider, int priority) {
    }

    <T extends TileEntity> void addBlockEntityData(ResourceLocation id,
                                                   Class<T> blockEntityClass,
                                                   ServerDataProvider<? super T> provider);

}
