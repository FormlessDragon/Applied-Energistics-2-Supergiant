package ae2.client;

import ae2.items.tools.powered.PortableItemCellAutoPickup;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

public final class ClientTickHandler {
    private static final ObjectArrayList<Runnable> TASKS = new ObjectArrayList<>();

    private ClientTickHandler() {
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onClientTickEnd(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }

        int size = TASKS.size();
        if (size != 0) {
            Object[] elements = TASKS.elements();
            for (int i = 0; i < size; i++) ((Runnable) elements[i]).run();
            // Tasks queued by callbacks belong to the next tick.
            TASKS.removeElements(0, size);
        }
        PortableItemCellAutoPickup.clearTickCaches();
    }

    public static void addTask(Runnable task) {
        TASKS.add(task);
    }
}
