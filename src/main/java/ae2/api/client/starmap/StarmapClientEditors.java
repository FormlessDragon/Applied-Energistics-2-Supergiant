package ae2.api.client.starmap;

import ae2.api.starmap.StarmapEncoder;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Client-side panel factories for starmap encoder types.
 */
@SideOnly(Side.CLIENT)
public final class StarmapClientEditors {
    private static final Object2ObjectOpenHashMap<ResourceLocation, Supplier<? extends StarmapEditorPanel>> FACTORIES =
        new Object2ObjectOpenHashMap<>();

    private StarmapClientEditors() {
    }

    /**
     * Register during client initialization, using the same ID as the common {@link StarmapEncoder#id()}.
     * The factory should create a fresh panel so unfinished input is local to each editor.
     */
    public static synchronized void register(ResourceLocation type, Supplier<? extends StarmapEditorPanel> factory) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(factory, "factory");
        if (FACTORIES.putIfAbsent(type, factory) != null) {
            throw new IllegalStateException("Duplicate starmap editor panel " + type);
        }
    }

    /**
     * Create the registered panel for a new editing session; returns null when the type uses the standard panel.
     */
    public static @Nullable StarmapEditorPanel create(ResourceLocation type) {
        Supplier<? extends StarmapEditorPanel> factory;
        synchronized (StarmapClientEditors.class) {
            factory = FACTORIES.get(type);
        }
        return factory == null ? null : Objects.requireNonNull(factory.get(), "Starmap editor factory returned null");
    }
}
