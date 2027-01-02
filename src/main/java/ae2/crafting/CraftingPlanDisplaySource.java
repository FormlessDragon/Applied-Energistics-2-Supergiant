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

package ae2.crafting;

import ae2.api.stacks.AEKey;
import ae2.core.localization.PlayerMessages;
import ae2.integration.data.LiteCraftTreeNode;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.CompletableFuture;

/**
 * A crafting plan that can materialize the crafting tree the confirmation GUI shows.
 */
public interface CraftingPlanDisplaySource {
    /** Only the localized reason is sent to the client. Diagnostic dumps and exceptions stay on the server. */
    default @Nullable PlayerMessages missingReason(AEKey what) {
        return null;
    }

    /**
     * Request on the server thread so live supplier names and locations can be captured. The tree is then
     * materialized on a background thread and the caller must handle the result asynchronously.
     */
    CompletableFuture<LiteCraftTreeNode> requestDisplayTree();
}
