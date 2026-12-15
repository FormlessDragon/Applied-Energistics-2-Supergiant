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

package ae2.crafting.display;

import ae2.crafting.provider.TemporaryPseudoCraftingProvider;
import ae2.crafting.execution.CraftingSupplierLocator;
import java.util.IdentityHashMap;
import ae2.api.crafting.IPatternDetails;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.networking.IGrid;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.crafting.ICraftingService;
import ae2.crafting.execution.CraftingSupplierLocation;
import ae2.me.service.CraftingService;
import ae2.util.CollectionLoops;

import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.util.text.ITextComponent;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Provider locations associated with a pattern in the confirmation view. */
public final class CraftingMachines {
    private final ICraftingService craftingService;
    private final Map<ICraftingProvider, MachineInfo> cache = new IdentityHashMap<>();
    private final Map<ICraftingProvider, CraftingSupplierLocation> locations = new IdentityHashMap<>();
    private final Map<IPatternDetails, MachineInfo> patterns = new IdentityHashMap<>();

    public CraftingMachines(ICraftingService craftingService) {
        this.craftingService = craftingService;
    }

    public MachineInfo lookup(IPatternDetails pattern) {
        return patterns.computeIfAbsent(pattern, this::collect);
    }

    private static final Comparator<PatternContainerGroup> MACHINE_GROUP_COMPARATOR =
        Comparator.comparing(group -> group.name().getFormattedText().toLowerCase(Locale.ROOT));
    private MachineInfo collect(IPatternDetails details) {
        if (!(craftingService instanceof CraftingService service)) {
            return new MachineInfo(List.of(), Map.of());
        }

        var providers = service.getProvidersSnapshot(details);
        if (providers.isEmpty()) return new MachineInfo(List.of(), Map.of());
        var single = providers.size() == 1 ? providers.getFirst() : null;
        if (single != null && cache.containsKey(single)) return cache.get(single);
        Map<PatternContainerGroup, ObjectLinkedOpenHashSet<CraftingSupplierLocation>> locationsByGroup =
            new Object2ObjectLinkedOpenHashMap<>(1);
        var grid = service.getGrid();
        for (int i = 0, size = providers.size(); i < size; i++) {
            var provider = providers.get(i);
            PatternContainerGroup group = getMachineGroup(provider);
            if (group != null) {
                locationsByGroup.computeIfAbsent(group, ignored -> new ObjectLinkedOpenHashSet<>(1));
                CraftingSupplierLocation location = getMachineLocation(grid, provider);
                if (location != null) {
                    locationsByGroup.get(group).add(location);
                }
            }
        }
        var sourceGroups = new ObjectArrayList<>(locationsByGroup.keySet());
        sourceGroups.sort(MACHINE_GROUP_COMPARATOR);
        var groups = new ObjectArrayList<PatternContainerGroup>(sourceGroups.size());
        Map<PatternContainerGroup, List<CraftingSupplierLocation>> locations =
            new Object2ObjectLinkedOpenHashMap<>(sourceGroups.size());
        for (int i = 0, size = sourceGroups.size(); i < size; i++) {
            var sourceGroup = sourceGroups.get(i);
            var tooltip = CollectionLoops.map(sourceGroup.tooltip(), ITextComponent::createCopy);
            var group = new PatternContainerGroup(sourceGroup.icon(), sourceGroup.name().createCopy(), tooltip);
            groups.add(group);
            locations.put(group,
                Collections.unmodifiableList(new ObjectArrayList<>(locationsByGroup.get(sourceGroup))));
        }
        var info = new MachineInfo(Collections.unmodifiableList(groups), Collections.unmodifiableMap(locations));
        if (single != null) cache.put(single, info);
        return info;
    }

    @Nullable
    private static PatternContainerGroup getMachineGroup(ICraftingProvider provider) {
        if (provider instanceof TemporaryPseudoCraftingProvider) {
            return null;
        }
        var g = provider.getTerminalGroup();
        if (g != null) {
            return g;
        }
        return PatternContainerGroup.nothing();
    }

    @Nullable
    private CraftingSupplierLocation getMachineLocation(IGrid grid,
                                                               ICraftingProvider provider) {
        if (provider instanceof TemporaryPseudoCraftingProvider) {
            return null;
        }
        if (!locations.containsKey(provider)) locations.put(provider, CraftingSupplierLocator.resolveLocation(grid, provider));
        return locations.get(provider);
    }
    public record MachineInfo(List<PatternContainerGroup> groups,
                              Map<PatternContainerGroup, List<CraftingSupplierLocation>> locations) {
    }
}
