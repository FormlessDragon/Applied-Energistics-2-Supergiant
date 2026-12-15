/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2026, TeamAppliedEnergistics, All rights reserved.
 */

package ae2.integration.modules.hei;

import ae2.api.implementations.items.WirelessTerminalApi;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.client.NetworkAmount;
import ae2.container.me.common.ContainerMEStorage;
import ae2.container.me.common.GridInventoryEntry;
import ae2.container.me.common.IClientRepo;
import ae2.core.network.InitNetwork;
import ae2.core.network.serverbound.RecipeTransferPacket;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.integration.modules.itemlists.transfer.RecipeTransferSources;
import ae2.mixins.hei.AccessorRecipeLayout;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import mezz.jei.api.gui.IGuiIngredient;
import mezz.jei.api.gui.IGuiIngredientGroup;
import mezz.jei.api.gui.IRecipeLayout;
import mezz.jei.api.ingredients.VanillaTypes;
import mezz.jei.api.recipe.IRecipeWrapper;
import mezz.jei.api.recipe.VanillaRecipeCategoryUid;
import mezz.jei.api.recipe.transfer.IRecipeTransferError;
import mezz.jei.api.recipe.transfer.IRecipeTransferHandlerHelper;
import mezz.jei.api.recipe.transfer.IRecipeTransferInfo;
import mezz.jei.api.recipe.wrapper.ICraftingRecipeWrapper;
import mezz.jei.gui.recipes.RecipeLayout;
import mezz.jei.gui.recipes.RecipeTransferButton;
import mezz.jei.startup.StackHelper;
import mezz.jei.transfer.BasicRecipeTransferHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * Adapter for the normal JEI/HEI slot contract. The adapter only serializes a recipe description; all material
 * ownership and slot mutation happen again on the server through {@link RecipeTransferPacket}.
 */
public final class StandardRecipeTransferHandler<C extends Container> extends BasicRecipeTransferHandler<C> {
    private static final Map<RecipeLayout, WeakReference<Container>> ACTIVE_RECIPE_LAYOUTS = new WeakHashMap<>();

    private final IRecipeTransferInfo<C> info;

    public StandardRecipeTransferHandler(StackHelper stackHelper, IRecipeTransferHandlerHelper handlerHelper,
                                         IRecipeTransferInfo<C> info) {
        super(stackHelper, handlerHelper, info);
        this.info = info;
    }

    private static void trackRecipeLayout(IRecipeLayout recipeLayout, Container container) {
        if (HeiCompat.isHei() && recipeLayout instanceof RecipeLayout concreteLayout) {
            ACTIVE_RECIPE_LAYOUTS.put(concreteLayout, new WeakReference<>(container));
        }
    }

    public static void refreshOpenRecipeTransferButtons() {
        // Plain JEI updates the buttons every screen tick and has no RecipeTransferButton.init method.
        if (!HeiCompat.isHei()) return;
        EntityPlayer player = Minecraft.getMinecraft().player;
        if (player == null || player.openContainer == null) {
            return;
        }

        for (var entry : ACTIVE_RECIPE_LAYOUTS.entrySet()) {
            Container trackedContainer = entry.getValue().get();
            if (trackedContainer != player.openContainer) {
                continue;
            }
            RecipeLayout layout = entry.getKey();
            RecipeTransferButton button = layout.getRecipeTransferButton();
            if (button != null) {
                button.init(player.openContainer, player);
            }
        }
    }

    @Nullable
    private static ResourceLocation recipeId(IRecipeLayout recipeLayout) {
        if (!(recipeLayout instanceof AccessorRecipeLayout accessor)) {
            return null;
        }
        IRecipeWrapper wrapper = accessor.ae2$getRecipeWrapper();
        return wrapper instanceof ICraftingRecipeWrapper craftingWrapper ? craftingWrapper.getRegistryName() : null;
    }

