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

package ae2.container.me.items;

import ae2.api.config.Actionable;
import ae2.api.inventories.ISegmentedInventory;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGridNode;
import ae2.api.networking.energy.IEnergySource;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.storage.ITerminalHost;
import ae2.api.storage.MEStorage;
import ae2.api.storage.StorageHelper;
import ae2.container.ContainerConstants;
import ae2.container.GuiIds;
import ae2.container.PendingGridFills;
import ae2.container.SlotSemantics;
import ae2.container.crafting.CraftingGridTweaks;
import ae2.container.crafting.DeferredRecipeLookup;
import ae2.container.crafting.LastCraftingRecipeTracker;
import ae2.container.crafting.RecipeSelection;
import ae2.container.guisync.GuiSync;
import ae2.container.guisync.PacketWritable;
import ae2.container.implementations.ContainerCraftConfirm;
import ae2.container.interfaces.ICraftingGridContainer;
import ae2.container.me.common.ContainerMEStorage;
import ae2.container.me.common.IClientRepo;
import ae2.container.slot.CraftingMatrixSlot;
import ae2.container.slot.CraftingTermSlot;
import ae2.core.AELog;
import ae2.core.network.InitNetwork;
import ae2.core.network.serverbound.InventoryActionPacket;
import ae2.crafting.TemporaryPseudoCraftingProvider;
import ae2.helpers.InventoryAction;
import ae2.me.storage.LinkStatusRespectingInventory;
import ae2.parts.reporting.CraftingTerminalPart;
import ae2.util.CollectionLoops;
import ae2.util.inv.PlayerInternalInventory;
import com.google.common.base.Preconditions;
import io.netty.buffer.ByteBuf;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.IInventory;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.CraftingManager;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.NonNullList;
import net.minecraft.util.ResourceLocation;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Can only be used with a host that implements {@link ISegmentedInventory} and exposes an inventory named "crafting" to
 * store the crafting grid.
 */
public class ContainerCraftingTerm extends ContainerMEStorage implements ICraftingGridContainer {

    private static final String ACTION_CLEAR_TO_PLAYER = "clearToPlayer";
    private static final String ACTION_SET_CLEAR_ON_CLOSE = "setClearOnClose";
    private static final String ACTION_SELECT_RECIPE = "selectRecipe";
    private static final String ACTION_ROTATE_GRID = "rotateGrid";
    private static final String ACTION_BALANCE_GRID = "balanceGrid";
    private static final String ACTION_RESTORE_LAST_RECIPE = "restoreLastRecipe";
    private static final int GRID_WIDTH = 3;
    private static final int GRID_HEIGHT = 3;
    private static final int GRID_LEFT = 30;
    private static final int GRID_TOP = 17;
    private static final int OUTPUT_X = 124;
    private static final int OUTPUT_Y = 35;

    private final InternalInventory craftingGrid;
    private final CraftingMatrixSlot[] craftingSlots = new CraftingMatrixSlot[9];
    private final CraftingTermSlot outputSlot;
    private final DeferredRecipeLookup deferredRecipeLookup = new DeferredRecipeLookup();
    @Nullable
    private NonNullList<ItemStack> lastTestedInput;
    @Nullable
    private IRecipe currentRecipe;
    private List<RecipeSelection.Candidate> recipeCandidates = List.of();
    @GuiSync(90)
    @Nullable
    private ResourceLocation selectedRecipeId;
    @GuiSync(91)
    private boolean authoritativeRecipeSelection;
    @GuiSync(92)
    private long recipeSelectionRevision;
    @GuiSync(93)
    private GridFillSync pendingGridFills = GridFillSync.EMPTY;
    private boolean clearGridOnClose;

    public ContainerCraftingTerm(InventoryPlayer ip, ITerminalHost host) {
        this(GuiIds.GuiKey.CRAFTING_TERMINAL, ip, host, true);
    }

    public static @Nullable ContainerCraftingTerm tryCreate(InventoryPlayer inventory, ITerminalHost host) {
        var grid = findCraftingGrid(host);
        return grid == null ? null : new ContainerCraftingTerm(GuiIds.GuiKey.CRAFTING_TERMINAL, inventory, host, true, grid);
    }

