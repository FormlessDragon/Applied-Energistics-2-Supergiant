package ae2.items.tools.powered;

import ae2.api.implementations.items.WirelessTerminalDefinition;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import net.minecraft.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;

public final class WirelessTerminalRegistry {
    private static final Map<String, WirelessTerminalDefinition> BY_ID = new Object2ObjectLinkedOpenHashMap<>();
    private static final Map<WirelessTerminalItem, WirelessTerminalDefinition> BY_ITEM = new Reference2ObjectLinkedOpenHashMap<>();
    private static List<WirelessTerminalDefinition> frozenDefinitions = List.of();
    private static List<WirelessTerminalItem> frozenItems = List.of();
    private static boolean frozen;

    private WirelessTerminalRegistry() {
    }

    public static synchronized void register(WirelessTerminalDefinition definition) {
        if (frozen) {
            throw new IllegalStateException("Cannot register wireless terminal after registration has finished");
        }
        WirelessTerminalDefinition existing = BY_ID.putIfAbsent(definition.id(), definition);
        if (existing != null) {
            throw new IllegalStateException("Duplicate wireless terminal id: " + definition.id());
        }
        BY_ITEM.put(definition.item(), definition);
        definition.item().setWirelessTerminalDefinition(definition);
    }

    public static synchronized void freeze() {
        frozenDefinitions = List.copyOf(BY_ID.values());
        frozenItems = CollectionLoops.mapImmutable(frozenDefinitions, WirelessTerminalDefinition::item);
        frozen = true;
    }

    public static synchronized Collection<WirelessTerminalDefinition> allDefinitions() {
        return frozen ? frozenDefinitions : List.copyOf(BY_ID.values());
    }

    public static synchronized Collection<WirelessTerminalItem> all() {
        return frozen ? frozenItems : CollectionLoops.mapImmutable(BY_ID.values(), WirelessTerminalDefinition::item);
    }

    public static synchronized int indexOf(WirelessTerminalDefinition definition) {
        Collection<WirelessTerminalDefinition> definitions = allDefinitions();
        int index = definitions instanceof List<?> list ? list.indexOf(definition) : -1;
        if (index < 0) {
            throw new IllegalArgumentException("Wireless terminal is not registered: " + definition.id());
        }
        return index;
    }

    @Nullable
    public static synchronized WirelessTerminalDefinition definitionAtIndex(int index) {
        Collection<WirelessTerminalDefinition> definitions = allDefinitions();
        if (index < 0 || index >= definitions.size()) {
            return null;
        }
        if (definitions instanceof List<WirelessTerminalDefinition> list) {
            return list.get(index);
        }
        return CollectionLoops.nthOrNull(definitions, index);
    }

    @Nullable
    @SuppressWarnings("unused")
    public static synchronized WirelessTerminalItem ofId(String id) {
        WirelessTerminalDefinition definition = BY_ID.get(id);
        return definition == null ? null : definition.item();
    }

    @Nullable
    public static synchronized WirelessTerminalDefinition definitionOfId(String id) {
        return BY_ID.get(id);
    }

    @Nullable
    public static synchronized WirelessTerminalDefinition ofItem(WirelessTerminalItem item) {
        return BY_ITEM.get(item);
    }

    @Nullable
    public static WirelessTerminalItem ofStack(ItemStack stack) {
        if (stack.isEmpty()) {
            return null;
        }
        var item = stack.getItem();
        if (item instanceof WirelessUniversalTerminalItem universalTerminal) {
            return universalTerminal.getCurrentTerminal(stack);
        }
        if (item instanceof WirelessTerminalItem terminal) {
            return ofItem(terminal) == null ? null : terminal;
        }
        return null;
    }
}