    private static boolean hasFluidInputs(IRecipeLayout recipeLayout) {
        var group = recipeLayout.getIngredientsGroup(VanillaTypes.FLUID);
        var fluids = group == null ? null : group.getGuiIngredients();
        if (fluids == null || fluids.isEmpty()) return false;
        if (fluids instanceof Int2ObjectMap<?> map) {
            for (var it = Int2ObjectMaps.fastIterator(map); it.hasNext(); ) {
                if (it.next().getValue() instanceof IGuiIngredient<?> ingredient && ingredient.isInput()) return true;
            }
            return false;
        }
        return CollectionLoops.anyMatch(fluids.values(), ingredient -> ingredient != null && ingredient.isInput());
    }

    private static ItemStack displayedStack(IGuiIngredient<ItemStack> ingredient) {
        ItemStack displayed = ingredient.getDisplayedIngredient();
        if (displayed != null && !displayed.isEmpty()) {
            return displayed;
        }
        List<ItemStack> all = ingredient.getAllIngredients();
        if (all == null) {
            return ItemStack.EMPTY;
        }
        return CollectionLoops.findFirst(all, stack -> stack != null && !stack.isEmpty()).orElse(ItemStack.EMPTY);
    }

    private static List<GenericStack> pseudoOutputs(IRecipeLayout recipeLayout) {
        var bySlot = GenericIngredientHelper.getIngredients(recipeLayout, false, false,
            AEProcessingPattern.MAX_OUTPUT_SLOTS);
        var result = new ObjectArrayList<GenericStack>(Math.min(bySlot.size(), AEProcessingPattern.MAX_OUTPUT_SLOTS));
        for (int i = 0, size = bySlot.size(); i < size && result.size() < AEProcessingPattern.MAX_OUTPUT_SLOTS; i++) {
            var stacks = bySlot.get(i);
            if (!stacks.isEmpty()) {
                result.add(stacks.getFirst());
            }
        }
        return result;
    }

    private static AEKey2LongMap localAvailability(EntityPlayer player, long playerSlots) {
        var available = new AEKey2LongMap.SaturatingOpenHashMap();
        while (playerSlots != 0) {
            int index = Long.numberOfTrailingZeros(playerSlots);
            playerSlots &= playerSlots - 1;
            ItemStack stack = player.inventory.mainInventory.get(index);
            if (stack.isEmpty() || WirelessTerminalApi.ofStack(stack) != null) continue;
            available.addTo(AEItemKey.of(stack), stack.getCount());
        }
        return available;
    }

