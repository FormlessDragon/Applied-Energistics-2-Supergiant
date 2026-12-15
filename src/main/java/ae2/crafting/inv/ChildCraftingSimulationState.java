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

import ae2.api.config.Actionable;
import ae2.api.stacks.AEKey;

public class ChildCraftingSimulationState extends CraftingSimulationState {
    private final ICraftingInventory parent;

    public ChildCraftingSimulationState(ICraftingInventory parent) {
        this.parent = parent;
    }

    @Override
    protected long indexedParent(AEKey key) {
        return parent instanceof NetworkCraftingSimulationState snapshot
            ? snapshot.indexedBalance(key) : simulateExtractParent(key);
    }

    @Override
    protected long simulateExtractParent(AEKey what) {
        return parent.extract(what, Long.MAX_VALUE, Actionable.SIMULATE);
    }

    @Override
    protected Iterable<AEKey> findFuzzyParent(AEKey input) {
        return parent.findFuzzyTemplates(input);
    }
}
