package ae2.cellterminal.internal;

import ae2.api.cellterminal.CellTerminalBusTarget;
import ae2.api.cellterminal.CellTerminalScanner;
import ae2.api.networking.IGrid;
import ae2.core.AppEng;
import ae2.parts.storagebus.StorageBusPart;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.util.ResourceLocation;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.List;

public final class StorageBusScanner implements CellTerminalScanner.Bus {
    private static final ResourceLocation ID = AppEng.makeId("cell_terminal/storage_bus_scanner");

    @Override
    public ResourceLocation getId() {
        return ID;
    }

    @Override
    public @NotNull List<? extends CellTerminalBusTarget> scan(IGrid grid) {
        var result = new ObjectArrayList<CellTerminalBusTarget>();
        var buses = grid.getMachinesAssignableTo(StorageBusPart.class);
        for (int i = 0, size = buses.size(); i < size; i++) {
            var storageBus = buses.get(i);
            if (storageBus.getSide() != null) {
                result.add(NativeCellTerminalTargets.createStorageBusTarget(storageBus));
            }
        }
        return Collections.unmodifiableList(result);
    }
}
