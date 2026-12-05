package ae2.api.starmap;

import ae2.api.crafting.IPatternDetails;
import ae2.starmap.BuiltinStarmapEncoder;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.util.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

public final class StarmapEncoders {
    public static final ResourceLocation CRAFTING = new ResourceLocation("ae2", "crafting");
    public static final ResourceLocation PROCESSING = new ResourceLocation("ae2", "processing");
    private static final Object2ObjectLinkedOpenHashMap<ResourceLocation, StarmapEncoder> TYPES = new Object2ObjectLinkedOpenHashMap<>();
    private static List<StarmapEncoder> registeredTypes;

    static {
        register(new BuiltinStarmapEncoder(CRAFTING));
        register(new BuiltinStarmapEncoder(PROCESSING));
    }

    private StarmapEncoders() {
    }

    public static synchronized void register(StarmapEncoder encoder) {
        if (TYPES.putIfAbsent(Objects.requireNonNull(encoder.id()), encoder) != null) {
            throw new IllegalStateException("Duplicate starmap encoder " + encoder.id());
        }
        registeredTypes = null;
    }

    public static synchronized @Nullable StarmapEncoder get(ResourceLocation id) {
        return TYPES.get(id);
    }

    public static synchronized List<StarmapEncoder> all() {
        if (registeredTypes == null) {
            registeredTypes = ObjectLists.unmodifiable(new ObjectArrayList<>(TYPES.values()));
        }
        return registeredTypes;
    }

    public static @Nullable StarmapPatternForm open(IPatternDetails pattern) {
        var encoders = all();
        for (int i = 0, size = encoders.size(); i < size; i++) {
            var form = encoders.get(i).open(pattern);
            if (form != null) return form;
        }
        return null;
    }
}
