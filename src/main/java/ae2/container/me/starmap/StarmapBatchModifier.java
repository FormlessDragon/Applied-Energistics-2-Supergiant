package ae2.container.me.starmap;

import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.stacks.AEItemKey;
import ae2.helpers.patternmodifier.PatternModifierLogic;
import ae2.starmap.StarmapGrid;
import ae2.tile.crafting.TilePatternStarmapDispatcher;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;

import java.util.List;
import java.util.function.UnaryOperator;

final class StarmapBatchModifier {
    private StarmapBatchModifier() {
    }

    static StarmapTransfers.Result apply(NBTTagCompound args, StarmapSessionRows rows, TilePatternStarmapDispatcher device,
                                         IGrid grid, StarmapGrid index, StarmapTransfers transfers, World world, InternalInventory marks) {
        String action = args.getString("operation");
        boolean clear = action.equals("clear"), clone = action.equals("clone");
        var transform = transformation(action, args, world, marks);
        if (!clear && !clone && transform == null) return StarmapTransfers.Result.failed("invalid");

        // Capture the original slots before any selected pattern can become another selected definition.
        var targets = new Object2ObjectLinkedOpenHashMap<Target, List<StarmapGrid.Source>>();
        int[] selected = args.getIntArray("rows");
        var batch = !clone && selected.length > 1 ? index.beginSourceBatch() : null;
        int skipped = 0;
        var seen = new IntOpenHashSet();
        for (int id : selected) {
            if (!seen.add(id)) continue;
            var row = rows.activeRow(id);
            if (row == null) {
                skipped++;
                continue;
            }
            var key = AEItemKey.fromTag(row.getCompoundTag("definition"));
            if (key == null) continue;
            boolean draft = row.getBoolean("draft");
            if (draft ? !device.drafts().contains(key) : index.find(key) == null) {
                skipped++;
                continue;
            }
            targets.computeIfAbsent(new Target(key, draft), ignored -> {
                if (draft || clone) return ObjectLists.emptyList();
                return batch == null ? index.sources(key) : batch.sources(key);
            });
        }
        var removed = new ObjectLinkedOpenHashSet<AEItemKey>();
        var added = new ObjectLinkedOpenHashSet<AEItemKey>();
        var pending = new Object2ObjectLinkedOpenHashMap<AEItemKey, Change>();
        int changed = 0;
        for (var it = Object2ObjectMaps.fastIterator(targets); it.hasNext(); ) {
            var entry = it.next();
            var target = entry.getKey();
            var key = target.definition;
            var sources = entry.getValue();
            StarmapTransfers.Result result;
            if (clone) {
                var details = PatternDetailsHelper.decodePattern(key, world);
                if (details == null) {
                    skipped++;
                    continue;
                }
                result = transfers.cloneToBackpack(grid, details);
            } else if (clear) {
                if (!PatternDetailsHelper.isEncodedPattern(key.toStack(1))) {
                    skipped++;
                    continue;
                }
                if (target.draft) {
                    removed.add(key);
                    changed++;
                    continue;
                }
                result = transfers.extract(grid, key, sources, true);
            } else {
                var replacement = transform.apply(key.toStack(1));
                var next = AEItemKey.of(replacement);
                if (next == null || key.equals(next)) {
                    skipped += copies(sources);
                    continue;
                }
                if (target.draft) {
                    removed.add(key);
                    added.add(next);
                    index.patternEdited(device, key, next);
                    changed++;
                    continue;
                }
                var details = PatternDetailsHelper.decodePattern(replacement, world);
                if (details == null) {
                    skipped += copies(sources);
                    continue;
                }
                pending.put(key, new Change(key, replacement, details, sources));
                continue;
            }
            changed += result.changed();
            skipped += result.changed() == 0 && result.skipped() == 0 ? copies(sources) : result.skipped();
        }
        // Providers reject duplicates. Move B to C before writing A to B in the same inventory.
        var chain = new ObjectArrayList<Change>();
        while (!pending.isEmpty()) {
            var change = pending.removeFirst();
            do {
                chain.add(change);
                change = pending.remove(change.details.getDefinition());
            } while (change != null);
            for (int i = chain.size() - 1; i >= 0; i--) {
                change = chain.get(i);
                var result = transfers.replace(grid, change.original, change.replacement, change.details, change.sources);
                if (result.changed() > 0 && result.skipped() == 0)
                    index.patternEdited(null, change.original, change.details.getDefinition());
                changed += result.changed();
                skipped += result.changed() == 0 && result.skipped() == 0 ? copies(change.sources) : result.skipped();
            }
            chain.clear();
        }
        device.replaceDrafts(removed, added);
        if ((clone || clear) && changed > 0) transfers.syncPlayer();
        return new StarmapTransfers.Result(changed, skipped, "", ObjectLists.emptyList());
    }

    private static int copies(List<StarmapGrid.Source> sources) {
        int count = 0;
        for (int i = 0; i < sources.size(); i++) count += sources.get(i).count();
        return Math.max(1, count);
    }

    private static UnaryOperator<ItemStack> transformation(String action, NBTTagCompound args, World world, InternalInventory marks) {
        return switch (action) {
            case "multiply", "divide" -> {
                long factor = args.getLong("factor");
                yield factor > 0
                    ? stack -> PatternModifierLogic.modifyAmounts(stack, world, factor, action.equals("divide")) : null;
            }
            case "replace" -> {
                boolean matchAmount = args.getBoolean("matchAmount");
                var from = marks.getStackInSlot(0);
                var to = marks.getStackInSlot(1);
                yield from.isEmpty() ? null : stack -> PatternModifierLogic.replace(stack, world, from, to, matchAmount);
            }
            case "substitute", "fluid" -> {
                var property = action.equals("fluid") ? PatternModifierLogic.CraftingProperty.FLUID_SUBSTITUTE
                    : PatternModifierLogic.CraftingProperty.SUBSTITUTE;
                yield stack -> PatternModifierLogic.setCraftingProperty(stack, world, property, args.getBoolean("enabled"));
            }
            default -> null;
        };
    }

    private record Target(AEItemKey definition, boolean draft) {
    }

    private record Change(AEItemKey original, ItemStack replacement, IPatternDetails details,
                          List<StarmapGrid.Source> sources) {
    }
}
