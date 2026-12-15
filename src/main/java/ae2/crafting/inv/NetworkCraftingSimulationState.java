/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2021, TeamAppliedEnergistics, All rights reserved.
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

package ae2.crafting.inv;

import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyCounter;

import java.util.Collection;
import com.google.common.collect.Iterables;
import java.util.Set;

/** Captures exact balances and pins only requested variant groups until the network writes again. */
public class NetworkCraftingSimulationState extends CraftingSimulationState {
    public static final int SNAPSHOT_SUBSET_THRESHOLD = 512;
    private final KeyCounter exact = KeyCounter.saturating();
    private final KeyCounter.Snapshot groups;
    private AEKey protectedKey;
    private long protectedAmount;

    public NetworkCraftingSimulationState(KeyCounter inventory) {
        this(inventory.snapshot(null));
    }

    public NetworkCraftingSimulationState(KeyCounter.Snapshot snapshot) {
        groups = snapshot;
    }

    public NetworkCraftingSimulationState(KeyCounter inventory, Collection<AEKey> wantedKeys, Set<AEKey> fuzzyKeys) {
        groups = inventory.snapshot(fuzzyKeys);
        for (var key : wantedKeys) {
            long amount = inventory.get(key);
            if (amount > 0 && groups.get(key) == 0) exact.set(key, amount);
        }
    }

    public Object generation() { return groups.generation(); }

    public void protect(AEKey key, long amount) {
        protectedKey = key;
        protectedAmount = amount;
    }

    /** Unlike a positive balance count, index sizes require no variant traversal. */
    public int indexedKeys() {
        return exact.size() + groups.indexedKeys();
    }

    public int getSnapshotEntryCount() {
        return exact.size() + groups.size();
    }

    @Override
    protected long simulateExtractParent(AEKey what) {
        long stock = Math.max(exact.get(what), groups.get(what));
        return what.equals(protectedKey) ? Math.max(0, stock - protectedAmount) : stock;
    }

    @Override
    protected Iterable<AEKey> findFuzzyParent(AEKey input) {
        return Iterables.concat(groups.variants(input), Iterables.transform(
            exact.findFuzzy(input, ae2.api.config.FuzzyMode.IGNORE_ALL), java.util.Map.Entry::getKey));
    }
}
