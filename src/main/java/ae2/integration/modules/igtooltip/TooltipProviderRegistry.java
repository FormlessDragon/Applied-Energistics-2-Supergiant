package ae2.integration.modules.igtooltip;

import ae2.api.integrations.igtooltip.BlockTooltipTarget;
import ae2.api.integrations.igtooltip.ClientRegistration;
import ae2.api.integrations.igtooltip.CommonRegistration;
import ae2.api.integrations.igtooltip.TooltipBuilder;
import ae2.api.integrations.igtooltip.TooltipContext;
import ae2.api.integrations.igtooltip.TooltipProvider;
import ae2.api.integrations.igtooltip.providers.BodyProvider;
import ae2.api.integrations.igtooltip.providers.ServerDataProvider;
import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Shared matching and stable ordering for the TOP and Waila adapters. Contains no optional mod classes.
 */
public final class TooltipProviderRegistry {
    private final List<DataEntry<BlockTooltipTarget>> blockData = new ArrayList<>();
    private final List<DataEntry<Entity>> entityData = new ArrayList<>();
    private final List<BodyEntry<BlockTooltipTarget>> blockBodies = new ArrayList<>();
    private final List<BodyEntry<Entity>> entityBodies = new ArrayList<>();
    private final Set<Class<?>> blockDataTypes = new LinkedHashSet<>();
    private final Set<Class<?>> entityDataTypes = new LinkedHashSet<>();

    public TooltipProviderRegistry(boolean loadData, boolean loadBody) {
        if (loadData) {
            TooltipProviders.loadCommon(commonRegistration());
        }
        if (loadBody) {
            TooltipProviders.loadClient(bodyRegistration());
        }
        sort();
    }

    // Also useful for adapters that supply their own registration lifecycle.
    TooltipProviderRegistry() {
    }

    CommonRegistration commonRegistration() {
        return new CommonRegistration() {
            @Override
            public <T extends TileEntity> void addBlockEntityData(ResourceLocation id, Class<T> type,
                                                                  ServerDataProvider<? super T> provider) {
                blockDataTypes.add(type);
                blockData.add(new DataEntry<>(TooltipProvider.DEFAULT_PRIORITY, (player, target, data) -> {
                    if (type.isInstance(target.blockEntity())) {
                        provider.provideServerData(player, type.cast(target.blockEntity()), data);
                    }
                }));
            }

            @Override
            public void addBlockData(ResourceLocation id, Class<? extends Block> type,
                                     ServerDataProvider<BlockTooltipTarget> provider, int priority) {
                blockDataTypes.add(type);
                blockData.add(new DataEntry<>(priority, (player, target, data) -> {
                    if (type.isInstance(target.state().getBlock())) {
                        provider.provideServerData(player, target, data);
                    }
                }));
            }

            @Override
            public <T extends Entity> void addEntityData(ResourceLocation id, Class<T> type,
                                                         ServerDataProvider<? super T> provider, int priority) {
                entityDataTypes.add(type);
                entityData.add(new DataEntry<>(priority, (player, target, data) -> {
                    if (type.isInstance(target)) {
                        provider.provideServerData(player, type.cast(target), data);
                    }
                }));
            }
        };
    }

    ClientRegistration bodyRegistration() {
        return new ClientRegistration() {
            @Override
            public <T extends TileEntity> void addBlockEntityBody(Class<T> type, Class<? extends Block> blockType,
                                                                  ResourceLocation id, BodyProvider<? super T> provider,
                                                                  int priority) {
                blockBodies.add(new BodyEntry<>(priority, (target, context, builder) -> {
                    if (type.isInstance(target.blockEntity()) && blockType.isInstance(target.state().getBlock())) {
                        provider.buildTooltip(type.cast(target.blockEntity()), context, builder);
                    }
                }));
            }

            @Override
            public void addBlockBody(Class<? extends Block> type, ResourceLocation id,
                                     BodyProvider<BlockTooltipTarget> provider, int priority) {
                blockBodies.add(new BodyEntry<>(priority, (target, context, builder) -> {
                    if (type.isInstance(target.state().getBlock())) {
                        provider.buildTooltip(target, context, builder);
                    }
                }));
            }

            @Override
            public <T extends Entity> void addEntityBody(Class<T> type, ResourceLocation id,
                                                         BodyProvider<? super T> provider, int priority) {
                entityBodies.add(new BodyEntry<>(priority, (target, context, builder) -> {
                    if (type.isInstance(target)) {
                        provider.buildTooltip(type.cast(target), context, builder);
                    }
                }));
            }
        };
    }

    void sort() {
        blockData.sort(Comparator.comparingInt(DataEntry::priority));
        entityData.sort(Comparator.comparingInt(DataEntry::priority));
        blockBodies.sort(Comparator.comparingInt(BodyEntry::priority));
        entityBodies.sort(Comparator.comparingInt(BodyEntry::priority));
    }

    public Set<Class<?>> blockDataTypes() {
        return Collections.unmodifiableSet(blockDataTypes);
    }

    public Set<Class<?>> entityDataTypes() {
        return Collections.unmodifiableSet(entityDataTypes);
    }

    public void collectBlockData(EntityPlayer player, BlockTooltipTarget target, NBTTagCompound data) {
        for (var entry : blockData) {
            entry.provider().provideServerData(player, target, data);
        }
    }

    public void collectEntityData(EntityPlayer player, Entity target, NBTTagCompound data) {
        for (var entry : entityData) {
            entry.provider().provideServerData(player, target, data);
        }
    }

    public void buildBlockBody(BlockTooltipTarget target, TooltipContext context, TooltipBuilder builder) {
        for (var entry : blockBodies) {
            entry.provider().buildTooltip(target, context, builder);
        }
    }

    public void buildEntityBody(Entity target, TooltipContext context, TooltipBuilder builder) {
        for (var entry : entityBodies) {
            entry.provider().buildTooltip(target, context, builder);
        }
    }

    private record DataEntry<T>(int priority, ServerDataProvider<T> provider) {
    }

    private record BodyEntry<T>(int priority, BodyProvider<T> provider) {
    }
}