    private static @Nullable InternalInventory findCraftingGrid(ITerminalHost host) {
        if (!(host instanceof ISegmentedInventory inventories)) {
            return null;
        }
        var grid = inventories.getSubInventory(CraftingTerminalPart.INV_CRAFTING);
        return grid != null && grid.size() == GRID_WIDTH * GRID_HEIGHT ? grid : null;
    }

    protected ContainerCraftingTerm(GuiIds.GuiKey guiKey, InventoryPlayer ip, ITerminalHost host,
                                    boolean bindInventory) {
        this(guiKey, ip, host, bindInventory, Preconditions.checkNotNull(findCraftingGrid(host),
            "Crafting terminal host must provide a 3x3 crafting inventory"));
    }

    private ContainerCraftingTerm(GuiIds.GuiKey guiKey, InventoryPlayer ip, ITerminalHost host,
                                  boolean bindInventory, InternalInventory grid) {
        super(guiKey, ip, host, bindInventory);
        this.craftingGrid = grid;

        for (int i = 0; i < this.craftingSlots.length; i++) {
            int x = GRID_LEFT + i % GRID_WIDTH * 18;
            int y = GRID_TOP + i / GRID_WIDTH * 18;
            this.addSlot(this.craftingSlots[i] = new CraftingMatrixSlot(this, this.craftingGrid, i, x, y),
                SlotSemantics.CRAFTING_GRID);
        }

        LinkStatusRespectingInventory linkStatusInventory = new LinkStatusRespectingInventory(host.getInventory(), this::getLinkStatus);
        this.addSlot(this.outputSlot = new CraftingTermSlot(this.getPlayerInventory().player, this.getActionSource(),
                this.energySource, linkStatusInventory, this.craftingGrid, this.craftingGrid, this, OUTPUT_X, OUTPUT_Y),
            SlotSemantics.CRAFTING_RESULT);

        updateCurrentRecipeAndOutput(true);

        registerClientAction(ACTION_CLEAR_TO_PLAYER, this::clearToPlayerInventory);
        registerClientAction(ACTION_SET_CLEAR_ON_CLOSE, Boolean.class, this::setClearGridOnClose);
        registerClientAction(ACTION_SELECT_RECIPE, String.class, 256, this::selectRecipeFromClient);
        registerClientAction(ACTION_ROTATE_GRID, Boolean.class, this::rotateGrid);
        registerClientAction(ACTION_BALANCE_GRID, Boolean.class, this::balanceGrid);
        registerClientAction(ACTION_RESTORE_LAST_RECIPE, Boolean.class, this::restoreLastRecipe);
    }

    /**
     * The CPU needs only the shortfall, while each slot must keep its target count across partial deliveries.
     */
    static List<GenericStack> collectBatchTargets(InternalInventory matrix, List<GridFill> shortages,
                                                   ObjectArrayList<GridFill> destinations) {
        var totals = new AEKey2LongMap.LinkdOpenHashMap(shortages.size());
        CollectionLoops.forEach(shortages, fill -> {
            totals.addTo(fill.what(), fill.amount());
            var stack = matrix.getStackInSlot(fill.slot());
            destinations.add(stack.isEmpty() ? fill : new GridFill(fill.slot(), fill.what(), fill.amount() + stack.getCount()));
        });
        var targets = new ObjectArrayList<GenericStack>(totals.size());
        totals.forEachEntry((key, amount) -> targets.add(new GenericStack(key, amount)));
        return targets;
    }

    @Override
    public IEnergySource getEnergySource() {
        return this.energySource;
    }

    @Override
    public void onCraftMatrixChanged(@NotNull IInventory inventory) {
        super.onCraftMatrixChanged(inventory);
        if (isServerSide()) {
            markCraftingRecipeDirty();
        } else if (!this.authoritativeRecipeSelection) {
            updateCurrentRecipeAndOutput(false);
        }
    }

