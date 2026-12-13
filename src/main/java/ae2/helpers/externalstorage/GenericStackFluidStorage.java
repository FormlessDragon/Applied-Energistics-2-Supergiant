package ae2.helpers.externalstorage;

import ae2.api.behaviors.GenericInternalInventory;
import ae2.api.config.Actionable;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEKeyType;
import com.google.common.primitives.Ints;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.FluidTankProperties;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fluids.capability.IFluidTankProperties;
import org.jetbrains.annotations.Nullable;

public class GenericStackFluidStorage implements IFluidHandler {
    private static final IFluidTankProperties[] EMPTY_TANKS = new IFluidTankProperties[0];

    private final GenericInternalInventory inv;

    public GenericStackFluidStorage(GenericInternalInventory inv) {
        this.inv = inv;
    }

    @Override
    public IFluidTankProperties[] getTankProperties() {
        if (!this.inv.isSupportedType(AEKeyType.fluids())) {
            return EMPTY_TANKS;
        }

        IFluidTankProperties[] properties = new IFluidTankProperties[this.inv.size()];
        int capacity = Ints.saturatedCast(this.inv.getCapacity(AEKeyType.fluids()));
        boolean canFill = this.inv.canInsert();
        boolean canExtract = this.inv.canExtract();
        for (int i = 0; i < properties.length; i++) {
            FluidStack stack = null;
            boolean canDrain = false;
            if (this.inv.getKey(i) instanceof AEFluidKey what) {
                stack = what.toStack(Ints.saturatedCast(this.inv.getAmount(i)));
                canDrain = canExtract;
            }
            properties[i] = new FluidTankProperties(stack, capacity, canFill, canDrain);
        }
        return properties;
    }

    @Override
    public int fill(FluidStack resource, boolean doFill) {
        var what = AEFluidKey.of(resource);
        if (what == null) {
            return 0;
        }

        int inserted = 0;
        var mode = Actionable.ofSimulate(!doFill);
        for (int i = 0, size = this.inv.size(); i < size && inserted < resource.amount; i++) {
            inserted += Ints.saturatedCast(this.inv.insert(i, what, resource.amount - inserted, mode));
        }
        return inserted;
    }

    @Override
    @Nullable
    public FluidStack drain(FluidStack resource, boolean doDrain) {
        var what = AEFluidKey.of(resource);
        if (what == null) {
            return null;
        }

        return extract(what, resource.amount, doDrain, 0, this.inv.size());
    }

    @Override
    @Nullable
    public FluidStack drain(int maxDrain, boolean doDrain) {
        for (int i = 0, size = this.inv.size(); i < size; i++) {
            if (this.inv.getKey(i) instanceof AEFluidKey what) {
                return extract(what, maxDrain, doDrain, i, size);
            }
        }
        return null;
    }

    @Nullable
    private FluidStack extract(AEFluidKey what, int amount, boolean doDrain, int firstSlot, int size) {
        int extracted = 0;
        var mode = Actionable.ofSimulate(!doDrain);
        for (int i = firstSlot; i < size && extracted < amount; i++) {
            extracted += Ints.saturatedCast(this.inv.extract(i, what, amount - extracted, mode));
        }

        return extracted > 0 ? what.toStack(extracted) : null;
    }
}
