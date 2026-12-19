package ae2.cellterminal.internal;

import ae2.api.cellterminal.CellTerminalScanner;
import ae2.api.cellterminal.CellTerminalSubnetConnection;
import ae2.api.cellterminal.CellTerminalSubnetTarget;
import ae2.api.cellterminal.CellTerminalTargetLocator;
import ae2.api.networking.IGrid;
import ae2.api.parts.IPart;
import ae2.api.parts.IPartHost;
import ae2.core.AppEng;
import ae2.helpers.InterfaceLogicHost;
import ae2.me.Grid;
import ae2.parts.misc.InterfacePart;
import ae2.parts.storagebus.StorageBusPart;
import ae2.tile.misc.TileInterface;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.text.ITextComponent;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class InterfaceSubnetScanner implements CellTerminalScanner.Subnet {
    private static final ResourceLocation ID = AppEng.makeId("cell_terminal/interface_subnet_scanner");

    @Override
    public ResourceLocation getId() {
        return ID;
    }

    @Override
    public @NotNull List<? extends CellTerminalSubnetTarget> scan(IGrid grid) {
        var subnetBuilders = new Reference2ObjectOpenHashMap<IGrid, SubnetBuilder>();
        scanOutboundConnections(grid, subnetBuilders);
        scanInboundConnections(grid, subnetBuilders);

        var result = new ObjectArrayList<CellTerminalSubnetTarget>(subnetBuilders.size());
        var iterator = Reference2ObjectMaps.fastIterator(subnetBuilders);
        while (iterator.hasNext()) {
            var builder = iterator.next().getValue();
            String subnetId = builder.requirePersistentSubnetId();
            result.add(NativeCellTerminalTargets.createSubnetTarget(
                NativeCellTerminalTargets.stableSubnetId(builder.anchorLocator),
                subnetId,
                builder.anchorLocator,
                builder.displayName,
                builder.connections));
        }
        return Collections.unmodifiableList(result);
    }

    private void scanOutboundConnections(IGrid mainGrid, Reference2ObjectMap<IGrid, SubnetBuilder> subnetBuilders) {
        var buses = mainGrid.getMachinesAssignableTo(StorageBusPart.class);
        for (int i = 0, size = buses.size(); i < size; i++) {
            var storageBus = buses.get(i);
            if (storageBus.getSide() == null) {
                continue;
            }

            InterfaceLogicHost interfaceHost = NativeCellTerminalTargets.findConnectedInterfaceHost(storageBus);
            if (interfaceHost == null) {
                continue;
            }

            Grid subnetGrid = NativeCellTerminalTargets.resolveInterfaceGrid(interfaceHost);
            if (subnetGrid == null || subnetGrid == mainGrid) {
                continue;
            }

            acceptBuilder(subnetBuilders, subnetGrid, interfaceHost)
                .addConnection(new CellTerminalSubnetConnection(
                    NativeCellTerminalTargets.createStorageBusTarget(storageBus), true));
        }
    }

    private void scanInboundConnections(IGrid mainGrid, Reference2ObjectMap<IGrid, SubnetBuilder> subnetBuilders) {
        var tiles = mainGrid.getMachinesAssignableTo(TileInterface.class);
        for (int i = 0, size = tiles.size(); i < size; i++) {
            var tile = tiles.get(i);
            for (var facing : EnumFacing.VALUES) {
                scanInboundConnection(mainGrid, subnetBuilders, tile, facing);
            }
        }
        var parts = mainGrid.getMachinesAssignableTo(InterfacePart.class);
        for (int i = 0, size = parts.size(); i < size; i++) {
            var part = parts.get(i);
            var facing = part.getSide();
            if (facing != null) {
                scanInboundConnection(mainGrid, subnetBuilders, part, facing);
            }
        }
    }

    private void scanInboundConnection(IGrid mainGrid, Reference2ObjectMap<IGrid, SubnetBuilder> subnetBuilders,
                                       InterfaceLogicHost host, EnumFacing facing) {
        var tile = host.getTileEntity();
        var level = tile.getWorld();
        if (level == null || !(level.getTileEntity(tile.getPos().offset(facing)) instanceof IPartHost partHost)) {
            return;
        }
        IPart neighborPart = partHost.getPart(facing.getOpposite());
        if (!(neighborPart instanceof StorageBusPart bus) || bus.getSide() == null
            || !(bus.getMainNode().getGrid() instanceof Grid subnetGrid) || subnetGrid == mainGrid) {
            return;
        }
        acceptBuilder(subnetBuilders, subnetGrid, host).addConnection(
            new CellTerminalSubnetConnection(NativeCellTerminalTargets.createStorageBusTarget(bus), false));
    }

    private SubnetBuilder acceptBuilder(Reference2ObjectMap<IGrid, SubnetBuilder> subnetBuilders, IGrid subnetGrid,
                                        InterfaceLogicHost interfaceHost) {
        CellTerminalTargetLocator anchorLocator = NativeCellTerminalTargets.createSubnetAnchorLocator(interfaceHost);
        ITextComponent displayName = NativeCellTerminalTargets.describeInterfaceHost(interfaceHost);
        var builder = subnetBuilders.get(subnetGrid);
        if (builder == null) {
            builder = new SubnetBuilder(anchorLocator, displayName, interfaceHost);
            subnetBuilders.put(subnetGrid, builder);
        } else {
            builder.acceptAnchor(anchorLocator, displayName, interfaceHost);
        }
        return builder;
    }

    private static final class SubnetBuilder {
        private static final Comparator<CellTerminalTargetLocator> ANCHOR_ORDER =
            Comparator.comparing((CellTerminalTargetLocator locator) -> locator.kindId().toString())
                      .thenComparingInt(CellTerminalTargetLocator::dimensionId)
                      .thenComparingInt(locator -> locator.pos().getX())
                      .thenComparingInt(locator -> locator.pos().getY())
                      .thenComparingInt(locator -> locator.pos().getZ())
                      .thenComparing(locator -> locator.side() == null ? "" : locator.side().getName());
        private final List<CellTerminalSubnetConnection> connections = new ObjectArrayList<>();
        private final List<InterfaceLogicHost> anchors = new ObjectArrayList<>();
        private CellTerminalTargetLocator anchorLocator;
        private ITextComponent displayName;
        private String persistentSubnetId;

        private SubnetBuilder(CellTerminalTargetLocator anchorLocator, ITextComponent displayName,
                              InterfaceLogicHost interfaceHost) {
            this.anchorLocator = Objects.requireNonNull(anchorLocator, "anchorLocator");
            this.displayName = Objects.requireNonNull(displayName, "displayName");
            acceptPersistentSubnetId(interfaceHost);
        }

        private void acceptAnchor(CellTerminalTargetLocator anchorLocator, ITextComponent displayName,
                                  InterfaceLogicHost interfaceHost) {
            Objects.requireNonNull(anchorLocator, "anchorLocator");
            Objects.requireNonNull(displayName, "displayName");
            acceptPersistentSubnetId(interfaceHost);
            if (ANCHOR_ORDER.compare(anchorLocator, this.anchorLocator) < 0) {
                this.anchorLocator = anchorLocator;
                this.displayName = displayName;
            }
        }

        private void addConnection(CellTerminalSubnetConnection connection) {
            this.connections.add(Objects.requireNonNull(connection, "connection"));
        }

        private void acceptPersistentSubnetId(InterfaceLogicHost interfaceHost) {
            this.anchors.add(Objects.requireNonNull(interfaceHost, "interfaceHost"));
            String subnetId = interfaceHost.getCellTerminalSubnetId();
            if (subnetId != null && !subnetId.isEmpty()
                && (this.persistentSubnetId == null || subnetId.compareTo(this.persistentSubnetId) < 0)) {
                this.persistentSubnetId = subnetId;
            }
        }

        private String requirePersistentSubnetId() {
            String subnetId = this.persistentSubnetId;
            if (subnetId == null || subnetId.isEmpty()) {
                subnetId = "subnet@" + UUID.randomUUID();
            }
            for (int i = 0, size = anchors.size(); i < size; i++) {
                var anchor = anchors.get(i);
                if (!subnetId.equals(anchor.getCellTerminalSubnetId())) {
                    anchor.setCellTerminalSubnetId(subnetId);
                }
            }
            return subnetId;
        }
    }
}