    private static CraftingRecipeTransferAnalysis analyzeAvailability(
        Container container, EntityPlayer player, long playerSlots, ObjectArrayList<RecipeTransferPacket.Input> inputs,
        IntArrayList guiSlots, Slot[] targets) {
        int count = inputs.size();
        Object[] elements = inputs.elements();
        int[] guiSlotIds = guiSlots.elements();
        AEKey2LongMap available = localAvailability(player, playerSlots);
        var reservedLocal = new AEKey2LongMap.SaturatingOpenHashMap();
        var reservedNetwork = new AEKey2LongMap.SaturatingOpenHashMap();
        IntSet missing = new IntOpenHashSet();
        IntSet craftable = new IntOpenHashSet();
        IntSet network = new IntOpenHashSet();
        boolean isMeGui = container instanceof ContainerMEStorage;
        IClientRepo repo = isMeGui ? ((ContainerMEStorage) container).getClientRepo() : null;
        boolean hasAvailableIngredients = false;
        boolean hasPendingNetworkQuery = false;

        for (int i = 0; i < count; i++) {
            var input = (RecipeTransferPacket.Input) elements[i];
            ItemStack stack = targets[i].getStack();
            AEItemKey existing = AEItemKey.of(stack);
            int needed = Math.max(0, input.amount() - stack.getCount());
            if (needed == 0) {
                hasAvailableIngredients = true;
                continue;
            }
            AEItemKey selected = null;
            long bestAvailable = -1;
            long bestLocalAvailable = 0;
            long bestNetworkAvailable = 0;
            boolean bestCraftable = false;
            var candidates = input.candidates();
            for (int candidateIndex = 0, size = candidates.size(); candidateIndex < size; candidateIndex++) {
                AEItemKey candidate = candidates.get(candidateIndex);
                if (existing != null && !candidate.equals(existing)) {
                    continue;
                }
                if (!isMeGui) {
                    NetworkAmount.requestAmount(candidate);
                    hasPendingNetworkQuery |= NetworkAmount.isQueryPending(candidate);
                }
                long networkAmount = !isMeGui ? Math.max(0, NetworkAmount.knownAmount(candidate)) : 0;
                boolean candidateCraftable = !isMeGui && NetworkAmount.knownCraftable(candidate);
                if (repo != null) {
                    GridInventoryEntry entry = repo.getByKey(candidate);
                    if (entry != null) {
                        networkAmount = Math.max(networkAmount, entry.storedAmount());
                        candidateCraftable |= entry.craftable();
                    }
                }
                long localAvailable = Math.max(0, available.getLong(candidate) - reservedLocal.getLong(candidate));
                long networkAvailable = Math.max(0, networkAmount - reservedNetwork.getLong(candidate));
                long total = localAvailable > Long.MAX_VALUE - networkAvailable
                    ? Long.MAX_VALUE : localAvailable + networkAvailable;
                if (total > bestAvailable) {
                    selected = candidate;
                    bestAvailable = total;
                    bestLocalAvailable = localAvailable;
                    bestNetworkAvailable = networkAvailable;
                    bestCraftable = candidateCraftable;
                }
            }
            if (selected == null) {
                missing.add(guiSlotIds[i]);
                continue;
            }
            long supplied = Math.clamp(bestAvailable, 0, needed);
            if (supplied > 0) {
                long suppliedLocally = Math.min(supplied, bestLocalAvailable);
                hasAvailableIngredients |= suppliedLocally > 0;
                if (suppliedLocally > 0) {
                    reservedLocal.addTo(selected, suppliedLocally);
                }
                long suppliedNetwork = supplied - suppliedLocally;
                if (suppliedNetwork > 0) {
                    reservedNetwork.addTo(selected, suppliedNetwork);
                }
            }
            int guiSlot = guiSlotIds[i];
            boolean availableInNetwork = !isMeGui
                && bestNetworkAvailable > 0
                && bestLocalAvailable < needed;
            if (availableInNetwork) {
                network.add(guiSlot);
            }
            if (supplied < needed) {
                if (bestCraftable) {
                    craftable.add(guiSlot);
                } else {
                    missing.add(guiSlot);
                }
            }
        }
        return CraftingRecipeTransferAnalysis.analyzeGuiSlots(missing, craftable, network, count,
            hasAvailableIngredients, hasPendingNetworkQuery);
    }

