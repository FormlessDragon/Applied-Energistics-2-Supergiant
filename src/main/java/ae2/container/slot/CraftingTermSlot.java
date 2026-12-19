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

package ae2.container.slot;

import ae2.api.behaviors.ContainerItemStrategies;
import ae2.api.config.Actionable;
import ae2.api.config.FuzzyMode;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.energy.IEnergySource;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.MEStorage;
import ae2.api.storage.StorageHelper;
import ae2.container.ContainerConstants;
import ae2.container.crafting.LastCraftingRecipeTracker;
import ae2.container.interfaces.ICraftingGridContainer;
import ae2.container.me.items.ContainerCraftingTerm;
import ae2.helpers.InventoryAction;
import ae2.items.storage.ViewCellItem;
import ae2.util.Platform;
import ae2.util.inv.CarriedItemInventory;
import ae2.util.inv.PlayerInternalInventory;
import ae2.util.prioritylist.IPartitionList;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.CraftingManager;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.util.NonNullList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.common.ForgeHooks;
import net.minecraftforge.fml.common.FMLCommonHandler;
import org.jetbrains.annotations.NotNull;

import java.util.Arrays;
import java.util.List;

/**
 * This is the crafting result slot of the crafting terminal, which also handles performing the actual crafting when a
 * player clicks it.
 */
public class CraftingTermSlot extends AppEngCraftingSlot {
    private static final int GRID_SIZE = 9;

    private final InternalInventory craftInv;
    private final InternalInventory pattern;
    private final IActionSource actionSource;
    private final IEnergySource energySource;
    private final MEStorage storage;
    private final ICraftingGridContainer container;

    public CraftingTermSlot(EntityPlayer player, IActionSource actionSource, IEnergySource energySource,
                            MEStorage storage, InternalInventory craftingMatrix, InternalInventory craftInventory,
                            ICraftingGridContainer container, int x, int y) {
        super(player, craftingMatrix, x, y);
        this.actionSource = actionSource;
        this.energySource = energySource;
        this.storage = storage;
        this.pattern = craftingMatrix;
        this.craftInv = craftInventory;
        this.container = container;
    }

