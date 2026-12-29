/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2015, AlgorithmX2, All rights reserved.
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

package ae2.client.gui.me.common;

import ae2.api.config.SortDir;
import ae2.api.config.SortOrder;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.integration.Integrations;
import ae2.integration.abstraction.HeiAdapter;
import ae2.integration.modules.bogosorter.InventoryBogoSortModule;
import ae2.integration.modules.inventorytweaks.InventoryTweaksModule;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;

import java.util.Comparator;
import java.util.function.Function;

final class KeySorters {

    private final Comparator<AEKey> byName;
    private final Comparator<AEKey> byMod;

    KeySorters(Function<AEKey, String> formattedName) {
        byName = Comparator.comparing(formattedName, String::compareToIgnoreCase);
        byMod = Comparator.comparing(AEKey::getModId, String::compareToIgnoreCase).thenComparing(byName);
    }

    Comparator<AEKey> getComparator(SortOrder order, SortDir dir) {
        return switch (order) {
            case NAME -> dir == SortDir.ASCENDING ? byName : byName.reversed();
            case MOD -> dir == SortDir.ASCENDING ? byMod : byMod.reversed();
            case INVTWEAKS -> ExternalSortFallback.comparator(
                (left, right) -> compareInvTweaks(left, right, dir), typeGroupedFallback(dir));
            case HEI -> {
                HeiAdapter hei = Integrations.hei();
                var componentWeights = new Object2IntOpenHashMap<AEKey>();
                componentWeights.defaultReturnValue(-1);
                yield ExternalSortFallback.comparator(
                    (left, right) -> compareHei(left, right, hei, componentWeights, dir),
                    typeGroupedFallback(dir));
            }
            case AMOUNT -> throw new UnsupportedOperationException();
        };
    }

    Comparator<AEKey> typeGroupedFallback(SortDir dir) {
        return (left, right) -> {
            int typeCompare = compareTypeGroup(left, right);
            if (typeCompare != 0) {
                return typeCompare;
            }
            int fallback = compareByFallback(left, right);
            return dir == SortDir.DESCENDING ? -fallback : fallback;
        };
    }

    private static int compareTypeGroup(AEKey left, AEKey right) {
        boolean leftItem = left instanceof AEItemKey;
        boolean rightItem = right instanceof AEItemKey;
        if (leftItem != rightItem) {
            return leftItem ? 1 : -1;
        }
        if (!leftItem) {
            return left.getType().getId().compareTo(right.getType().getId());
        }
        return 0;
    }

    private int compareInvTweaks(AEKey left, AEKey right, SortDir dir) {
        int typeCompare = compareTypeGroup(left, right);
        if (typeCompare != 0) {
            return typeCompare;
        }

        int compared;
        if (left instanceof AEItemKey leftItem && right instanceof AEItemKey rightItem) {
            var bogoComparator = InventoryBogoSortModule.getComparator();
            if (bogoComparator != null) {
                compared = bogoComparator.compare(leftItem.getRenderStack(), rightItem.getRenderStack());
            } else if (InventoryTweaksModule.isLoaded()) {
                compared = InventoryTweaksModule.compareItems(leftItem.getRenderStack(), rightItem.getRenderStack());
            } else {
                compared = compareByFallback(left, right);
            }
        } else {
            compared = compareByFallback(left, right);
        }
        return dir == SortDir.DESCENDING ? -compared : compared;
    }

    private int compareHei(AEKey left, AEKey right, HeiAdapter hei, Object2IntMap<AEKey> componentWeights,
                           SortDir dir) {
        int leftRank = hei.getIngredientSortRank(left);
        int rightRank = hei.getIngredientSortRank(right);

        if (leftRank != -1 && rightRank != -1) {
            int rankCompare = Integer.compare(leftRank, rightRank);
            if (dir == SortDir.DESCENDING) {
                rankCompare = -rankCompare;
            }
            if (rankCompare != 0) {
                return rankCompare;
            }

            if (left.getPrimaryKey() == right.getPrimaryKey()) {
                int componentCompare = Integer.compare(
                    getComponentWeight(left, componentWeights),
                    getComponentWeight(right, componentWeights));
                if (componentCompare != 0) {
                    return componentCompare;
                }
            }
            return compareByFallback(left, right);
        }

        if (leftRank != -1) {
            return dir == SortDir.ASCENDING ? -1 : 1;
        }
        if (rightRank != -1) {
            return dir == SortDir.ASCENDING ? 1 : -1;
        }

        int typeCompare = compareTypeGroup(left, right);
        if (typeCompare != 0) {
            return typeCompare;
        }
        int fallback = compareByFallback(left, right);
        return dir == SortDir.DESCENDING ? -fallback : fallback;
    }

    private static int getComponentWeight(AEKey key, Object2IntMap<AEKey> componentWeights) {
        if (componentWeights.containsKey(key)) {
            return componentWeights.getInt(key);
        }

        int weight = 0;
        if (key.hasTagCompound()) {
            weight = key.getTagCompoundSize();
        }
        componentWeights.put(key, weight);
        return weight;
    }

    private int compareByFallback(AEKey left, AEKey right) {
        int nameCompare = byName.compare(left, right);
        if (nameCompare != 0) {
            return nameCompare;
        }
        return left.getModId().compareToIgnoreCase(right.getModId());
    }

}
