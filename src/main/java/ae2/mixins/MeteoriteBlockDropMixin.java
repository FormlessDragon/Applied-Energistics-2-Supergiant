package ae2.mixins;

import ae2.worldgen.meteorite.MeteoriteCraterDrops;
import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(Block.class)
public abstract class MeteoriteBlockDropMixin {
    // After the gamerule, Forge captureDrops and snapshot checks. Leave all spawn callbacks intact.
    @ModifyArg(method = "spawnAsEntity", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/World;spawnEntity(Lnet/minecraft/entity/Entity;)Z"),
        index = 0, require = 1, allow = 1)
    private static Entity ae2$trackCraterDrop(Entity entity) {
        MeteoriteCraterDrops.recordBlockDrop(entity);
        return entity;
    }
}
