/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2014, AlgorithmX2, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.tile.powersink;

import ae2.api.config.AccessRestriction;
import ae2.api.config.Actionable;
import ae2.api.config.PowerMultiplier;
import ae2.api.config.PowerUnit;
import ae2.api.networking.energy.IAEPowerStorage;
import ae2.api.networking.events.GridPowerStorageChanged.ChangeType;
import ae2.api.networking.events.GridPowerStorageStateChanged.PowerEventType;
import ae2.integration.Integrations;
import ae2.integration.abstraction.IC2PowerSink;
import ae2.me.energy.StoredEnergyAmount;
import ae2.tile.AEBaseInvTile;
import ae2.util.SettingsFrom;
import com.google.common.collect.ImmutableSet;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.energy.CapabilityEnergy;
import net.minecraftforge.energy.IEnergyStorage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

public abstract class AEBasePoweredTile extends AEBaseInvTile
    implements IAEPowerStorage, IExternalPowerSink {

    protected static final Set<EnumFacing> ALL_SIDES = Collections.unmodifiableSet(EnumSet.allOf(EnumFacing.class));
    // the current power buffer.
    private final StoredEnergyAmount stored = new StoredEnergyAmount(0, 10000, this::handlePowerStateEvent);
    private final IEnergyStorage forgeEnergyAdapter;
    private final IC2PowerSink ic2Sink;
    private boolean internalPublicPowerStorage = false;
    private AccessRestriction internalPowerFlow = AccessRestriction.READ_WRITE;
    private Set<EnumFacing> internalPowerSides = ALL_SIDES;
    private boolean suppressPowerStateEvent;

    public AEBasePoweredTile() {
        this.forgeEnergyAdapter = new ForgeEnergyAdapter(this);
        this.ic2Sink = Integrations.ic2().createPowerSink(this, this);
        this.ic2Sink.setValidFaces(this.internalPowerSides);
    }

    protected final Set<EnumFacing> getPowerSides() {
        return this.internalPowerSides;
    }

    protected void setPowerSides(Set<EnumFacing> sides) {
        if (isSpatialEnergyLeased()) return;
        this.internalPowerSides = ImmutableSet.copyOf(sides);
        this.ic2Sink.setValidFaces(this.internalPowerSides);
    }

    @Override
    public void saveAdditional(NBTTagCompound data) {
        super.saveAdditional(data);
        data.setDouble("internalCurrentPower", this.getInternalCurrentPower());
    }

    @Override
    public void loadTag(NBTTagCompound data) {
        if (isSpatialEnergyLeased()) return;
        super.loadTag(data);
        this.setInternalCurrentPower(data.getDouble("internalCurrentPower"));
    }

    @Override
    public void importSettings(SettingsFrom mode, NBTTagCompound input, @Nullable EntityPlayer player) {
        if (!isSpatialEnergyLeased()) super.importSettings(mode, input, player);
    }

    @Override
    public final double getExternalPowerDemand(PowerUnit externalUnit, double maxPowerRequired) {
        if (isSpatialEnergyLeased()) return 0;
        return PowerUnit.AE.convertTo(externalUnit,
            Math.max(0.0, this.getFunnelPowerDemand(externalUnit.convertTo(PowerUnit.AE, maxPowerRequired))));
    }

    protected double getFunnelPowerDemand(double maxRequired) {
        return this.getInternalMaxPower() - this.getInternalCurrentPower();
    }

    @Override
    public final double injectExternalPower(PowerUnit input, double amt, Actionable mode) {
        if (isSpatialEnergyLeased()) return amt;
        return PowerUnit.AE.convertTo(input, this.funnelPowerIntoStorage(input.convertTo(PowerUnit.AE, amt), mode));
    }

    @Override
    public final boolean canReceiveExternalPower() {
        return !isSpatialEnergyLeased();
    }

    protected boolean isSpatialEnergyLeased() {
        return false;
    }

    protected double funnelPowerIntoStorage(double power, Actionable mode) {
        double previousPower = this.stored.getAmount();
        double overflow = this.injectAEPower(power, mode);
        if (mode == Actionable.MODULATE && Double.compare(previousPower, this.stored.getAmount()) != 0) {
            emitPowerStorageChanged(ChangeType.VALUES_CHANGED);
        }
        return overflow;
    }

    @Override
    public final double injectAEPower(double amt, Actionable mode) {
        if (isSpatialEnergyLeased()) return amt;
        return amt - stored.insert(amt, mode == Actionable.MODULATE);
    }

    @Override
    public double getReceivableAEPower(double maximum) {
        return isSpatialEnergyLeased() || maximum < StoredEnergyAmount.MIN_AMOUNT ? 0
            : Math.clamp(this.stored.remainingCapacity(), 0, maximum);
    }

    protected void emitPowerStateEvent(PowerEventType x) {
    }

    protected void emitPowerStorageChanged(ChangeType type) {
    }

    private void handlePowerStateEvent(PowerEventType type) {
        if (!this.suppressPowerStateEvent) {
            emitPowerStateEvent(type);
        }
    }

    @Override
    public void onReady() {
        super.onReady();
        this.ic2Sink.onLoad();
    }

    @Override
    protected void onChunkUnloaded() {
        super.onChunkUnloaded();
        this.ic2Sink.onChunkUnload();
    }

    @Override
    protected void setRemoved() {
        super.setRemoved();
        this.ic2Sink.invalidate();
    }

    @Override
    public final double getAEMaxPower() {
        return this.getInternalMaxPower();
    }

    @Override
    public final double getAECurrentPower() {
        return this.getInternalCurrentPower();
    }

    @Override
    public final boolean isAEPublicPowerStorage() {
        return this.isInternalPublicPowerStorage();
    }

    @Override
    public final AccessRestriction getPowerFlow() {
        return this.getInternalPowerFlow();
    }

    @Override
    public final double extractAEPower(double amt, Actionable mode, PowerMultiplier multiplier) {
        if (isSpatialEnergyLeased()) return 0;
        return multiplier.divide(this.extractAEPower(multiplier.multiply(amt), mode));
    }

    protected double extractAEPower(double amt, Actionable mode) {
        return this.stored.extract(amt, mode == Actionable.MODULATE);
    }

    public double getInternalCurrentPower() {
        return this.stored.getAmount();
    }

    public void setInternalCurrentPower(double internalCurrentPower) {
        if (isSpatialEnergyLeased()) return;
        double previousPower = this.stored.getAmount();
        boolean previouslySuppressed = this.suppressPowerStateEvent;
        this.suppressPowerStateEvent = true;
        try {
            this.stored.setStored(internalCurrentPower);
        } finally {
            this.suppressPowerStateEvent = previouslySuppressed;
        }
        if (Double.compare(previousPower, this.stored.getAmount()) != 0) {
            emitPowerStorageChanged(ChangeType.VALUES_CHANGED);
        }
    }

    /**
     * Install an already committed amount without dispatching callbacks in the middle of a host's publication.
     * The concrete transactional provider must publish its routing update afterwards.
     */
    protected final void installSpatialEnergyAmount(double amount) {
        boolean suppressed = this.suppressPowerStateEvent;
        this.suppressPowerStateEvent = true;
        try {
            this.stored.setStored(amount);
        } finally {
            this.suppressPowerStateEvent = suppressed;
        }
    }

    public double getInternalMaxPower() {
        return stored.getMaximum();
    }

    public void setInternalMaxPower(double internalMaxPower) {
        if (isSpatialEnergyLeased()) return;
        double previousMaximum = this.stored.getMaximum();
        double previousPower = this.stored.getAmount();
        boolean previouslySuppressed = this.suppressPowerStateEvent;
        this.suppressPowerStateEvent = true;
        try {
            this.stored.setMaximum(internalMaxPower);
        } finally {
            this.suppressPowerStateEvent = previouslySuppressed;
        }

        if (Double.compare(previousMaximum, this.stored.getMaximum()) != 0) {
            emitPowerStorageChanged(ChangeType.ROUTING_CHANGED);
        } else if (Double.compare(previousPower, this.stored.getAmount()) != 0) {
            emitPowerStorageChanged(ChangeType.VALUES_CHANGED);
        }
    }

    private boolean isInternalPublicPowerStorage() {
        return this.internalPublicPowerStorage;
    }

    public void setInternalPublicPowerStorage(boolean internalPublicPowerStorage) {
        if (isSpatialEnergyLeased() || this.internalPublicPowerStorage == internalPublicPowerStorage) {
            return;
        }
        this.internalPublicPowerStorage = internalPublicPowerStorage;
        emitPowerStorageChanged(ChangeType.ROUTING_CHANGED);
    }

    private AccessRestriction getInternalPowerFlow() {
        return this.internalPowerFlow;
    }

    public void setInternalPowerFlow(AccessRestriction internalPowerFlow) {
        if (isSpatialEnergyLeased() || this.internalPowerFlow == internalPowerFlow) {
            return;
        }
        this.internalPowerFlow = internalPowerFlow;
        emitPowerStorageChanged(ChangeType.ROUTING_CHANGED);
    }


    @Nullable
    public IEnergyStorage getEnergyStorage(@Nullable EnumFacing side) {
        if (side == null && getPowerSides().equals(ALL_SIDES)) {
            return this.forgeEnergyAdapter;
        } else if (side != null && getPowerSides().contains(side)) {
            return this.forgeEnergyAdapter;
        } else {
            return null;
        }
    }

    @Override
    public boolean hasCapability(@NotNull Capability<?> capability, @Nullable EnumFacing facing) {
        if (capability == CapabilityEnergy.ENERGY && this.getEnergyStorage(facing) != null) {
            return true;
        }
        return super.hasCapability(capability, facing);
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T getCapability(@NotNull Capability<T> capability, @Nullable EnumFacing facing) {
        if (capability == CapabilityEnergy.ENERGY) {
            return (T) this.getEnergyStorage(facing);
        }
        return super.getCapability(capability, facing);
    }
}