    private static InventoryCrafting createRecipeInput(ItemStack[] stacks) {
        InventoryCrafting recipeInput = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);
        // Some mod recipes drain or otherwise mutate their input stacks when computing remainders.
        for (int slot = 0; slot < GRID_SIZE; slot++) {
            recipeInput.setInventorySlotContents(slot, stacks[slot].copy());
        }
        return recipeInput;
    }

    private static int getMaxTimesForTarget(InternalInventory target, ItemStack crafted, int upperLimit) {
        int maxTimes = 0;
        for (int times = 1; times <= upperLimit; times++) {
            ItemStack stack = crafted.copy();
            stack.setCount(crafted.getCount() * times);
            if (!target.simulateAdd(stack).isEmpty()) {
                break;
            }
            maxTimes = times;
        }
        return maxTimes;
    }

    private static boolean isAllowedByFilter(IPartitionList filter, AEItemKey key) {
        return filter == null || filter.isListed(key);
    }

    private static boolean matchesPlannedInput(ItemStack actual, ItemStack expected) {
        return !actual.isEmpty() && ItemStack.areItemsEqual(actual, expected)
            && ItemStack.areItemStackTagsEqual(actual, expected);
    }

    @Override
    public boolean canTakeStack(@NotNull EntityPlayer player) {
        return false;
    }

    @Override
    public @NotNull ItemStack onTake(@NotNull EntityPlayer player, @NotNull ItemStack stack) {
        return stack;
    }

    public void doClick(InventoryAction action, EntityPlayer who) {
        if (this.getStack().isEmpty() || isRemote()) {
            return;
        }

        InternalInventory target;
        boolean batch;
        int maxTimesToCraft;
        if (action == InventoryAction.CRAFT_SHIFT) {
            target = new PlayerInternalInventory(who.inventory);
            batch = true;
            maxTimesToCraft = getMaxTimesForTarget(target, this.getStack(), getStackCraftLimit());
        } else if (action == InventoryAction.CRAFT_ALL) {
            target = new PlayerInternalInventory(who.inventory);
            batch = true;
            maxTimesToCraft = getMaxTimesForTarget(target, this.getStack(), getStackCraftLimit() * target.size());
        } else if (action == InventoryAction.CRAFT_STACK) {
            target = new CarriedItemInventory(getContainer());
            batch = true;
            maxTimesToCraft = getMaxTimesForTarget(target, this.getStack(), getStackCraftLimit());
        } else {
            target = new CarriedItemInventory(getContainer());
            batch = false;
            maxTimesToCraft = 1;
        }

        if (maxTimesToCraft <= 0) {
            return;
        }

        CraftPlan plan = batch
            ? planBatchCraft(who, maxTimesToCraft)
            : planSingleCraft(who);
        if (plan == null) {
            return;
        }

        ItemStack output = plan.crafted.copy();
        output.setCount(plan.crafted.getCount() * plan.times);
        if (!target.simulateAdd(output).isEmpty()) {
            return;
        }

        executePlan(who, target, plan, output);
    }

    private int getStackCraftLimit() {
        ItemStack output = this.getStack();
        if (output.isEmpty() || output.getCount() <= 0) {
            return 0;
        }
        return Math.max(1, output.getMaxStackSize() / output.getCount());
    }

    private CraftPlan planSingleCraft(EntityPlayer player) {
        return planCraft(player, 1, false);
    }

    private CraftPlan planBatchCraft(EntityPlayer player, int maxTimesToCraft) {
        return planCraft(player, maxTimesToCraft, true);
    }

    private CraftPlan planCraft(EntityPlayer player, int limit, boolean batch) {
        var inputs = new ItemStack[GRID_SIZE];
        for (int slot = 0; slot < GRID_SIZE; slot++) {
            inputs[slot] = this.pattern.getStackInSlot(slot).copy();
        }

        var matrix = createRecipeInput(inputs);
        var recipe = findRecipe(matrix, player.world);
        setRecipeUsed(recipe);
        if (recipe == null || !recipe.matches(matrix, player.world)) return null;

        var crafted = recipe.getCraftingResult(matrix).copy();
        if (crafted.isEmpty()) return null;

        var plan = new CraftPlan(player, recipe, crafted, inputs,
            ViewCellItem.createItemFilter(this.container.getViewCells()));
        // Inspect the first real return once. A recipe may drain its input or roll tool damage in this call.
        var firstReturns = getRemainders(plan, matrix);
        for (int slot = 0, size = Math.min(GRID_SIZE, firstReturns.size()); slot < size; slot++) {
            var remainder = firstReturns.get(slot);
            if (remainder.getItem() == Items.BUCKET && remainder.getCount() == 1) {
                var contained = ContainerItemStrategies.getContainedStack(inputs[slot]);
                if (contained != null && contained.what() instanceof AEFluidKey) {
                    plan.fluids[slot] = contained;
                }
            }
        }

        // The first round always uses the original grid or exact copies. Subsequent rounds can substitute.
        if (!selectInputs(plan, inputs.clone(), batch ? null : firstReturns, CandidateCheck.DEFER)) return null;
        commitRound(plan, firstReturns);
        while (plan.times < limit) {
            var next = plan.eventInputs.clone();
            if (!selectInputs(plan, next, null, CandidateCheck.DEFER)) break;
            var nextMatrix = createRecipeInput(next);
            // Two tools or linked ingredients may have to change in lockstep. Try the whole matrix first.
            if (!matchesOutput(plan, nextMatrix, CandidateCheck.CRAFT)) {
                rollbackRequests(plan, GRID_SIZE);
                next = plan.eventInputs.clone();
                if (!selectInputs(plan, next, null, CandidateCheck.CRAFT)) break;
                nextMatrix = createRecipeInput(next);
                if (!matchesOutput(plan, nextMatrix, CandidateCheck.CRAFT)) {
                    rollbackRequests(plan, GRID_SIZE);
                    break;
                }
            }
            commitRound(plan, getRemainders(plan, nextMatrix));
        }
        return plan;
    }

    private static NonNullList<ItemStack> getRemainders(CraftPlan plan, InventoryCrafting matrix) {
        ForgeHooks.setCraftingPlayer(plan.player);
        try {
            return plan.recipe.getRemainingItems(matrix);
        } finally {
            ForgeHooks.setCraftingPlayer(null);
        }
    }

    private static void commitRound(CraftPlan plan, NonNullList<ItemStack> remainders) {
        // Commit only complete rounds. A later shortage leaves the last usable tool and its NBT intact.
        int size = remainders.size();
        for (int slot = 0; slot < GRID_SIZE; slot++) {
            var use = plan.uses[slot];
            var previous = plan.returned[slot];
            if (use != null) {
                if (use.source() == CraftSource.GRID) plan.gridConsumes[slot]++;
                if (use.source() == CraftSource.RETURNED) previous.shrink(1);
            }
            if (!previous.isEmpty()) plan.extras.add(new SlotRemainder(slot, previous));
            plan.returned[slot] = slot < size && (use == null || use.source() != CraftSource.FLUID)
                ? remainders.get(slot).copy() : ItemStack.EMPTY;
        }
        plan.times++;
    }

    private boolean selectInputs(CraftPlan plan, ItemStack[] inputs, NonNullList<ItemStack> singleReturns,
                                 CandidateCheck check) {
        int returnSlots = singleReturns == null ? 0 : singleReturns.size();
        for (int slot = 0; slot < GRID_SIZE; slot++) {
            var template = plan.eventInputs[slot];
            if (template.isEmpty()) continue;
            boolean useGridFirst = singleReturns == null || template.isItemStackDamageable()
                || slot < returnSlots && !singleReturns.get(slot).isEmpty();
            var use = selectInput(plan, slot, template, inputs, useGridFirst, check);
            if (use == null) {
                rollbackRequests(plan, slot);
                return false;
            }
            plan.uses[slot] = use;
            inputs[slot] = use.input();
            if (use.key() != null) plan.networkRequests.addTo(use.key(), use.amount());
        }
        return true;
    }

    private SlotUse selectInput(CraftPlan plan, int slot, ItemStack template, ItemStack[] inputs,
                                boolean useGridFirst, CandidateCheck check) {
        var returned = plan.returned[slot];
        if (!returned.isEmpty() && canSubstitute(plan, inputs, slot, returned, check)) {
            return new SlotUse(CraftSource.RETURNED, returned, null, 0);
        }

        var fluid = plan.fluids[slot];
        if (fluid != null && canExtract(plan, fluid.what(), fluid.amount())) {
            return new SlotUse(CraftSource.FLUID, template, fluid.what(), fluid.amount());
        }

        int remaining = template.getCount() - plan.gridConsumes[slot];
        if (remaining == 0) return selectNetworkItem(plan, inputs, slot, check);
        if (!useGridFirst || fluid != null) {
            var exact = plan.key(slot);
            if (isAllowedByFilter(plan.filter, exact) && canExtract(plan, exact, 1)) {
                return new SlotUse(CraftSource.NETWORK, template, exact, 1);
            }
        }
        if (remaining != template.getCount()) {
            template = template.copy();
            template.setCount(remaining);
        }
        return new SlotUse(CraftSource.GRID, template, null, 0);
    }

    private SlotUse selectNetworkItem(CraftPlan plan, ItemStack[] inputs, int slot, CandidateCheck check) {
        var exact = plan.key(slot);
        if (isAllowedByFilter(plan.filter, exact) && canExtract(plan, exact, 1)
            && canSubstitute(plan, inputs, slot, exact.getReadOnlyStack(), check)) {
            return new SlotUse(CraftSource.NETWORK, exact.getReadOnlyStack(), exact, 1);
        }
        for (var key : plan.variants(slot)) {
            if (canExtract(plan, key, 1) && canSubstitute(plan, inputs, slot, key.getReadOnlyStack(), check)) {
                return new SlotUse(CraftSource.NETWORK, key.getReadOnlyStack(), key, 1);
            }
        }
        return null;
    }

    private static void rollbackRequests(CraftPlan plan, int end) {
        for (int i = 0; i < end; i++) {
            var use = plan.uses[i];
            if (use != null && use.key() != null) plan.networkRequests.addTo(use.key(), -use.amount());
        }
    }

    private static boolean canSubstitute(CraftPlan plan, ItemStack[] inputs, int slot,
                                         ItemStack candidate, CandidateCheck check) {
        if (check == CandidateCheck.DEFER) return true;
        var previous = inputs[slot];
        inputs[slot] = candidate;
        boolean matches = matchesOutput(plan, createRecipeInput(inputs), check);
        inputs[slot] = previous;
        return matches;
    }

    private static boolean matchesOutput(CraftPlan plan, InventoryCrafting matrix, CandidateCheck check) {
        if (!plan.recipe.matches(matrix, plan.player.world)) return false;
        var result = plan.recipe.getCraftingResult(matrix);
        // Only the next displayed recipe may change its output count or NBT. A batch is one actual stack.
        return check == CandidateCheck.REFILL ? !result.isEmpty() && result.getItem() == plan.crafted.getItem()
            && result.getMetadata() == plan.crafted.getMetadata()
            : ItemStack.areItemStacksEqual(result, plan.crafted);
    }

    private boolean canExtract(CraftPlan plan, AEKey key, long amount) {
        long total = amount + plan.networkRequests.getLong(key);
        return StorageHelper.poweredExtraction(this.energySource, this.storage, key, total, this.actionSource,
            Actionable.SIMULATE) >= total;
    }

    private boolean extractNetwork(CraftPlan plan, AEKey2LongMap escrow) {
        for (var it = Object2LongMaps.fastIterator(plan.networkRequests); it.hasNext(); ) {
            var entry = it.next();
            long amount = entry.getLongValue();
            if (amount <= 0) {
                continue;
            }
            long extracted = StorageHelper.poweredExtraction(this.energySource, this.storage, entry.getKey(), amount,
                this.actionSource, Actionable.MODULATE);
            if (extracted < 0 || extracted > amount) {
                refundEscrow(plan.player, escrow);
                return false;
            }
            if (extracted < amount) {
                if (extracted > 0) {
                    escrow.addTo(entry.getKey(), extracted);
                }
                refundEscrow(plan.player, escrow);
                return false;
            }
            escrow.addTo(entry.getKey(), extracted);
        }
        return true;
    }

    private void executePlan(EntityPlayer player, InternalInventory target, CraftPlan plan, ItemStack output) {
        var escrow = new AEKey2LongMap.OpenHashMap();
        if (!extractNetwork(plan, escrow)) return;

        for (int slot = 0; slot < plan.gridConsumes.length; slot++) {
            int amount = plan.gridConsumes[slot];
            if (amount <= 0) {
                continue;
            }
            ItemStack expected = plan.eventInputs[slot];
            ItemStack current = this.craftInv.getStackInSlot(slot);
            if (current.getCount() < amount || !matchesPlannedInput(current, expected)) {
                refundEscrow(player, escrow);
                return;
            }
        }

        ItemStack[] gridReceipts = null;
        for (int slot = 0; slot < plan.gridConsumes.length; slot++) {
            int amount = plan.gridConsumes[slot];
            if (amount <= 0) {
                continue;
            }
            ItemStack extracted = this.craftInv.extractItem(slot, amount, false);
            if (extracted.getCount() != amount || !matchesPlannedInput(extracted, plan.eventInputs[slot])) {
                if (!extracted.isEmpty()) {
                    restoreCraftingInput(player, slot, extracted);
                }
                if (gridReceipts != null) {
                    for (int prior = slot - 1; prior >= 0; prior--) {
                        if (gridReceipts[prior] != null) {
                            restoreCraftingInput(player, prior, gridReceipts[prior]);
                        }
                    }
                }
                refundEscrow(player, escrow);
                return;
            }
            if (gridReceipts == null) {
                gridReceipts = new ItemStack[plan.gridConsumes.length];
            }
            gridReceipts[slot] = extracted;
        }

        LastCraftingRecipeTracker.remember(player, ObjectArrayList.wrap(plan.eventInputs));

        onCrafted(player, output, plan.eventInputs);

        ItemStack extra = target.addItems(output);
        if (!extra.isEmpty()) {
            Platform.spawnDrops(player.world, player.getPosition(), List.of(extra));
        }

        applyRemainders(player, plan);
        applyRefills(plan);

        if (getContainer() != null) {
            getContainer().onCraftMatrixChanged(this.craftInv.toContainer());
        }
    }

    private void refundEscrow(EntityPlayer player, AEKey2LongMap escrow) {
        for (var it = Object2LongMaps.fastIterator(escrow); it.hasNext(); ) {
            var entry = it.next();
            long amount = entry.getLongValue();
            if (amount <= 0) {
                continue;
            }
            long inserted = StorageHelper.poweredInsert(this.energySource, this.storage, entry.getKey(), amount,
                this.actionSource);
            long remaining = amount - inserted;
            if (remaining > 0) {
                var drops = new ObjectArrayList<ItemStack>();
                entry.getKey().addDrops(remaining, drops, player.world, player.getPosition());
                if (!drops.isEmpty()) {
                    Platform.spawnDrops(player.world, player.getPosition(), drops);
                }
            }
        }
        escrow.clear();
    }

    private void restoreCraftingInput(EntityPlayer player, int slot, ItemStack extracted) {
        ItemStack remaining = this.craftInv.getSlotInv(slot).addItems(extracted);
        if (!remaining.isEmpty()) {
            Platform.spawnDrops(player.world, player.getPosition(), List.of(remaining));
        }
    }

    private void onCrafted(EntityPlayer player, ItemStack output, ItemStack[] eventInputs) {
        onCrafting(output, output.getCount());
        output.getItem().onCreated(output, player.world, player);
        FMLCommonHandler.instance().firePlayerCraftingEvent(player, output, createRecipeInput(eventInputs));
    }

    private void applyRemainders(EntityPlayer player, CraftPlan plan) {
        // The last return owns the slot. Older containers must not displace a tool still in use.
        for (int slot = 0; slot < GRID_SIZE; slot++) {
            var stack = plan.returned[slot];
            if (!stack.isEmpty()) insertRemainder(player, slot, stack);
        }
        Object[] extras = plan.extras.elements();
        for (int i = 0, size = plan.extras.size(); i < size; i++) {
            var extra = (SlotRemainder) extras[i];
            insertRemainder(player, extra.slot(), extra.stack());
        }
    }

    private void insertRemainder(EntityPlayer player, int slot, ItemStack remainder) {
        remainder = this.craftInv.getSlotInv(slot).addItems(remainder);
        if (remainder.isEmpty()) {
            return;
        }

        AEItemKey key = AEItemKey.of(remainder);
        if (key != null) {
            long inserted = StorageHelper.poweredInsert(this.energySource, this.storage, key, remainder.getCount(),
                this.actionSource);
            remainder.shrink((int) inserted);
        }

        if (!remainder.isEmpty()) {
            Platform.spawnDrops(player.world, new BlockPos((int) player.posX, (int) player.posY, (int) player.posZ),
                List.of(remainder));
        }
    }

    private void applyRefills(CraftPlan plan) {
        int emptySlots = 0;
        for (int slot = 0; slot < GRID_SIZE; slot++) {
            if (plan.gridConsumes[slot] > 0 && this.craftInv.getStackInSlot(slot).isEmpty()) emptySlots |= 1 << slot;
        }
        if (emptySlots == 0) return;

        // A refill is optional and independent of the paid batch. Reserve it against the inventory left after
        // crafting. The original ingredient stands in for slots for which there is no replacement in stock.
        var inputs = plan.eventInputs.clone();
        for (int slot = 0; slot < GRID_SIZE; slot++) {
            var current = this.craftInv.getStackInSlot(slot);
            if (!current.isEmpty()) inputs[slot] = current.copy();
        }
        int selected = selectRefills(plan, inputs, emptySlots, CandidateCheck.DEFER);
        if (selected == 0) return;
        if (!matchesOutput(plan, createRecipeInput(inputs), CandidateCheck.REFILL)) {
            for (int bits = selected; bits != 0; bits &= bits - 1) {
                int slot = Integer.numberOfTrailingZeros(bits);
                inputs[slot] = plan.eventInputs[slot];
            }
            selected = selectRefills(plan, inputs, emptySlots, CandidateCheck.REFILL);
            if (selected == 0) return;
        }

        var escrow = new AEKey2LongMap.OpenHashMap();
        if (!extractNetwork(plan, escrow)) return;
        // A storage callback may have filled one of our slots. Never overwrite it or install half a linked refill.
        for (int slot = 0; slot < GRID_SIZE; slot++) {
            var current = this.craftInv.getStackInSlot(slot);
            var expected = (emptySlots & 1 << slot) != 0 ? ItemStack.EMPTY : inputs[slot];
            if (!ItemStack.areItemStacksEqual(current, expected)) {
                refundEscrow(plan.player, escrow);
                return;
            }
        }
        for (int bits = selected; bits != 0; bits &= bits - 1) {
            int slot = Integer.numberOfTrailingZeros(bits);
            this.craftInv.setItemDirect(slot, inputs[slot].copy());
        }
    }

    private int selectRefills(CraftPlan plan, ItemStack[] inputs, int emptySlots, CandidateCheck check) {
        plan.networkRequests.clear();
        int selected = 0;
        for (int bits = emptySlots; bits != 0; bits &= bits - 1) {
            int slot = Integer.numberOfTrailingZeros(bits);
            var use = selectNetworkItem(plan, inputs, slot, check);
            if (use == null) continue;
            inputs[slot] = use.input();
            plan.networkRequests.addTo(use.key(), 1);
            selected |= 1 << slot;
        }
        return selected;
    }

    IRecipe findRecipe(InventoryCrafting recipeInput, World world) {
        if (this.container instanceof ContainerCraftingTerm craftingTermContainer) {
            IRecipe recipe = craftingTermContainer.getCurrentRecipe();
            if (recipe != null && recipe.matches(recipeInput, world)) {
                return recipe;
            }
        }

        return CraftingManager.findMatchingRecipe(recipeInput, world);
    }

    private enum CandidateCheck {
        DEFER, CRAFT, REFILL
    }

    private enum CraftSource {
        GRID, NETWORK, FLUID, RETURNED
    }

    private record SlotUse(CraftSource source, ItemStack input, AEKey key, long amount) {
    }

    private record SlotRemainder(int slot, ItemStack stack) {
    }

    private final class CraftPlan {
        final EntityPlayer player;
        final IRecipe recipe;
        final ItemStack crafted;
        final ItemStack[] eventInputs;
        final IPartitionList filter;
        final int[] gridConsumes = new int[GRID_SIZE];
        final AEKey2LongMap networkRequests = new AEKey2LongMap.OpenHashMap();
        final ItemStack[] returned = new ItemStack[GRID_SIZE];
        final ObjectArrayList<SlotRemainder> extras = new ObjectArrayList<>();
        final SlotUse[] uses = new SlotUse[GRID_SIZE];
        final GenericStack[] fluids = new GenericStack[GRID_SIZE];
        final AEItemKey[] keys = new AEItemKey[GRID_SIZE];
        final AEItemKey[][] alternatives = new AEItemKey[GRID_SIZE][];
        KeyCounter availableStacks;
        int times;

        CraftPlan(EntityPlayer player, IRecipe recipe, ItemStack crafted, ItemStack[] eventInputs,
                  IPartitionList filter) {
            this.player = player;
            this.recipe = recipe;
            this.crafted = crafted;
            this.eventInputs = eventInputs;
            this.filter = filter;
            Arrays.fill(this.returned, ItemStack.EMPTY);
        }

        AEItemKey key(int slot) {
            if (this.keys[slot] == null) this.keys[slot] = AEItemKey.of(this.eventInputs[slot]);
            return this.keys[slot];
        }

        AEItemKey[] variants(int slot) {
            var cached = this.alternatives[slot];
            if (cached != null) return cached;

            if (this.availableStacks == null) {
                var node = container.getGridNode();
                this.availableStacks = node == null ? storage.getAvailableStacks()
                    : node.grid().getStorageService().getCachedInventory();
            }

            var template = this.eventInputs[slot];
            var requested = key(slot);
            var candidates = new ObjectArrayList<AEItemKey>();
            var visited = new ReferenceOpenHashSet<Item>();
            visited.add(template.getItem());
            addVariants(requested, requested, candidates);
            // Shapeless, mirrored and offset recipes need not use the grid index in getIngredients().
            // The complete selected recipe, not the ingredient list, decides whether a variant is legal.
            var ingredients = this.recipe.getIngredients();
            for (int i = 0, size = ingredients.size(); i < size; i++) {
                var ingredient = ingredients.get(i);
                if (!ingredient.apply(template)) continue;
                for (var stack : ingredient.getMatchingStacks()) {
                    if (!stack.isEmpty() && visited.add(stack.getItem())) {
                        addVariants(AEItemKey.of(stack), requested, candidates);
                    }
                }
            }
            return this.alternatives[slot] = candidates.toArray(AEItemKey[]::new);
        }

        private void addVariants(AEItemKey group, AEItemKey requested, ObjectArrayList<AEItemKey> candidates) {
            this.availableStacks.forEachFuzzy(group, FuzzyMode.IGNORE_ALL, (key, amount) -> {
                if (amount > 0 && key instanceof AEItemKey item && !item.equals(requested)
                    && !item.matches(this.crafted) && isAllowedByFilter(this.filter, item)) {
                    candidates.add(item);
                }
            });
        }
    }
}