    @Override
    public void broadcastChanges() {
        if (isServerSide()) {
            resolveDeferredCraftingRecipe();
            updatePendingGridFills();
        }
        super.broadcastChanges();
    }

    private void updateCurrentRecipeAndOutput(boolean forceUpdate) {
        NonNullList<ItemStack> testInput = NonNullList.withSize(this.craftingSlots.length, ItemStack.EMPTY);
        for (int i = 0; i < this.craftingSlots.length; i++) {
            testInput.set(i, this.craftingSlots[i].getStack().copy());
        }

        if (!forceUpdate && isSameMatrix(testInput)) {
            return;
        }

        InventoryCrafting craftingInventory = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, GRID_WIDTH, GRID_HEIGHT);
        for (int i = 0; i < testInput.size(); i++) {
            craftingInventory.setInventorySlotContents(i, testInput.get(i));
        }

        this.recipeCandidates = RecipeSelection.findCandidates(craftingInventory, this.getPlayer().world);
        RecipeSelection.Candidate selected = RecipeSelection.select(this.recipeCandidates, this.selectedRecipeId);
        this.currentRecipe = selected == null ? null : selected.recipe();
        this.selectedRecipeId = selected == null ? null : selected.id();
        this.authoritativeRecipeSelection = false;
        this.lastTestedInput = testInput;
        this.outputSlot.setRecipeUsed(this.currentRecipe);

