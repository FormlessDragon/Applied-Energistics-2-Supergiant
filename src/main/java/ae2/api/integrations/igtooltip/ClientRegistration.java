package ae2.api.integrations.igtooltip;

import ae2.api.integrations.igtooltip.providers.BodyProvider;
import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;

/**
 * Body registration. TOP can assemble bodies on dedicated servers despite this interface's legacy name.
 */
public interface ClientRegistration {
    default void addBlockBody(Class<? extends Block> blockClass, ResourceLocation id,
                              BodyProvider<BlockTooltipTarget> provider) {
        addBlockBody(blockClass, id, provider, TooltipProvider.DEFAULT_PRIORITY);
    }

    /**
     * Includes blocks without tile entities. Lower priorities run first; equal priorities retain registration order.
     */
    default void addBlockBody(Class<? extends Block> blockClass, ResourceLocation id,
                              BodyProvider<BlockTooltipTarget> provider, int priority) {
    }

    default <T extends Entity> void addEntityBody(Class<T> entityClass, ResourceLocation id,
                                                  BodyProvider<? super T> provider) {
        addEntityBody(entityClass, id, provider, TooltipProvider.DEFAULT_PRIORITY);
    }

    default <T extends Entity> void addEntityBody(Class<T> entityClass, ResourceLocation id,
                                                  BodyProvider<? super T> provider, int priority) {
    }

    default <T extends TileEntity> void addBlockEntityBody(Class<T> blockEntityClass,
                                                           Class<? extends Block> blockClass,
                                                           ResourceLocation id,
                                                           BodyProvider<? super T> provider) {
        addBlockEntityBody(blockEntityClass, blockClass, id, provider, TooltipProvider.DEFAULT_PRIORITY);
    }

    <T extends TileEntity> void addBlockEntityBody(Class<T> blockEntityClass,
                                                   Class<? extends Block> blockClass,
                                                   ResourceLocation id,
                                                   BodyProvider<? super T> provider,
                                                   int priority);
}