    @Override
    public IRecipeTransferError transferRecipe(@NotNull C container,
                                               @NotNull IRecipeLayout recipeLayout,
                                               @NotNull EntityPlayer player,
                                               boolean maxTransfer,
                                               boolean doTransfer) {
        // Both preview and click must see the current inventory, even between two periodic tooltip scans.
        if (!NetworkAmount.refreshWirelessTerminals(player) || !info.canHandle(container) || hasFluidInputs(recipeLayout)) {
            return super.transferRecipe(container, recipeLayout, player, maxTransfer, doTransfer);
        }

        IGuiIngredientGroup<ItemStack> group = recipeLayout.getIngredientsGroup(VanillaTypes.ITEM);
        var guiIngredients = group == null ? null : group.getGuiIngredients();
        if (guiIngredients == null) {
            return super.transferRecipe(container, recipeLayout, player, maxTransfer, doTransfer);
        }

        var ingredients = GenericIngredientHelper.orderedSlots(guiIngredients, true);
        var recipeSlots = info.getRecipeSlots(container);
        var inventorySlots = info.getInventorySlots(container);
        if (recipeSlots == null || ingredients.isEmpty() || recipeSlots.isEmpty() || inventorySlots == null
            || CollectionLoops.anyMatch(inventorySlots, slot -> slot == null || slot.inventory != player.inventory)) {
            // Only JEI knows how to extract from another machine's inventory or an attached chest.
            return super.transferRecipe(container, recipeLayout, player, maxTransfer, doTransfer);
        }

        Slot[] slots = recipeSlots.toArray(Slot[]::new);
        for (Slot slot : slots) {
            if (slot == null || slot.slotNumber < 0 || slot.inventory == player.inventory) {
                return super.transferRecipe(container, recipeLayout, player, maxTransfer, doTransfer);
            }
        }
        Arrays.sort(slots, Comparator.comparingInt(slot -> slot.slotNumber));
        boolean grid = slots.length == 9 && VanillaRecipeCategoryUid.CRAFTING.equals(info.getRecipeCategoryUid());
        var inputs = new ObjectArrayList<RecipeTransferPacket.Input>(slots.length);
        var guiSlots = new IntArrayList(slots.length);
        var targets = new Slot[slots.length];
        if (!mapInputs(ingredients, slots, grid, inputs, guiSlots, targets)) {
            return super.transferRecipe(container, recipeLayout, player, maxTransfer, doTransfer);
        }
        long playerSlots = RecipeTransferSources.playerSlots(player, container, inventorySlots);
        if (!doTransfer) {
            trackRecipeLayout(recipeLayout, container);
            var analysis = analyzeAvailability(container, player, playerSlots, inputs, guiSlots, targets);
            return analysis.outcome() == CraftingRecipeTransferAnalysis.Outcome.READY
                ? null : CraftingRecipeTransferUserError.create(recipeLayout, analysis, analysis.canTransfer());
        }

        long allSlots = (1L << player.inventory.mainInventory.size()) - 1;
        InitNetwork.sendToServer(new RecipeTransferPacket(container.windowId, UUID.randomUUID(), maxTransfer,
            GuiScreen.isCtrlKeyDown(), info.requireCompleteSets(), recipeId(recipeLayout),
            pseudoOutputs(recipeLayout), inputs, playerSlots == allSlots ? -1L : playerSlots));
        return null;
    }

    private static boolean mapInputs(ObjectArrayList<GenericIngredientHelper.GuiSlot<ItemStack>> ingredients,
                                     Slot[] slots, boolean grid,
                                     ObjectArrayList<RecipeTransferPacket.Input> inputs, IntArrayList guiSlots,
                                     Slot[] targets) {
        Object[] elements = ingredients.elements();
        int next = 0;
        for (int i = 0, size = ingredients.size(); i < size; i++) {
            @SuppressWarnings("unchecked")
            var input = (GenericIngredientHelper.GuiSlot<ItemStack>) elements[i];
            var ingredient = input.ingredient();
            ItemStack stack = displayedStack(ingredient);
            if (stack.isEmpty()) continue;

            int index = grid ? input.index() - 1 : i;
            if (index < next || index >= slots.length) return false;
            // The wireless packet inserts into slots. Let JEI perform transfers requiring a grid reshuffle.
            while (next < index) {
                if (slots[next++].getHasStack()) return false;
            }
            Slot slot = slots[next++];
            int target = inputs.size();
            if (target >= RecipeTransferPacket.MAX_INPUTS || stack.getCount() > RecipeTransferPacket.MAX_AMOUNT) {
                return false;
            }
            var all = ingredient.getAllIngredients();
            var candidates = new ObjectArrayList<AEItemKey>();
            candidates.add(AEItemKey.of(stack));
            if (all != null) {
                if (all.size() > RecipeTransferPacket.MAX_CANDIDATES) return false;
                CollectionLoops.forEach(all, candidate -> {
                    if (candidate == null || candidate.isEmpty() || candidate == stack) return;
                    var key = AEItemKey.of(candidate);
                    if (!key.equals(candidates.getFirst())) candidates.add(key);
                });
                if (candidates.size() > RecipeTransferPacket.MAX_CANDIDATES) return false;
            }
            if (slot.getHasStack() && !candidates.contains(AEItemKey.of(slot.getStack()))) {
                return false;
            }
            targets[target] = slot;
            inputs.add(new RecipeTransferPacket.Input(slot.slotNumber, stack.getCount(), candidates));
            guiSlots.add(input.index());
        }
        while (next < slots.length) {
            if (slots[next++].getHasStack()) return false;
        }
        return !inputs.isEmpty();
    }
}
