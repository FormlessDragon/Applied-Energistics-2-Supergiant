package ae2.integration.modules.igtooltip;

import ae2.api.integrations.igtooltip.BlockTooltipTarget;
import ae2.api.integrations.igtooltip.ClientRegistration;
import ae2.api.integrations.igtooltip.CommonRegistration;
import ae2.api.integrations.igtooltip.TooltipBuilder;
import ae2.api.integrations.igtooltip.TooltipContext;
import ae2.api.integrations.igtooltip.TooltipProvider;
import ae2.api.integrations.igtooltip.providers.BodyProvider;
import ae2.api.integrations.igtooltip.providers.ServerDataProvider;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;

import java.util.Collections;
import java.util.Comparator;
import java.util.Set;

/**
 * Shared matching and stable ordering for the TOP and Waila adapters. Contains no optional mod classes.
 */
public final class TooltipProviderRegistry {
    private final ObjectArrayList<DataEntry<BlockTooltipTarget>> blockData = new ObjectArrayList<>();
    private final ObjectArrayList<DataEntry<Entity>> entityData = new ObjectArrayList<>();
    private final ObjectArrayList<BodyEntry<BlockTooltipTarget>> blockBodies = new ObjectArrayList<>();
    private final ObjectArrayList<BodyEntry<Entity>> entityBodies = new ObjectArrayList<>();
    private final Set<Class<?>> blockDataTypes = new ReferenceLinkedOpenHashSet<>();
    private final Set<Class<?>> entityDataTypes = new ReferenceLinkedOpenHashSet<>();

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
        collect(blockData, player, target, data);
    }

    public void collectEntityData(EntityPlayer player, Entity target, NBTTagCompound data) {
        collect(entityData, player, target, data);
    }

    public void buildBlockBody(BlockTooltipTarget target, TooltipContext context, TooltipBuilder builder) {
        build(blockBodies, target, context, builder);
    }

    public void buildEntityBody(Entity target, TooltipContext context, TooltipBuilder builder) {
        build(entityBodies, target, context, builder);
    }

    @SuppressWarnings("unchecked")
    private static <T> void collect(ObjectArrayList<DataEntry<T>> entries, EntityPlayer player, T target,
                                     NBTTagCompound data) {
        Object[] elements = entries.elements();
        for (int i = 0, size = entries.size(); i < size; i++) {
            ((DataEntry<T>) elements[i]).provider().provideServerData(player, target, data);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> void build(ObjectArrayList<BodyEntry<T>> entries, T target, TooltipContext context,
                                  TooltipBuilder builder) {
        Object[] elements = entries.elements();
        for (int i = 0, size = entries.size(); i < size; i++) {
            ((BodyEntry<T>) elements[i]).provider().buildTooltip(target, context, builder);
        }
    }

    private record DataEntry<T>(int priority, ServerDataProvider<T> provider) {
    }

    private record BodyEntry<T>(int priority, BodyProvider<T> provider) {
    }
}
