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

package ae2.crafting.display;

import ae2.integration.data.LiteCraftTreeNode;

import java.util.concurrent.CompletableFuture;

/**
 * A crafting plan that can materialize the crafting tree the confirmation GUI shows.
 */
public interface CraftingPlanDisplaySource {
    /**
     * A null session builds a detached tree without querying the network.
     * Requests the display tree of this plan. The tree is materialized on a background thread, so the caller has to
     * handle the result asynchronously.
     */
    CompletableFuture<LiteCraftTreeNode> requestDisplayTree(TreeMachineSession session);
}