        if (this.currentRecipe == null) {
            this.outputSlot.setDisplayedCraftingOutput(ItemStack.EMPTY);
        } else {
            this.outputSlot.setDisplayedCraftingOutput(this.currentRecipe.getCraftingResult(craftingInventory));
        }
    }

    private boolean isSameMatrix(NonNullList<ItemStack> testInput) {
        if (this.lastTestedInput == null || this.lastTestedInput.size() != testInput.size()) {
            return false;
        }

        for (int i = 0; i < testInput.size(); i++) {
            if (!ItemStack.areItemStacksEqual(this.lastTestedInput.get(i), testInput.get(i))) {
                return false;
            }
        }

        return true;
    }

    @Override
    public InternalInventory getCraftingMatrix() {
        return this.craftingGrid;
    }

    @Override
    public void startAutoCrafting(List<AutoCraftEntry> toCraft) {
        if (getPlayer() instanceof EntityPlayerMP player) {
            ContainerCraftConfirm.openWithCraftingList(getActionHost(), player, getLocator(), toCraft);
        }
    }

    @Override
    public void startTemporaryPseudoCrafting(List<GridFill> gridFills, List<GenericStack> outputs) {
        if (!(getPlayer() instanceof EntityPlayerMP player) || outputs.isEmpty() || gridFills.isEmpty()) {
            return;
        }

        IGridNode node = getGridNode();
        if (node == null || !getLinkStatus().connected()) {
            return;
        }

        // Plan the missing materials together, keeping their original slots for delivery. The provider only
        // stands in for the recipe output, which the player crafts by hand.
        var destinations = new ObjectArrayList<GridFill>(gridFills.size());
        var targets = collectBatchTargets(this.craftingGrid, gridFills, destinations);
        var provider = new TemporaryPseudoCraftingProvider(targets, outputs);
        var order = PendingGridFills.prepare(player, destinations, this, node.grid());
        // Switching to the confirmation closes this container, but the order still needs the staged ingredients.
        boolean clearOnClose = this.clearGridOnClose;
        this.clearGridOnClose = false;
        try {
            if (!ContainerCraftConfirm.openWithRecipeTransfer(getActionHost(), player, getLocator(), targets, provider, null)) {
                PendingGridFills.clearIfInactive(player, order);
            }
        } finally {
            this.clearGridOnClose = clearOnClose;
        }
    }

    /**
     * The slots a batch order still has to fill. The GUI draws the ordered materials there, and this container puts
     * them in place as they arrive.
     */
    public List<GridFill> getPendingGridFills() {
        return this.pendingGridFills.fills();
    }

    public CraftingMatrixSlot getCraftingSlot(int index) {
        return this.craftingSlots[index];
    }

    @Nullable
    public IRecipe getCurrentRecipe() {
        return this.currentRecipe;
    }

    public void clearCraftingGrid() {
        Preconditions.checkState(isClientSide());
        CraftingMatrixSlot slot = this.craftingSlots[0];
        InitNetwork.sendToServer(new InventoryActionPacket(this.windowId, InventoryAction.MOVE_REGION, slot.slotNumber, 0));
    }

    @Override
    public void onServerDataSync(ShortSet updatedFields) {
        super.onServerDataSync(updatedFields);
        if (this.authoritativeRecipeSelection) {
            applyAuthoritativeRecipeSelectionOnClient();
        } else if (updatedFields.contains((short) 91)) {
            // Slot synchronization may already have refreshed the local matrix. Reuse that
            // result and only enumerate recipes if the final matrix actually differs.
            updateCurrentRecipeAndOutput(false);
        } else if (this.selectedRecipeId != null) {
            applyRecipeSelection(this.selectedRecipeId);
        }
    }

    private void applyAuthoritativeRecipeSelectionOnClient() {
        ResourceLocation recipeId = this.selectedRecipeId;
        if (recipeId == null) {
            AELog.error("Server marked crafting recipe selection authoritative without a recipe id");
            this.recipeCandidates = List.of();
            this.currentRecipe = null;
            this.outputSlot.setRecipeUsed(null);
            this.outputSlot.setDisplayedCraftingOutput(ItemStack.EMPTY);
            return;
        }

        IRecipe recipe = CraftingManager.REGISTRY.getObject(recipeId);
        if (recipe == null || !recipeId.equals(recipe.getRegistryName())) {
            AELog.error("Server synchronized unknown authoritative crafting recipe %s", recipeId);
            this.recipeCandidates = List.of();
            this.currentRecipe = null;
            this.outputSlot.setRecipeUsed(null);
            this.outputSlot.setDisplayedCraftingOutput(ItemStack.EMPTY);
            return;
        }

        NonNullList<ItemStack> testInput = NonNullList.withSize(this.craftingSlots.length, ItemStack.EMPTY);
        InventoryCrafting craftingInventory = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, GRID_WIDTH, GRID_HEIGHT);
        for (int i = 0; i < testInput.size(); i++) {
            ItemStack stack = this.craftingSlots[i].getStack().copy();
            testInput.set(i, stack);
            craftingInventory.setInventorySlotContents(i, stack);
        }

        this.lastTestedInput = testInput;
        this.recipeCandidates = List.of(new RecipeSelection.Candidate(
            recipeId, recipe, recipe.getCraftingResult(craftingInventory).copy()));
        this.currentRecipe = recipe;
        this.outputSlot.setRecipeUsed(recipe);
        this.outputSlot.setDisplayedCraftingOutput(this.recipeCandidates.getFirst().output().copy());
    }

    public List<RecipeSelection.Candidate> getRecipeCandidates() {
        return this.recipeCandidates;
    }

    @Nullable
    public ResourceLocation getSelectedRecipeId() {
        return this.selectedRecipeId;
    }

    public void selectRecipe(ResourceLocation recipeId) {
        if (isClientSide()) {
            sendClientAction(ACTION_SELECT_RECIPE, recipeId.toString());
            return;
        }
        applyRecipeSelection(recipeId);
    }

    private void selectRecipeFromClient(String recipeId) {
        if (this.deferredRecipeLookup.isDirty()) {
            AELog.debug("Ignoring crafting recipe selection while the crafting matrix is pending lookup");
            return;
        }
        try {
            applyRecipeSelection(new ResourceLocation(recipeId));
        } catch (RuntimeException e) {
            AELog.warn(e, "Ignoring invalid crafting recipe selection '%s'", recipeId);
        }
    }

    /**
     * Applies a recipe supplied by HEI after its transfer has populated the matrix.
     *
     * @return {@code true} when the registered recipe matches the current matrix
     */
    public boolean applyHeiCraftingRecipe(ResourceLocation recipeId) {
        if (!isServerSide() || recipeId == null) {
            return false;
        }

        NonNullList<ItemStack> testInput = NonNullList.withSize(this.craftingSlots.length, ItemStack.EMPTY);
        InventoryCrafting craftingInventory = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, GRID_WIDTH, GRID_HEIGHT);
        for (int i = 0; i < testInput.size(); i++) {
            ItemStack stack = this.craftingSlots[i].getStack().copy();
            testInput.set(i, stack);
            craftingInventory.setInventorySlotContents(i, stack);
        }

        RecipeSelection.Candidate selected = RecipeSelection.findCandidateById(
            craftingInventory, this.getPlayer().world, recipeId);
        if (selected == null) {
            markCraftingRecipeDirty();
            return false;
        }

        this.lastTestedInput = testInput;
        this.recipeCandidates = List.of(selected);
        this.selectedRecipeId = selected.id();
        this.currentRecipe = selected.recipe();
        this.authoritativeRecipeSelection = true;
        this.recipeSelectionRevision++;
        this.outputSlot.setRecipeUsed(this.currentRecipe);
        this.outputSlot.setDisplayedCraftingOutput(selected.output().copy());
        this.deferredRecipeLookup.clear();
        return true;
    }

    private void markCraftingRecipeDirty() {
        if (!isServerSide()) {
            return;
        }

        if (this.authoritativeRecipeSelection && !isCurrentMatrixUnchanged()) {
            this.authoritativeRecipeSelection = false;
        }
        this.deferredRecipeLookup.markDirty(this.getPlayer().world.getTotalWorldTime());
    }

    private boolean isCurrentMatrixUnchanged() {
        if (this.lastTestedInput == null || this.lastTestedInput.size() != this.craftingSlots.length) {
            return false;
        }

        for (int i = 0; i < this.craftingSlots.length; i++) {
            if (!ItemStack.areItemStacksEqual(this.lastTestedInput.get(i), this.craftingSlots[i].getStack())) {
                return false;
            }
        }
        return true;
    }

    private void resolveDeferredCraftingRecipe() {
        if (this.deferredRecipeLookup.isDue(this.getPlayer().world.getTotalWorldTime())) {
            this.deferredRecipeLookup.clear();
            updateCurrentRecipeAndOutput(false);
        }
    }

    private void applyRecipeSelection(ResourceLocation recipeId) {
        RecipeSelection.Candidate selected = RecipeSelection.select(this.recipeCandidates, recipeId);
        if (selected == null || !selected.id().equals(recipeId)) {
            return;
        }
        this.selectedRecipeId = selected.id();
        this.currentRecipe = selected.recipe();
        this.authoritativeRecipeSelection = false;
        this.outputSlot.setRecipeUsed(this.currentRecipe);
        this.outputSlot.setDisplayedCraftingOutput(selected.output().copy());
    }

    @Override
    public void onContainerClosed(@NotNull EntityPlayer player) {
        if (isServerSide()) {
            if (this.clearGridOnClose) {
                moveCraftingGridToNetwork();
            }
            // The crafting confirmation closes this container as well, so the pending slots are only dropped when the
            // player does not come back to a container of this terminal.
            PendingGridFills.scheduleInterrupt(player);
        }
        super.onContainerClosed(player);
    }

    /**
     * Keeps the client's view of the pending slots up to date and puts the materials that have arrived into them.
     */
    private void updatePendingGridFills() {
        var player = getPlayerInventory().player;
        var order = PendingGridFills.getOrder(player);
        if (order == null || !order.canDeliver()) {
            this.pendingGridFills = GridFillSync.EMPTY;
            return;
        }
        var node = getGridNode();
        var grid = node == null ? null : node.grid();
        List<GridFill> fills = PendingGridFills.get(player, this, grid);
        if (fills == null || fills.isEmpty()) {
            this.pendingGridFills = GridFillSync.EMPTY;
            return;
        }

        if (fillAvailableSlots(this.craftingGrid, fills, getEnergySource(), grid.getStorageService().getInventory(),
            getActionSource())) {
            onCraftMatrixChanged(this.craftingGrid.toContainer());
        }
        if (fills.isEmpty()) {
            PendingGridFills.clearIfInactive(player, order);
            this.pendingGridFills = GridFillSync.EMPTY;
        } else if (!this.pendingGridFills.fills().equals(fills)) {
            this.pendingGridFills = new GridFillSync(List.copyOf(fills));
        }
    }

    /**
     * Moves every material the network can already supply into its slot, and forgets the slot once it is complete or
     * the player put something else into it.
     */
    static boolean fillAvailableSlots(InternalInventory matrix, List<GridFill> fills, IEnergySource energy,
                                      MEStorage storage, IActionSource source) {
        boolean changed = false;
        int slots = matrix.size();
        Object[] elements = fills instanceof ObjectArrayList<?> list ? list.elements() : null;
        for (int i = fills.size() - 1; i >= 0; i--) {
            GridFill fill = elements == null ? fills.get(i) : (GridFill) elements[i];
            if (fill.slot() < 0 || fill.slot() >= slots
                || !(fill.what() instanceof AEItemKey itemKey)) {
                fills.remove(i);
                continue;
            }

            ItemStack inSlot = matrix.getStackInSlot(fill.slot());
            if (!inSlot.isEmpty() && !itemKey.matches(inSlot)) {
                // The player put something else there, so this slot is no longer ours to fill.
                fills.remove(i);
                continue;
            }

            long needed = fill.amount() - inSlot.getCount();
            if (needed <= 0) {
                fills.remove(i);
                continue;
            }

            long extracted = StorageHelper.poweredExtraction(energy, storage, itemKey, needed, source, Actionable.MODULATE);
            if (extracted <= 0) {
                continue;
            }

            int toAdd = (int) Math.min(extracted, needed);
            if (inSlot.isEmpty()) {
                matrix.setItemDirect(fill.slot(), itemKey.toStack(toAdd));
            } else {
                ItemStack grown = inSlot.copy();
                grown.grow(toAdd);
                matrix.setItemDirect(fill.slot(), grown);
            }
            changed = true;

            if (needed - toAdd <= 0) {
                fills.remove(i);
            }
        }

        return changed;
    }

    @Override
    public boolean hasIngredient(Ingredient ingredient, Object2IntMap<Object> reservedAmounts) {
        for (CraftingMatrixSlot slot : this.craftingSlots) {
            ItemStack stackInSlot = slot.getStack();
            if (!stackInSlot.isEmpty() && ingredient.apply(stackInSlot)) {
                int reservedAmount = reservedAmounts.getInt(slot);
                if (stackInSlot.getCount() > reservedAmount) {
                    reservedAmounts.put(slot, reservedAmount + 1);
                    return true;
                }
            }
        }

        return super.hasIngredient(ingredient, reservedAmounts);
    }

    public MissingIngredientSlots findMissingIngredients(Int2ObjectMap<Ingredient> ingredients) {
        IntSet missingSlots = new IntOpenHashSet();
        IntSet craftableSlots = new IntOpenHashSet();

        var playerItems = getPlayerInventory().mainInventory;
        int playerSlotCount = playerItems.size();
        int[] reservedPlayerItems = new int[playerSlotCount];
        Object2IntMap<Object> reservedGridAmounts = new Object2IntOpenHashMap<>();

        for (var it = Int2ObjectMaps.fastIterator(ingredients); it.hasNext(); ) {
            var entry = it.next();
            Ingredient ingredient = entry.getValue();
            boolean found = false;

            for (int i = 0; i < playerSlotCount; i++) {
                if (isPlayerInventorySlotLocked(i)) {
                    continue;
                }

                ItemStack stack = playerItems.get(i);
                if (stack.getCount() - reservedPlayerItems[i] > 0 && ingredient.apply(stack)) {
                    reservedPlayerItems[i]++;
                    found = true;
                    break;
                }
            }

            // hasIngredient reserves the matching crafting slot or network entry itself.
            if (found || hasIngredient(ingredient, reservedGridAmounts)) continue;
            for (ItemStack stack : ingredient.getMatchingStacks()) {
                if (isCraftable(stack)) {
                    craftableSlots.add(entry.getIntKey());
                    found = true;
                    break;
                }
            }

            if (!found) {
                missingSlots.add(entry.getIntKey());
            }
        }

        return new MissingIngredientSlots(missingSlots, craftableSlots);
    }

    protected boolean isCraftable(ItemStack itemStack) {
        IClientRepo clientRepo = getClientRepo();
        if (clientRepo == null || itemStack.isEmpty()) return false;
        return clientRepo.isCraftable(AEItemKey.of(itemStack));
    }

    public void clearToPlayerInventory() {
        if (isClientSide()) {
            sendClientAction(ACTION_CLEAR_TO_PLAYER);
            return;
        }

        moveCraftingGridToPlayerInventory();
    }

    public void setClearGridOnClose(boolean clearGridOnClose) {
        if (isClientSide()) {
            sendClientAction(ACTION_SET_CLEAR_ON_CLOSE, clearGridOnClose);
            return;
        }

        this.clearGridOnClose = clearGridOnClose;
    }

    public void rotateGrid(boolean counterClockwise) {
        if (isClientSide()) {
            sendClientAction(ACTION_ROTATE_GRID, counterClockwise);
            return;
        }

        CraftingGridTweaks.rotate(this.craftingGrid, counterClockwise);
        onCraftMatrixChanged(this.craftingGrid.toContainer());
    }

    public void balanceGrid(boolean fill) {
        if (isClientSide()) {
            sendClientAction(ACTION_BALANCE_GRID, fill);
            return;
        }

        if (fill) {
            CraftingGridTweaks.spread(this.craftingGrid);
        } else {
            CraftingGridTweaks.balance(this.craftingGrid);
        }
        onCraftMatrixChanged(this.craftingGrid.toContainer());
        this.broadcastChanges();
    }

    public void restoreLastRecipe(boolean singleSet) {
        if (isClientSide()) {
            sendClientAction(ACTION_RESTORE_LAST_RECIPE, singleSet);
            return;
        }

        List<ItemStack> recipe = LastCraftingRecipeTracker.get(getPlayer());
        if (recipe == null || recipe.size() != this.craftingGrid.size()) {
            return;
        }

        moveCraftingGridToNetwork();
        for (int slot = 0; slot < this.craftingGrid.size(); slot++) {
            if (!this.craftingGrid.getStackInSlot(slot).isEmpty()) {
                return;
            }
        }
        PlayerInternalInventory playerInv = new PlayerInternalInventory(getPlayerInventory());
        boolean[] restored = new boolean[recipe.size()];
        for (int firstSlot = 0; firstSlot < recipe.size(); firstSlot++) {
            if (restored[firstSlot]) {
                continue;
            }
            ItemStack wanted = recipe.get(firstSlot);
            if (wanted.isEmpty()) {
                restored[firstSlot] = true;
                continue;
            }

            IntList targetSlots = new IntArrayList();
            for (int targetSlot = firstSlot; targetSlot < recipe.size(); targetSlot++) {
                ItemStack target = recipe.get(targetSlot);
                if (ItemStack.areItemsEqual(wanted, target) && ItemStack.areItemStackTagsEqual(wanted, target)) {
                    targetSlots.add(targetSlot);
                    restored[targetSlot] = true;
                }
            }

            int wantedAmount = singleSet ? targetSlots.size() : targetSlots.size() * wanted.getMaxStackSize();
            int gathered = 0;
            for (int playerSlot = 0; playerSlot < playerInv.size() && gathered < wantedAmount; playerSlot++) {
                ItemStack available = playerInv.getStackInSlot(playerSlot);
                if (available.isEmpty() || !ItemStack.areItemsEqual(wanted, available)
                    || !ItemStack.areItemStackTagsEqual(wanted, available)) {
                    continue;
                }
                int amount = Math.min(wantedAmount - gathered, available.getCount());
                ItemStack taken = playerInv.extractItem(playerSlot, amount, false);
                gathered += taken.getCount();
            }

            AEItemKey key = AEItemKey.of(wanted);
            if (key != null && gathered < wantedAmount) {
                long extracted = StorageHelper.poweredExtraction(this.energySource, this.storage, key,
                    wantedAmount - gathered, getActionSource());
                gathered += (int) extracted;
            }

            int[] counts = CraftingGridTweaks.distributeEvenly(gathered, targetSlots.size());
            for (int i = 0; i < targetSlots.size(); i++) {
                if (counts[i] <= 0) {
                    continue;
                }
                ItemStack stack = wanted.copy();
                stack.setCount(counts[i]);
                this.craftingGrid.setItemDirect(targetSlots.getInt(i), stack);
            }
        }
        onCraftMatrixChanged(this.craftingGrid.toContainer());
        this.broadcastChanges();
    }

    private void moveCraftingGridToPlayerInventory() {
        PlayerInternalInventory playerInv = new PlayerInternalInventory(getPlayerInventory());

        for (int i = 0; i < this.craftingGrid.size(); ++i) {
            for (int emptyLoop = 0; emptyLoop < 2; ++emptyLoop) {
                boolean allowEmpty = emptyLoop == 1;

                for (int j = 9; j-- > 0; ) {
                    if (playerInv.getStackInSlot(j).isEmpty() == allowEmpty) {
                        this.craftingGrid.setItemDirect(i,
                            playerInv.getSlotInv(j).addItems(this.craftingGrid.getStackInSlot(i)));
                    }
                }

                for (int j = 9; j < playerInv.size(); ++j) {
                    if (playerInv.getStackInSlot(j).isEmpty() == allowEmpty) {
                        this.craftingGrid.setItemDirect(i,
                            playerInv.getSlotInv(j).addItems(this.craftingGrid.getStackInSlot(i)));
                    }
                }
            }
        }

        onCraftMatrixChanged(this.craftingGrid.toContainer());
    }

    private void moveCraftingGridToNetwork() {
        for (int i = 0, size = this.craftingGrid.size(); i < size; ++i) {
            ItemStack stack = this.craftingGrid.getStackInSlot(i);
            if (stack.isEmpty()) {
                continue;
            }

            int transferred = transferStackToContainer(stack.copy());
            if (transferred > 0) {
                stack.shrink(transferred);
                this.craftingGrid.setItemDirect(i, stack.isEmpty() ? ItemStack.EMPTY : stack);
            }
        }

        onCraftMatrixChanged(this.craftingGrid.toContainer());
    }

    /**
     * One batch of crafting grid slots. Sent to the client so the GUI can show what the terminal is waiting for.
     */
    public record GridFillSync(List<GridFill> fills) implements PacketWritable {
        public static final GridFillSync EMPTY = new GridFillSync(List.of());

        @SuppressWarnings("unused")
        public GridFillSync(ByteBuf data) {
            this(readFills(data));
        }

        private static List<GridFill> readFills(ByteBuf data) {
            var buffer = new PacketBuffer(data);
            int count = buffer.readByte();
            if (count < 0 || count > 9) {
                throw new IllegalArgumentException("Invalid crafted grid fill count: " + count);
            }

            var fills = new ObjectArrayList<GridFill>(count);
            for (int i = 0; i < count; i++) {
                int slot = buffer.readByte();
                var what = AEKey.readKey(buffer);
                long amount = buffer.readVarLong();
                if (what == null || amount <= 0 || slot < 0 || slot > 8) {
                    throw new IllegalArgumentException("Invalid crafting grid fill");
                }
                fills.add(new GridFill(slot, what, amount));
            }
            return fills;
        }

        @Override
        public void writeToPacket(ByteBuf data) {
            var buffer = new PacketBuffer(data);
            buffer.writeByte(this.fills.size());
            CollectionLoops.forEach(this.fills, fill -> {
                buffer.writeByte(fill.slot());
                AEKey.writeKey(buffer, fill.what());
                buffer.writeVarLong(fill.amount());
            });
        }
    }

    public record MissingIngredientSlots(IntSet missingSlots, IntSet craftableSlots) {
    }
}
