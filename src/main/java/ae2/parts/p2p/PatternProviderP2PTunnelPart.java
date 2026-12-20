package ae2.parts.p2p;

import ae2.api.behaviors.GenericInternalInventory;
import ae2.api.config.Actionable;
import ae2.api.crafting.IPatternDetails;
import ae2.api.implementations.blockentities.ICraftingMachine;
import ae2.api.implementations.blockentities.IPatternProviderBatchTarget;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.networking.security.IActionSource;
import ae2.api.parts.IPart;
import ae2.api.parts.IPartHost;
import ae2.api.parts.IPartItem;
import ae2.api.parts.IPartModel;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKeyType;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.MEStorage;
import ae2.core.AppEng;
import ae2.core.localization.GuiText;
import ae2.helpers.patternprovider.PatternProviderLogic;
import ae2.helpers.patternprovider.PatternProviderLogicHost;
import ae2.helpers.patternprovider.PatternProviderReturnInventory;
import ae2.helpers.patternprovider.PatternProviderTarget;
import ae2.helpers.patternprovider.PatternProviderTargets;
import ae2.items.parts.PartModels;
import ae2.text.TextComponentItemStack;
import ae2.util.Platform;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.Style;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import net.minecraftforge.common.DimensionManager;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Set;

public class PatternProviderP2PTunnelPart extends P2PTunnelPart<PatternProviderP2PTunnelPart>
    implements ICraftingMachine, IPatternProviderBatchTarget {

    private static final String NEXT_OUTPUT_INDEX_TAG = "nextOutputIndex";
    private static final String LAST_INPUT_TAG = "lastInput";
    private static final String LAST_INPUT_DIM_TAG = "dim";
    private static final String LAST_INPUT_X_TAG = "x";
    private static final String LAST_INPUT_Y_TAG = "y";
    private static final String LAST_INPUT_Z_TAG = "z";
    private static final String LAST_INPUT_SIDE_TAG = "side";

    private static final P2PModels MODELS = new P2PModels(
        AppEng.makeId("part/p2p/p2p_tunnel_pattern_provider"),
        AppEng.makeId("part/p2p_tunnel_pattern_provider"));

    private final MEStorage inputStorageApi = new InputStorageApi();
    private final GenericInternalInventory returnInventoryApi = new ReturnInventoryApi();
    private int nextOutputIndex;
    @Nullable
    private TunnelIdentity identity;
    @Nullable
    private TunnelIdentity lastInput;

    public PatternProviderP2PTunnelPart(IPartItem<?> partItem) {
        super(partItem);
    }

    @PartModels
    public static List<IPartModel> getModels() {
        return MODELS.getModels();
    }

    static int normalizeOutputIndex(int index, int outputCount) {
        if (outputCount <= 0) {
            return 0;
        }
        return Math.floorMod(index, outputCount);
    }

    @Nullable
    private static TunnelIdentity readIdentity(NBTTagCompound tag) {
        if (tag.getKeySet().isEmpty() || !tag.hasKey(LAST_INPUT_SIDE_TAG)) {
            return null;
        }
        EnumFacing[] values = EnumFacing.VALUES;
        int sideOrdinal = tag.getInteger(LAST_INPUT_SIDE_TAG);
        if (sideOrdinal < 0 || sideOrdinal >= values.length) {
            return null;
        }
        return new TunnelIdentity(tag.getInteger(LAST_INPUT_DIM_TAG),
            new BlockPos(tag.getInteger(LAST_INPUT_X_TAG), tag.getInteger(LAST_INPUT_Y_TAG),
                tag.getInteger(LAST_INPUT_Z_TAG)),
            values[sideOrdinal]);
    }

    @Override
    public IPartModel getStaticModels() {
        return MODELS.getModel(this.isPowered(), this.isActive());
    }

    @Override
    public void readFromNBT(NBTTagCompound data) {
        super.readFromNBT(data);
        this.nextOutputIndex = data.getInteger(NEXT_OUTPUT_INDEX_TAG);
        this.lastInput = readIdentity(data.getCompoundTag(LAST_INPUT_TAG));
    }

    @Override
    public void writeToNBT(NBTTagCompound data) {
        super.writeToNBT(data);
        data.setInteger(NEXT_OUTPUT_INDEX_TAG, this.nextOutputIndex);
        if (this.lastInput != null) {
            data.setTag(LAST_INPUT_TAG, this.lastInput.writeToTag());
        } else {
            data.removeTag(LAST_INPUT_TAG);
        }
    }

    @Nullable
    public ICraftingMachine getCraftingMachineApi() {
        return !isOutput() ? this : null;
    }

    @Nullable
    public IPatternProviderBatchTarget getBatchTargetApi() {
        return !isOutput() ? this : null;
    }

    @Nullable
    public GenericInternalInventory getReturnInventoryApi() {
        return isOutput() ? this.returnInventoryApi : null;
    }

    @Nullable
    public MEStorage getInputStorageApi() {
        return !isOutput() ? this.inputStorageApi : null;
    }

    public List<PatternProviderP2PTunnelPart> getOutputsInAttemptOrder() {
        var outputs = getOutputs();
        int start = normalizeOutputIndex(nextOutputIndex, outputs.size());
        if (start != 0) Collections.rotate(outputs, -start);
        return outputs;
    }

    /** A pending delivery stays with the output that accepted the first part of this batch. */
    public record OutputRoute(short frequency, @Nullable TunnelIdentity output) {
        public static final OutputRoute UNRESOLVED = new OutputRoute((short) 0, null);

        public static OutputRoute of(PatternProviderP2PTunnelPart output) {
            return new OutputRoute(output.getFrequency(), TunnelIdentity.of(output));
        }

        public NBTTagCompound writeToTag() {
            var tag = output == null ? new NBTTagCompound() : output.writeToTag();
            tag.setShort("freq", frequency);
            return tag;
        }

        public static OutputRoute readFromTag(NBTTagCompound tag) {
            // An unreadable output must still be treated as remote, never as a local inventory.
            var identity = readIdentity(tag);
            return identity == null ? UNRESOLVED : new OutputRoute(tag.getShort("freq"), identity);
        }

        public boolean matchesFrequency(PatternProviderP2PTunnelPart input, PatternProviderP2PTunnelPart candidate) {
            return frequency != 0 && input.getFrequency() == frequency && candidate.getFrequency() == frequency;
        }
    }

    public void onRemotePushSucceeded(PatternProviderP2PTunnelPart outputTunnel) {
        var outputs = getOutputsInAttemptOrder();
        onRemotePushSucceeded(outputTunnel, outputs.indexOf(outputTunnel), outputs.size());
    }

    /** The attempt index is relative to the rotated snapshot returned by getOutputsInAttemptOrder(). */
    public void onRemotePushSucceeded(PatternProviderP2PTunnelPart outputTunnel, int attemptIndex, int outputCount) {
        if (attemptIndex >= 0) {
            int first = normalizeOutputIndex(nextOutputIndex, outputCount);
            nextOutputIndex = normalizeOutputIndex(first + attemptIndex + 1, outputCount);
            getHost().markForSave();
        }
        outputTunnel.rememberLastInput(this);
    }

    @Nullable
    public RemoteMachineTarget findRemoteMachineTarget() {
        if (!isOutput() || !isActive()) {
            return null;
        }

        TargetSide target = getTargetSide();
        if (target == null) {
            return null;
        }

        ICraftingMachine machine = ICraftingMachine.of(target.tileEntity(), target.side());
        if (machine == null || !machine.acceptsPlans()) {
            return null;
        }

        var batch = PatternProviderTargets.batchTarget(target.tileEntity(), machine, target.side());
        return new RemoteMachineTarget(machine, batch, target.side());
    }

    @Nullable
    public PatternProviderTarget findRemoteExternalTarget(IActionSource actionSource) {
        if (!isOutput() || !isActive()) {
            return null;
        }

        TargetSide target = getTargetSide();
        if (target == null) {
            return null;
        }
        if (target.tileEntity() instanceof IPartHost host
            && host.getPart(target.side()) instanceof PatternProviderP2PTunnelPart) return null;
        return PatternProviderTargets.get(target.tileEntity(), target.side(), actionSource);
    }

    @Override
    @Nullable
    public PatternContainerGroup getCraftingMachineInfo() {
        Set<PatternContainerGroup> groups = new ObjectLinkedOpenHashSet<>();
        var outputs = getOutputsInAttemptOrder();
        for (int i = 0, size = outputs.size(); i < size; i++) {
            var output = outputs.get(i);
            TargetSide target = output.getTargetSide();
            if (target == null) {
                continue;
            }
            PatternContainerGroup group = PatternContainerGroup.fromMachine(output.getLevel(), target.pos(),
                target.side());
            if (group != null) {
                groups.add(group);
            }
        }
        return switch (groups.size()) {
            case 0 -> null;
            case 1 -> groups.iterator().next();
            default -> getMergedCraftingMachineInfo(groups);
        };
    }

    private PatternContainerGroup getMergedCraftingMachineInfo(Set<PatternContainerGroup> groups) {
        ObjectList<ITextComponent> tooltip = new ObjectArrayList<>();
        tooltip.add(GuiText.AdjacentToDifferentMachines.text()
                                                       .setStyle(new Style().setBold(true).setColor(TextFormatting.WHITE)));
        for (PatternContainerGroup group : groups) {
            tooltip.add(group.name().createCopy());
            var lines = group.tooltip();
            for (int i = 0, size = lines.size(); i < size; ++i) {
                tooltip.add(new TextComponentString("  ").appendSibling(lines.get(i).createCopy()));
            }
        }

        AEItemKey icon = AEItemKey.of(this.getPartItem().asItem());
        ITextComponent name = icon == null
            ? TextComponentItemStack.of(this.getPartItem().asItemStack())
            : icon.getDisplayName();
        return new PatternContainerGroup(icon, name, ObjectLists.unmodifiable(tooltip));
    }

    @Override
    public boolean pushPattern(IPatternDetails patternDetails, KeyCounter[] inputs, int multiplier,
                               EnumFacing ejectionDirection) {
        PatternProviderLogic source = findAdjacentPatternProviderLogic();
        return source != null && source.pushPatternThroughP2P(this, patternDetails, inputs, multiplier);
    }

    @Override
    public int getMaxPatternPushMultiplier(IPatternDetails patternDetails, KeyCounter[] inputs, int maxMultiplier,
                                           EnumFacing ejectionDirection) {
        PatternProviderLogic source = findAdjacentPatternProviderLogic();
        return source == null ? 0 : source.getMaxPatternPushMultiplierThroughP2P(this, patternDetails, inputs,
            maxMultiplier);
    }

    @Override
    public boolean acceptsPlans() {
        return !isOutput() && isActive();
    }

    @Override
    public void onTunnelNetworkChange() {
        super.onTunnelNetworkChange();
        notifyAdjacent();
    }

    @Override
    public void onTunnelConfigChange() {
        notifyAdjacent();
    }

    private void rememberLastInput(PatternProviderP2PTunnelPart input) {
        this.lastInput = TunnelIdentity.of(input);
        getHost().markForSave();
        notifyAdjacent();
    }

    @Nullable
    private PatternProviderLogic findAdjacentPatternProviderLogic() {
        EnumFacing side = getSide();
        if (side == null || getTileEntity() == null || getLevel() == null) {
            return null;
        }

        var pos = getTileEntity().getPos().offset(side);
        if (!getLevel().isBlockLoaded(pos)) return null;
        TileEntity adjacent = getLevel().getTileEntity(pos);
        if (adjacent instanceof PatternProviderLogicHost host) {
            return host.getLogic();
        }
        if (adjacent instanceof IPartHost partHost) {
            IPart part = partHost.getPart(side.getOpposite());
            if (part instanceof PatternProviderLogicHost host) {
                return host.getLogic();
            }
        }
        return null;
    }

    @Nullable
    private PatternProviderReturnInventory findLastInputReturnInventory() {
        PatternProviderP2PTunnelPart input = resolveLastInput();
        return input == null ? null : input.findAdjacentReturnInventory();
    }

    @Nullable
    private PatternProviderReturnInventory findAdjacentReturnInventory() {
        PatternProviderLogic logic = findAdjacentPatternProviderLogic();
        return logic == null ? null : logic.getReturnInv();
    }

    @Nullable
    private PatternProviderP2PTunnelPart resolveLastInput() {
        if (this.lastInput == null) {
            return null;
        }

        var world = DimensionManager.getWorld(this.lastInput.dimension());
        if (world == null || !world.isBlockLoaded(this.lastInput.pos())) {
            return null;
        }

        TileEntity tile = world.getTileEntity(this.lastInput.pos());
        if (!(tile instanceof IPartHost partHost)) {
            return null;
        }

        IPart part = partHost.getPart(this.lastInput.side());
        return part instanceof PatternProviderP2PTunnelPart tunnel && !tunnel.isOutput() ? tunnel : null;
    }

    @Nullable
    private TargetSide getTargetSide() {
        EnumFacing side = getSide();
        if (side == null || getTileEntity() == null || getLevel() == null) {
            return null;
        }

        BlockPos targetPos = getTileEntity().getPos().offset(side);
        if (!getLevel().isBlockLoaded(targetPos)) return null;
        TileEntity target = getLevel().getTileEntity(targetPos);
        return target == null ? null : new TargetSide(targetPos, target, side.getOpposite());
    }

    private void notifyAdjacent() {
        if (getTileEntity() != null && getLevel() != null) {
            Platform.notifyBlocksOfNeighbors(getLevel(), getTileEntity().getPos());
            getHost().markForUpdate();
        }
    }

    public record RemoteMachineTarget(ICraftingMachine machine, @Nullable IPatternProviderBatchTarget batchTarget,
                                      EnumFacing ejectionDirection) {
    }

    private record TargetSide(BlockPos pos, TileEntity tileEntity, EnumFacing side) {
    }

    public record TunnelIdentity(int dimension, BlockPos pos, EnumFacing side) {
        public static TunnelIdentity of(PatternProviderP2PTunnelPart tunnel) {
            int dimension = tunnel.getLevel().provider.getDimension();
            var pos = tunnel.getTileEntity().getPos();
            var side = tunnel.getSide();
            var identity = tunnel.identity;
            if (identity == null || identity.dimension != dimension || identity.side != side || !identity.pos.equals(pos)) {
                tunnel.identity = identity = new TunnelIdentity(dimension, pos.toImmutable(), side);
            }
            return identity;
        }

        NBTTagCompound writeToTag() {
            NBTTagCompound tag = new NBTTagCompound();
            tag.setInteger(LAST_INPUT_DIM_TAG, this.dimension);
            tag.setInteger(LAST_INPUT_X_TAG, this.pos.getX());
            tag.setInteger(LAST_INPUT_Y_TAG, this.pos.getY());
            tag.setInteger(LAST_INPUT_Z_TAG, this.pos.getZ());
            tag.setInteger(LAST_INPUT_SIDE_TAG, this.side.ordinal());
            return tag;
        }
    }

    private class InputStorageApi implements MEStorage {
        @Override
        public long insert(AEKey what, long amount, Actionable mode, IActionSource source) {
            if (!acceptsPlans() || amount <= 0) {
                return 0;
            }

            var outputs = getOutputsInAttemptOrder();
            for (int i = 0, size = outputs.size(); i < size; i++) {
                var output = outputs.get(i);
                PatternProviderTarget target = output.findRemoteExternalTarget(source);
                if (target == null) {
                    continue;
                }

                long inserted = target.insert(what, amount, mode);
                if (inserted > 0) {
                    if (mode == Actionable.MODULATE) {
                        deductTransportCost(inserted, what.getType());
                        output.rememberLastInput(PatternProviderP2PTunnelPart.this);
                    }
                    return inserted;
                }
            }

            return 0;
        }

        @Override
        public ITextComponent getDescription() {
            return new TextComponentString(getDisplayName());
        }
    }

    private class ReturnInventoryApi implements GenericInternalInventory {
        @Nullable
        private PatternProviderReturnInventory delegate() {
            return findLastInputReturnInventory();
        }

        @Override
        public int size() {
            PatternProviderReturnInventory delegate = delegate();
            return delegate == null ? 0 : delegate.size();
        }

        @Override
        public @Nullable GenericStack getStack(int slot) {
            PatternProviderReturnInventory delegate = delegate();
            return delegate == null ? null : delegate.getStack(slot);
        }

        @Override
        public @Nullable AEKey getKey(int slot) {
            PatternProviderReturnInventory delegate = delegate();
            return delegate == null ? null : delegate.getKey(slot);
        }

        @Override
        public long getAmount(int slot) {
            PatternProviderReturnInventory delegate = delegate();
            return delegate == null ? 0 : delegate.getAmount(slot);
        }

        @Override
        public long getMaxAmount(AEKey key) {
            PatternProviderReturnInventory delegate = delegate();
            return delegate == null ? 0 : delegate.getMaxAmount(key);
        }

        @Override
        public long getCapacity(AEKeyType keyType) {
            PatternProviderReturnInventory delegate = delegate();
            return delegate == null ? 0 : delegate.getCapacity(keyType);
        }

        @Override
        public boolean canInsert() {
            PatternProviderReturnInventory delegate = delegate();
            return delegate != null && delegate.canInsert();
        }

        @Override
        public boolean canExtract() {
            return false;
        }

        @Override
        public void setStack(int slot, @Nullable GenericStack newStack) {
            PatternProviderReturnInventory delegate = delegate();
            if (delegate != null) {
                delegate.setStack(slot, newStack);
            }
        }

        @Override
        public boolean isSupportedType(AEKeyType type) {
            PatternProviderReturnInventory delegate = delegate();
            return delegate != null && delegate.isSupportedType(type);
        }

        @Override
        public boolean isAllowedIn(int slot, AEKey what) {
            PatternProviderReturnInventory delegate = delegate();
            return delegate != null && delegate.isAllowedIn(slot, what);
        }

        @Override
        public long insert(int slot, AEKey what, long amount, Actionable mode) {
            PatternProviderReturnInventory delegate = delegate();
            return delegate == null ? 0 : delegate.insert(slot, what, amount, mode);
        }

        @Override
        public long extract(int slot, AEKey what, long amount, Actionable mode) {
            return 0;
        }

        @Override
        public void beginBatch() {
            PatternProviderReturnInventory delegate = delegate();
            if (delegate != null) {
                delegate.beginBatch();
            }
        }

        @Override
        public void endBatch() {
            PatternProviderReturnInventory delegate = delegate();
            if (delegate != null) {
                delegate.endBatch();
            }
        }

        @Override
        public void endBatchSuppressed() {
            PatternProviderReturnInventory delegate = delegate();
            if (delegate != null) {
                delegate.endBatchSuppressed();
            }
        }

        @Override
        public void onChange() {
            PatternProviderReturnInventory delegate = delegate();
            if (delegate != null) {
                delegate.onChange();
            }
        }
    }
}
