package ae2.container.implementations;

import ae2.api.config.CpuSelectionMode;
import ae2.api.implementations.guiobjects.ItemGuiHost;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.CraftingSubmitErrorCode;
import ae2.api.networking.crafting.ICraftingCPU;
import ae2.api.networking.crafting.ICraftingLink;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.networking.crafting.ICraftingSubmitResult;
import ae2.api.networking.energy.IEnergySource;
import ae2.api.networking.security.IActionHost;
import ae2.api.networking.security.IActionSource;
import ae2.api.networking.storage.IStorageService;
import ae2.api.parts.IPart;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.ILinkStatus;
import ae2.api.storage.ISubGuiHost;
import ae2.container.AEBaseContainer;
import ae2.container.ContainerConstants;
import ae2.container.PendingGridFills;
import ae2.container.interfaces.ICraftingGridContainer;
import ae2.container.me.crafting.CraftingPlanSummary;
import ae2.container.me.items.ContainerCraftingTerm;
import ae2.core.AEConfig;
import ae2.core.PlayerState;
import ae2.core.gui.locator.GuiHostLocator;
import ae2.crafting.BatchCraftingPlan;
import ae2.crafting.BatchCraftingRequest;
import ae2.crafting.CraftingAttemptMetrics;
import ae2.crafting.CraftingPlan;
import ae2.crafting.TemporaryPseudoCraftingProvider;
import ae2.crafting.execution.CraftingSubmitResult;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.externalstorage.GenericStackInv;
import ae2.hooks.ticking.TickHandler;
import ae2.me.storage.CompositeStorage;
import ae2.util.ILevelRunnable;
import ae2.util.inv.AppEngInternalInventory;
import com.google.common.base.Stopwatch;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2BooleanOpenHashMap;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftConfirmCalculationCancellationTest {
    private static final List<ProbePlayer> fillPlayers = new ArrayList<>();
    private static Object previousSide;

    private static void drain(ProbePlayer player) throws Exception {
        var handler = TickHandler.instance();
        var queuesField = TickHandler.class.getDeclaredField("callQueue");
        queuesField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var queues = (Map<World, Queue<ILevelRunnable>>)
            queuesField.get(handler);
        var queue = queues.get(player.world);
        if (queue == null) return;
        var method = TickHandler.class.getDeclaredMethod("processQueue", Queue.class,
            World.class);
        method.setAccessible(true);
        var watch = TickHandler.class.getDeclaredField("stopWatch");
        watch.setAccessible(true);
        for (int attempt = 0; attempt < 10 && !queue.isEmpty(); attempt++) {
            ((Stopwatch) watch.get(handler)).reset();
            method.invoke(handler, queue, player.world);
        }
        assertTrue(queue.isEmpty());
        queues.remove(player.world);
        var sizes = TickHandler.class.getDeclaredField("queueSizes");
        sizes.setAccessible(true);
        ((Map<?, ?>) sizes.get(handler)).remove(queue);
    }

    @BeforeAll
    static void bootstrap() throws Exception {
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        previousSide = side.get(FMLCommonHandler.instance());
        if (previousSide == null) {
            side.set(FMLCommonHandler.instance(), Proxy.newProxyInstance(
                IFMLSidedHandler.class.getClassLoader(),
                new Class<?>[]{IFMLSidedHandler.class},
                (_, method, _) -> method.getName().equals("getSide")
                    ? Side.SERVER : null));
        }
        Bootstrap.register();
        AEConfig.init();
        PendingGridFills.startSession();
    }

    @AfterAll
    static void restoreSide() throws Exception {
        PendingGridFills.shutdown();
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        side.set(FMLCommonHandler.instance(), previousSide);
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((Unsafe) field.get(null)).allocateInstance(type));
    }

    private static void attachGrid(ContainerCraftConfirm container, IGrid grid) throws Exception {
        container.setValidContainer(true);
        set(container, "cachedMergeableCpus", new Reference2BooleanOpenHashMap<>());
        var node = (IGridNode) Proxy.newProxyInstance(
            IGridNode.class.getClassLoader(), new Class<?>[]{IGridNode.class},
            (proxy, method, args) -> method.getName().equals("grid") ? grid : null);
        var part = Proxy.newProxyInstance(IPart.class.getClassLoader(),
            new Class<?>[]{IPart.class, IActionHost.class},
            (proxy, method, args) -> method.getName().equals("getActionableNode") ? node : null);
        var host = AEBaseContainer.class.getDeclaredField("partHost");
        host.setAccessible(true);
        host.set(container, part);
    }

    private static IGrid grid() {
        return (IGrid) Proxy.newProxyInstance(
            IGrid.class.getClassLoader(), new Class<?>[]{IGrid.class},
            (proxy, method, args) -> null);
    }

    private static ICraftingPlan plan() {
        return (ICraftingPlan) Proxy.newProxyInstance(ICraftingPlan.class.getClassLoader(),
            new Class<?>[]{ICraftingPlan.class}, (proxy, method, args) -> switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> null;
            });
    }

    private static Object read(ContainerCraftConfirm container, Future<ICraftingPlan> future) throws Exception {
        var method = ContainerCraftConfirm.class.getDeclaredMethod("readCompletedCalculation", Object.class, Future.class);
        method.setAccessible(true);
        return method.invoke(container, get(container, "calculationGeneration"), future);
    }

    private static boolean start(ContainerCraftConfirm container, Supplier<Future<ICraftingPlan>> starter) throws Exception {
        var method = ContainerCraftConfirm.class.getDeclaredMethod("startCalculation", Supplier.class);
        method.setAccessible(true);
        try {
            return (boolean) method.invoke(container, starter);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw failure;
        }
    }

    private static void cancel(ContainerCraftConfirm container) throws Exception {
        var method = ContainerCraftConfirm.class.getDeclaredMethod("cancelPendingCalculations");
        method.setAccessible(true);
        method.invoke(container);
    }

    private static ContainerCraftConfirm container() throws Exception {
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (ContainerCraftConfirm) ((Unsafe) field.get(null)).allocateInstance(ContainerCraftConfirm.class);
    }

    private static Object get(Object target, String name) {
        try {
            var field = ContainerCraftConfirm.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void set(Object target, String name, Object value) {
        try {
            var field = ContainerCraftConfirm.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    @AfterEach
    void clearPendingOrders() throws Exception {
        for (var player : fillPlayers) {
            drain(player);
            PendingGridFills.playerLeft(player);
        }
        fillPlayers.clear();
    }

    @Test
    void failedBatchConfirmationDoesNotLeaveAnOrderInTheTerminal() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        PendingGridFills.clear(fixture.player);
        fixture.prepareDelivery();
        fixture.terminal.startTemporaryPseudoCrafting(fills, List.of(new GenericStack(AEItemKey.of(Items.GOLDEN_APPLE), 1)));
        assertSame(fixture.terminal, fixture.player.openContainer);
        assertNull(PendingGridFills.getOrder(fixture.player));
    }

    @Test
    void openingBatchConfirmationPreservesIngredientsEvenWhenTerminalAutoClearIsEnabled() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        fixture.prepareDelivery();
        var terminal = fixture.terminal;
        terminal.setClearGridOnClose(true);
        var matrix = terminal.getCraftingMatrix();
        matrix.setItemDirect(0, new ItemStack(Items.APPLE, 2));
        matrix.setItemDirect(1, new ItemStack(Items.GOLD_INGOT));
        var host = AEBaseContainer.class.getDeclaredField("partHost");
        host.setAccessible(true);
        host.set(terminal, terminal.target);
        // Exercise the real sub-GUI close. This headless part has no sub-GUI, so opening stops before packet dispatch.
        terminal.setLocator((GuiHostLocator) Proxy.newProxyInstance(GuiHostLocator.class.getClassLoader(),
            new Class<?>[]{GuiHostLocator.class}, (_, _, _) -> terminal.target));
        terminal.startTemporaryPseudoCrafting(fills, List.of(new GenericStack(AEItemKey.of(Items.GOLDEN_APPLE), 1)));
        assertNotSame(terminal, fixture.player.openContainer);
        assertEquals(2, matrix.getStackInSlot(0).getCount());
        assertSame(Items.GOLD_INGOT, matrix.getStackInSlot(1).getItem());
    }

    @Test
    void ordinaryTerminalCloseStillClearsTheGridAfterAnAbortedOpen() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        fixture.prepareDelivery();
        fixture.terminal.setClearGridOnClose(true);
        var matrix = fixture.terminal.getCraftingMatrix();
        matrix.setItemDirect(0, new ItemStack(Items.APPLE, 2));
        fixture.terminal.startTemporaryPseudoCrafting(fills, List.of(new GenericStack(AEItemKey.of(Items.GOLDEN_APPLE), 1)));
        assertSame(fixture.terminal, fixture.player.openContainer);
        fixture.terminal.onContainerClosed(fixture.player);
        assertTrue(matrix.getStackInSlot(0).isEmpty());
    }

    @Test
    void returningToTheTerminalBeforeAbandonCheckCannotWithdrawUnorderedMaterials() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.useFills();
        fixture.prepareDelivery();
        fixture.close();
        fixture.player.openContainer = fixture.terminal;
        fixture.updateFills();
        assertEquals(1, fixture.inventory.getAmount(0));
        assertTrue(fixture.terminal.getCraftingMatrix().getStackInSlot(0).isEmpty());
        assertTrue(fixture.terminal.getPendingGridFills().isEmpty());
        drain(fixture.player);
        assertNull(PendingGridFills.getOrder(fixture.player));
    }

    @Test
    void deliveryWaitsForTheSubmissionReceiptAndRetiresTheCompletedOrder() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.useFills();
        fixture.prepareDelivery();
        var order = fixture.container.getPendingFillsOrder();
        try (var submission = PendingGridFills.beginSubmission(order)) {
            fixture.updateFills();
            assertEquals(1, fixture.inventory.getAmount(0));
            submission.complete(true);
        }
        fixture.updateFills();
        assertEquals(0, fixture.inventory.getAmount(0));
        assertSame(Items.APPLE, fixture.terminal.getCraftingMatrix().getStackInSlot(0).getItem());
        assertNull(PendingGridFills.getOrder(fixture.player));
    }

    @Test
    void closingInsideSuccessfulSubmissionKeepsOnlyTheBoundOrder() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        fixture.onSubmit = () -> {
            fixture.close();
            fixture.player.openContainer = fixture.terminal;
        };
        fixture.container.startJob();
        drain(fixture.player);
        assertSame(fills, PendingGridFills.get(fixture.player));
        assertEquals(0, fixture.returns);
        fixture.player.openContainer = ContainerConstants.EMPTY_CONTAINER;
        PendingGridFills.scheduleInterrupt(fixture.player);
        drain(fixture.player);
        assertNull(PendingGridFills.get(fixture.player));
    }

    @Test
    void closingInsideRejectedSubmissionDropsTheUnsubmittedOrder() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.useFills();
        fixture.error = CraftingSubmitErrorCode.CPU_BUSY;
        fixture.onSubmit = fixture::close;
        fixture.container.startJob();
        drain(fixture.player);
        assertNull(PendingGridFills.get(fixture.player));
    }

    @Test
    void closingBeforeAnUnknownOrFatalReceiptRetainsTheOriginalOrder() throws Exception {
        for (boolean fatal : new boolean[]{false, true}) {
            var fixture = new SubmissionFixture();
            var fills = fixture.useFills();
            fixture.onSubmit = () -> {
                fixture.close();
                fixture.player.openContainer = fixture.terminal;
                if (fatal) throw new OutOfMemoryError("unknown fatal outcome");
                throw new IllegalStateException("unknown outcome");
            };
            if (fatal) assertThrows(OutOfMemoryError.class, fixture.container::startJob);
            else fixture.container.startJob();
            drain(fixture.player);
            assertSame(fills, PendingGridFills.get(fixture.player));
        }
    }

    @Test
    void staleCleanupAndReceiptCannotAffectAReplacementEvenWithTheSameList() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        var original = fixture.container.getPendingFillsOrder();
        fixture.onSubmit = () -> {
            fixture.close();
            PendingGridFills.scheduleInterrupt(fixture.player);
            PendingGridFills.set(fixture.player, fills, fixture.terminal, fixture.current[0]);
        };
        fixture.container.startJob();
        drain(fixture.player);
        assertSame(fills, PendingGridFills.get(fixture.player));
        assertNotSame(original, PendingGridFills.getOrder(fixture.player));
        // The old accepted receipt must not mark the replacement as submitted.
        PendingGridFills.scheduleAbandonCheck(fixture.player);
        drain(fixture.player);
        assertNull(PendingGridFills.get(fixture.player));
    }

    @Test
    void aLaterRejectionCannotEraseAPreviousAcceptedOrUnknownReceipt() throws Exception {
        for (boolean accepted : new boolean[]{true, false}) {
            var fixture = new SubmissionFixture();
            var fills = fixture.useFills();
            var order = fixture.container.getPendingFillsOrder();
            try (var first = PendingGridFills.beginSubmission(order)) {
                if (accepted) first.complete(true);
            }
            try (var next = PendingGridFills.beginSubmission(order)) {
                next.complete(false);
                next.complete(false);
            }
            PendingGridFills.scheduleAbandonCheck(fixture.player, order);
            drain(fixture.player);
            assertSame(fills, PendingGridFills.get(fixture.player));
        }
    }

    @Test
    void previewAndForcedSubmissionKeepTheDestinationOfAMissingMaterial() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        fixture.container.calculationPlayer = fixture.player;
        var target = new GenericStack(fills.getFirst().what(), 1);
        var output = new GenericStack(AEItemKey.of(Items.GOLDEN_APPLE), 1);
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, List.of(target), List.of(output));
        var provider = new TemporaryPseudoCraftingProvider(new AEProcessingPattern(AEItemKey.of(encoded)));
        var missing = new KeyCounter();
        missing.add(target.what(), 1);
        var child = new CraftingPlan(target, 8, true, false, new KeyCounter(), new KeyCounter(), missing, 0,
            new Object2LongOpenHashMap<>(), null, List.of(), null, new CraftingAttemptMetrics(), null);
        var batch = BatchCraftingPlan.combine(output, List.of(child), List.of(provider));
        var publish = ContainerCraftConfirm.class.getDeclaredMethod("publishCalculation", ICraftingPlan.class,
            Object.class, IGrid.class);
        publish.setAccessible(true);
        assertEquals(true, publish.invoke(fixture.container, batch,
            get(fixture.container, "calculationGeneration"), fixture.original));
        assertEquals(1, fills.size());
        fixture.container.startJob(true);
        assertEquals(1, fixture.submissions);
        assertTrue(fixture.forcedSubmission);
        assertSame(fills, PendingGridFills.get(fixture.player));
        assertEquals(1, fills.size());
    }

    @Test
    void closingWithoutStartingStillAbandonsTheUnsubmittedOrder() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.useFills();
        fixture.close();
        drain(fixture.player);
        assertNull(PendingGridFills.get(fixture.player));
    }

    @Test
    void missingPreviewIsSubmittedOnlyWhenForced() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.simulation = true;
        fixture.missing.add(AEItemKey.of(Items.APPLE), 3);
        fixture.container.startJob();
        assertEquals(0, fixture.submissions);
        assertNull(get(fixture.container, "submittedGeneration"));
        fixture.container.startJob(true);
        assertEquals(1, fixture.submissions);
        assertTrue(fixture.forcedSubmission);
        assertEquals(1, fixture.returns);
    }

    @Test
    void aMissingPreviewKeepsABusyMergeTargetInTheCpuSelection() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.simulation = true;
        fixture.missing.add(AEItemKey.of(Items.APPLE), 3);
        set(fixture.container, "plan", new CraftingPlanSummary(46, true, List.of()));
        set(fixture.container, "cachedMergeableCpuResult", fixture.container.getResult());
        set(fixture.container, "cachedMergeableCpus", new Reference2BooleanOpenHashMap<>());
        var cpu = (ICraftingCPU) Proxy.newProxyInstance(ICraftingCPU.class.getClassLoader(),
            new Class<?>[]{ICraftingCPU.class}, (_, method, _) -> switch (method.getName()) {
                case "getSelectionMode" -> CpuSelectionMode.ANY;
                case "getAvailableStorage" -> 1024L;
                case "isBusy", "canMergeJob" -> true;
                default -> throw new AssertionError(method.getName());
            });
        var matches = ContainerCraftConfirm.class.getDeclaredMethod("cpuMatches", ICraftingCPU.class);
        matches.setAccessible(true);
        assertEquals(true, matches.invoke(fixture.container, cpu));
    }

    @Test
    void pureSimulationCannotBeForcedWithoutMissingIngredients() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.simulation = true;
        fixture.container.startJob(true);
        assertEquals(0, fixture.submissions);
        assertEquals(0, fixture.returns);
        assertNull(get(fixture.container, "submittedGeneration"));
    }

    @Test
    void submissionReentryAndRepeatedClickCannotSubmitTheSameGenerationTwice() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.onSubmit = fixture.container::startJob;
        fixture.container.startJob();
        fixture.container.startJob();
        assertEquals(1, fixture.submissions);
        assertEquals(1, fixture.returns);
        assertSame(get(fixture.container, "calculationGeneration"), get(fixture.container, "submittedGeneration"));
    }

    @Test
    void submissionCallbackCannotOverwriteOrNavigateAReplacementPlan() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.onSubmit = fixture::replace;
        fixture.container.startJob();
        fixture.assertReplacement();
        assertEquals(0, fixture.returns);
        fixture.onSubmit = null;
        fixture.container.startJob();
        assertEquals(2, fixture.submissions);
        assertEquals(1, fixture.returns);
    }

    @Test
    void successGetterCancellationDoesNotChangeTheNewView() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.onSuccess = fixture::replace;
        fixture.container.startJob();
        fixture.assertReplacement();
        assertEquals(0, fixture.returns);
        assertEquals(1, fixture.submissions);
    }

    @Test
    void failedReceiptCallbacksDoNotReadFurtherOrPublishIntoANewPlan() throws Exception {
        for (boolean atCode : new boolean[]{true, false}) {
            var fixture = new SubmissionFixture();
            fixture.error = CraftingSubmitErrorCode.CPU_BUSY;
            if (atCode) fixture.onError = fixture::replace;
            else fixture.onDetail = fixture::replace;
            fixture.container.startJob();
            fixture.assertReplacement();
            assertEquals(atCode ? 0 : 1, fixture.detailReads);
            assertEquals(0, fixture.returns);
        }
    }

    @Test
    void confirmedRejectionPublishesAFixedReceiptAndAllowsRetry() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.error = CraftingSubmitErrorCode.CPU_BUSY;
        fixture.container.startJob();
        var receipt = fixture.container.submitError.result();
        int reads = fixture.errorReads;
        fixture.error = CraftingSubmitErrorCode.CPU_OFFLINE;
        assertEquals(CraftingSubmitErrorCode.CPU_BUSY, receipt.errorCode());
        assertEquals(reads, fixture.errorReads);
        assertTrue(fixture.container.isValidContainer());
        fixture.error = null;
        fixture.container.startJob();
        assertEquals(2, fixture.submissions);
        assertEquals(1, fixture.returns);
    }

    @Test
    void submitOrSuccessGetterFailureBlocksReplayAndClosesOnlyTheCurrentView() throws Exception {
        for (boolean atSubmit : new boolean[]{true, false}) {
            var fixture = new SubmissionFixture();
            Runnable fail = () -> {
                throw new IllegalStateException("outcome unavailable");
            };
            if (atSubmit) fixture.onSubmit = fail;
            else fixture.onSuccess = fail;
            fixture.container.startJob();
            assertFalse(fixture.container.isValidContainer());
            for (int i = 0; i < 50; i++) fixture.container.startJob();
            assertEquals(1, fixture.submissions);
            assertEquals(0, fixture.returns);
        }
    }

    @Test
    void unknownReceiptAfterReplacementDoesNotInvalidateTheReplacement() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.onSubmit = () -> {
            fixture.replace();
            throw new IllegalStateException("old outcome unavailable");
        };
        fixture.container.startJob();
        fixture.assertReplacement();
        assertEquals(0, fixture.returns);
    }

    @Test
    void navigationAndFailureMetadataCallbacksCannotChangeNewStateAfterTheyReturn() throws Exception {
        for (boolean success : new boolean[]{true, false}) {
            var fixture = new SubmissionFixture();
            if (success) fixture.container.onPlayerRead = fixture::replace;
            else {
                fixture.error = CraftingSubmitErrorCode.CPU_BUSY;
                fixture.onOutput = fixture::replace;
            }
            fixture.container.startJob();
            fixture.assertReplacement();
            assertEquals(0, fixture.returns);
        }
    }

    @Test
    void sourceSwitchAfterSubmitCannotNavigateOrDisableTheOldView() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.onSubmit = () -> fixture.current[0] = grid();
        fixture.container.startJob();
        assertEquals(0, fixture.returns);
        assertTrue(fixture.container.isAutoStart());
    }

    @Test
    void fatalSubmitErrorPropagatesAndStillBlocksReplayOfTheAttemptedGeneration() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.onSubmit = () -> {
            throw new OutOfMemoryError("fatal submit fixture");
        };
        assertThrows(OutOfMemoryError.class, fixture.container::startJob);
        assertEquals(false, get(fixture.container, "submitting"));
        fixture.container.startJob();
        assertEquals(1, fixture.submissions);
    }

    @Test
    void oldConnectionCannotReadClearOrOverwriteANewerConnectionWithTheSameUuid() throws Exception {
        var old = new SubmissionFixture();
        var oldFills = old.useFills();
        PendingGridFills.scheduleInterrupt(old.player);
        var next = new SubmissionFixture();
        next.player.id = old.player.id;
        var newFills = next.useFills();
        assertNull(PendingGridFills.get(old.player));
        var field = PlayerState.class.getDeclaredField("INSTANCE");
        field.setAccessible(true);
        ((PlayerState) field.get(null)).onPlayerLoggedOut(
            new net.minecraftforge.fml.common.gameevent.PlayerEvent.PlayerLoggedOutEvent(old.player));
        PendingGridFills.clear(old.player);
        PendingGridFills.set(old.player, oldFills);
        drain(old.player);
        assertSame(newFills, PendingGridFills.get(next.player));
    }

    @Test
    void anotherDestinationOrGridCannotBorrowAnOrderFromTheSamePlayer() throws Exception {
        for (boolean changeGrid : new boolean[]{false, true}) {
            var fixture = new SubmissionFixture();
            fixture.useFills();
            if (changeGrid) fixture.current[0] = grid();
            else fixture.terminal.target = new Object();
            assertNull(PendingGridFills.getOrderForHost(fixture.player,
                fixture.terminal.target, fixture.current[0]));
            assertNull(PendingGridFills.get(fixture.player, fixture.terminal, fixture.current[0]));
            assertNull(PendingGridFills.get(fixture.player));
        }
    }

    @Test
    void terminalIdentityCallbackCannotRemoveTheReplacementOrder() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        var previous = fixture.container.getPendingFillsOrder();
        fixture.terminal.onTargetRead = () -> {
            fixture.terminal.target = new Object();
            PendingGridFills.set(fixture.player, fills, fixture.terminal, fixture.current[0]);
        };
        assertNull(PendingGridFills.get(fixture.player, fixture.terminal, fixture.current[0]));
        assertNotSame(previous, PendingGridFills.getOrder(fixture.player));
        assertSame(fills, PendingGridFills.get(fixture.player, fixture.terminal, fixture.current[0]));
    }

    @Test
    void outerRegistrationCannotOverwriteAnOrderInstalledByItsIdentityGetter() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        var replacement = new ArrayList<>(fills);
        fixture.terminal.onTargetRead = () -> PendingGridFills.set(
            fixture.player, replacement, fixture.terminal, fixture.current[0]);
        PendingGridFills.set(fixture.player, fills, fixture.terminal, fixture.current[0]);
        assertSame(replacement, PendingGridFills.get(fixture.player));
    }

    @Test
    void legacyRegistrationRequiresATerminalAndBindsItsActualDestination() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        PendingGridFills.clear(fixture.player);
        fixture.player.openContainer = ContainerConstants.EMPTY_CONTAINER;
        PendingGridFills.set(fixture.player, fills);
        assertNull(PendingGridFills.get(fixture.player));
        fixture.player.openContainer = fixture.terminal;
        PendingGridFills.set(fixture.player, fills);
        assertSame(fills, PendingGridFills.get(fixture.player));
        fixture.terminal.target = new Object();
        assertNull(PendingGridFills.get(fixture.player, fixture.terminal, fixture.current[0]));
    }

    @Test
    void differentTerminalAtDeferredCleanupEndsTheOldSessionEvenAfterSuccess() throws Exception {
        var fixture = new SubmissionFixture();
        fixture.useFills();
        fixture.container.startJob();
        var other = allocate(HeadlessTerminal.class);
        other.target = new Object();
        other.node = fixture.terminal.node;
        fixture.player.openContainer = other;
        PendingGridFills.scheduleAbandonCheck(fixture.player, fixture.container.getPendingFillsOrder());
        drain(fixture.player);
        assertNull(PendingGridFills.get(fixture.player));
    }

    @Test
    void dimensionRespawnAndCloneBoundariesInvalidateThePreviousOrders() throws Exception {
        var field = PlayerState.class.getDeclaredField("INSTANCE");
        field.setAccessible(true);
        var state = (PlayerState) field.get(null);
        var dimension = new SubmissionFixture();
        dimension.useFills();
        var oldWorld = dimension.player.world;
        dimension.player.world = allocate(WorldServer.class);
        state.onPlayerChangedDimension(new net.minecraftforge.fml.common.gameevent.PlayerEvent
            .PlayerChangedDimensionEvent(dimension.player, 0, 1));
        assertNull(PendingGridFills.get(dimension.player));
        // Release the test queue belonging to the original world as well.
        dimension.player.world = oldWorld;
        drain(dimension.player);
        var respawn = new SubmissionFixture();
        respawn.useFills();
        state.onPlayerRespawn(new net.minecraftforge.fml.common.gameevent.PlayerEvent
            .PlayerRespawnEvent(respawn.player, false));
        assertNull(PendingGridFills.get(respawn.player));
        var original = new SubmissionFixture();
        original.useFills();
        var clone = new SubmissionFixture();
        clone.player.id = original.player.id;
        clone.player.world = original.player.world;
        state.onPlayerClone(new net.minecraftforge.event.entity.player.PlayerEvent
            .Clone(clone.player, original.player, true));
        assertNull(PendingGridFills.get(original.player));
        assertNull(PendingGridFills.get(clone.player));
        PendingGridFills.playerLeft(clone.player);
    }

    @Test
    void worldUnloadAndServerShutdownCloseAdmissionBeforeOldActorsCanPublish() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        PendingGridFills.clearWorld(fixture.player.world);
        assertNull(PendingGridFills.get(fixture.player));
        PendingGridFills.set(fixture.player, fills, fixture.terminal, fixture.current[0]);
        assertNull(PendingGridFills.get(fixture.player));
        PendingGridFills.playerJoined(fixture.player);
        PendingGridFills.set(fixture.player, fills, fixture.terminal, fixture.current[0]);
        assertSame(fills, PendingGridFills.get(fixture.player));
        try {
            PendingGridFills.shutdown();
            PendingGridFills.playerJoined(fixture.player);
            PendingGridFills.set(fixture.player, fills, fixture.terminal, fixture.current[0]);
            assertNull(PendingGridFills.get(fixture.player));
            PendingGridFills.startSession();
            PendingGridFills.set(fixture.player, fills, fixture.terminal, fixture.current[0]);
            assertNull(PendingGridFills.get(fixture.player));
            PendingGridFills.playerJoined(fixture.player);
            PendingGridFills.set(fixture.player, fills, fixture.terminal, fixture.current[0]);
            assertSame(fills, PendingGridFills.get(fixture.player));
        } finally {
            PendingGridFills.startSession();
        }
    }

    @Test
    void recreatedWirelessHostKeepsTheStackDestinationButAReplacementStackDoesNot() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        var host = allocate(StackHost.class);
        host.stack = new ItemStack(Items.APPLE);
        fixture.terminal.target = host;
        PendingGridFills.set(fixture.player, fills, fixture.terminal, fixture.current[0]);
        var reopened = allocate(StackHost.class);
        reopened.stack = host.stack;
        fixture.terminal.target = reopened;
        assertSame(fills, PendingGridFills.get(fixture.player, fixture.terminal, fixture.current[0]));
        reopened.stack = reopened.stack.copy();
        assertNull(PendingGridFills.get(fixture.player, fixture.terminal, fixture.current[0]));
    }

    @Test
    void cancellationDetachesAllWorkAndContinuesAfterOrdinaryCallbackFailure() throws Exception {
        var container = container();
        var replacement = new CompletableFuture<ICraftingPlan>();
        var calls = new AtomicInteger();
        var first = new CompletableFuture<ICraftingPlan>() {
            @Override
            public boolean cancel(boolean interrupt) {
                assertTrue(interrupt);
                assertNull(CraftConfirmCalculationCancellationTest.get(container, "job"));
                assertNull(CraftConfirmCalculationCancellationTest.get(container, "batchTargets"));
                assertNull(CraftConfirmCalculationCancellationTest.get(container, "batchMainProvider"));
                calls.incrementAndGet();
                set(container, "job", replacement);
                throw new IllegalStateException("cancel fixture");
            }
        };
        set(container, "job", first);
        set(container, "batchTargets", List.of());
        cancel(container);
        assertEquals(1, calls.get());
        assertSame(replacement, get(container, "job"));
        assertFalse(replacement.isCancelled());
    }

    @Test
    void failedStartupDoesNotPublishWork() throws Exception {
        var container = container();
        var expected = new IllegalStateException("startup failed");
        var actual = assertThrows(IllegalStateException.class, () -> start(container, () -> {
            throw expected;
        }));
        assertSame(expected, actual);
        assertNull(get(container, "job"));
        assertNull(get(container, "batchTargets"));
    }

    @Test
    void batchReplanStartsOneNewCalculationAndCancelsThePreviousWholeBatch() throws Exception {
        for (var mode : BatchCraftingRequest.Mode.values()) checkBatchReplan(mode);
    }

    private void checkBatchReplan(BatchCraftingRequest.Mode mode) throws Exception {
        var container = allocate(HeadlessConfirm.class);
        container.calculationPlayer = allocate(ProbePlayer.class);
        container.calculationPlayer.world = allocate(WorldServer.class);
        var targets = List.of(new GenericStack(AEItemKey.of(Items.APPLE), 1),
            new GenericStack(AEItemKey.of(Items.GOLD_INGOT), 8));
        var output = new GenericStack(AEItemKey.of(Items.GOLDEN_APPLE), 1);
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, targets, List.of(output));
        var provider = new TemporaryPseudoCraftingProvider(new AEProcessingPattern(AEItemKey.of(encoded)));
        var jobs = new ObjectArrayList<CompletableFuture<ICraftingPlan>>();
        var service = (ICraftingService) Proxy.newProxyInstance(ICraftingService.class.getClassLoader(),
            new Class<?>[]{ICraftingService.class}, (_, method, arguments) -> {
                assertEquals("beginCraftingCalculation", method.getName());
                assertSame(container.calculationPlayer.world, arguments[0]);
                var request = (BatchCraftingRequest) arguments[1];
                assertEquals(mode, request.mode());
                var root = request.getAdditionalPatterns().getFirst();
                assertEquals(2, root.getInputs().length);
                assertEquals(List.of(provider), request.getAdditionalProviders());
                assertSame(root.getPrimaryOutput().what(), arguments[2]);
                assertEquals(1L, arguments[3]);
                assertSame(CalculationStrategy.REPORT_MISSING_ITEMS, arguments[4]);
                var future = new CompletableFuture<ICraftingPlan>();
                jobs.add(future);
                return future;
            });
        var grid = (IGrid) Proxy.newProxyInstance(IGrid.class.getClassLoader(), new Class<?>[]{IGrid.class},
            (_, method, _) -> method.getName().equals("getCraftingService") ? service : null);
        attachGrid(container, grid);
        var method = ContainerCraftConfirm.class.getDeclaredMethod("planBatchJob", List.class,
            TemporaryPseudoCraftingProvider.class, BatchCraftingRequest.Mode.class);
        method.setAccessible(true);
        assertEquals(true, method.invoke(container, targets, provider, mode));
        assertEquals(1, jobs.size());
        assertSame(jobs.getFirst(), get(container, "job"));
        assertEquals(output.what(), container.getWhatToCraft());
        container.replan();
        assertEquals(2, jobs.size());
        assertTrue(jobs.getFirst().isCancelled());
        assertSame(jobs.getLast(), get(container, "job"));
        assertFalse(jobs.getLast().isCancelled());
        cancel(container);
        assertTrue(jobs.getLast().isCancelled());
        assertNull(get(container, "job"));
        assertNull(get(container, "batchTargets"));
        assertNull(get(container, "batchMainProvider"));
    }

    @Test
    void cancellationInsideGetDiscardsOldResultAndPreservesReplacement() throws Exception {
        var container = container();
        var replacement = new CompletableFuture<ICraftingPlan>();
        var returned = plan();
        var future = new CompletableFuture<ICraftingPlan>() {
            @Override
            public ICraftingPlan get() {
                try {
                    CraftConfirmCalculationCancellationTest.cancel(container);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                set(container, "job", replacement);
                return returned;
            }
        };
        future.complete(returned);
        set(container, "job", future);
        assertNull(read(container, future));
        assertSame(replacement, get(container, "job"));
        assertNull(get(container, "result"));
    }

    @Test
    void cancellationInsideDoneCheckStopsBeforeGet() throws Exception {
        var container = container();
        var calls = new AtomicInteger();
        var future = new CompletableFuture<ICraftingPlan>() {
            @Override
            public boolean isDone() {
                try {
                    CraftConfirmCalculationCancellationTest.cancel(container);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                return true;
            }

            @Override
            public ICraftingPlan get() {
                calls.incrementAndGet();
                return plan();
            }
        };
        set(container, "job", future);
        assertNull(read(container, future));
        assertEquals(0, calls.get());
    }

    @Test
    void singleStartupAfterCancellationDiscardsReturnedFuture() throws Exception {
        var container = container();
        var returned = new CompletableFuture<ICraftingPlan>();
        var replacement = new CompletableFuture<ICraftingPlan>();
        assertFalse(start(container, () -> {
            try {
                CraftConfirmCalculationCancellationTest.cancel(container);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
            set(container, "job", replacement);
            return returned;
        }));
        assertTrue(returned.isCancelled());
        assertSame(replacement, get(container, "job"));
        assertFalse(replacement.isCancelled());
    }

    @Test
    void pollingReturnsTheCompletedPlanWithoutWaitingOnIncompleteWork() throws Exception {
        var container = container();
        var result = plan();
        var pending = new CompletableFuture<ICraftingPlan>();
        assertNull(read(container, pending));
        pending.complete(result);
        assertSame(result, read(container, pending));
    }

    @Test
    void reentrantCancellationPreventsOuterBeginFromClearingNewPlan() throws Exception {
        var container = container();
        var replacement = new CompletableFuture<ICraftingPlan>();
        var latest = plan();
        var first = new CompletableFuture<ICraftingPlan>() {
            @Override
            public boolean cancel(boolean interrupt) {
                try {
                    CraftConfirmCalculationCancellationTest.cancel(container);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                set(container, "job", replacement);
                set(container, "result", latest);
                return super.cancel(interrupt);
            }
        };
        set(container, "job", first);
        var method = ContainerCraftConfirm.class.getDeclaredMethod("beginPlan");
        method.setAccessible(true);
        assertNull(method.invoke(container));
        assertSame(replacement, get(container, "job"));
        assertSame(latest, get(container, "result"));
    }

    @Test
    void calculationSourceMustMatchBothBoundAndCurrentGrid() throws Exception {
        var container = container();
        container.setValidContainer(true);
        var original = grid();
        var other = grid();
        var current = new IGrid[]{original};
        var node = (IGridNode) Proxy.newProxyInstance(
            IGridNode.class.getClassLoader(), new Class<?>[]{IGridNode.class},
            (proxy, method, args) -> method.getName().equals("grid") ? current[0] : null);
        var part = Proxy.newProxyInstance(IPart.class.getClassLoader(),
            new Class<?>[]{IPart.class, IActionHost.class},
            (proxy, method, args) -> method.getName().equals("getActionableNode") ? node : null);
        var host = AEBaseContainer.class.getDeclaredField("partHost");
        host.setAccessible(true);
        host.set(container, part);
        var generation = new Object();
        set(container, "calculationGeneration", generation);
        set(container, "calculationGrid", original);
        var method = ContainerCraftConfirm.class.getDeclaredMethod("isCalculationCurrent", Object.class,
            IGrid.class);
        method.setAccessible(true);
        assertEquals(true, method.invoke(container, generation, original));
        current[0] = other;
        assertEquals(false, method.invoke(container, generation, original));
        assertEquals(false, method.invoke(container, generation, other));
        current[0] = original;
        container.setValidContainer(false);
        assertEquals(false, method.invoke(container, generation, original));
    }

    @Test
    void sourceInvalidationClearsPublishedStateAndReleasesOwnedCalculation() throws Exception {
        var container = container();
        var future = new CompletableFuture<ICraftingPlan>();
        set(container, "job", future);
        set(container, "result", plan());
        set(container, "calculationGrid", grid());
        container.setValidContainer(true);
        var method = ContainerCraftConfirm.class.getDeclaredMethod("invalidateCalculationSource");
        method.setAccessible(true);
        method.invoke(container);
        assertTrue(future.isCancelled());
        assertNull(get(container, "job"));
        assertNull(get(container, "result"));
        assertNull(get(container, "calculationGrid"));
        assertFalse(container.isValidContainer());
    }

    @Test
    void treeRoundTripKeepsOriginalGridAndAdoptsMatchingFuture() throws Exception {
        var fixture = new SubmissionFixture();
        var fills = fixture.useFills();
        var order = fixture.container.getPendingFillsOrder();
        var confirm = container();
        var source = fixture.original;
        attachGrid(confirm, source);
        var completed = plan();
        set(confirm, "calculationGrid", source);
        set(confirm, "result", completed);
        set(confirm, "pendingFillsOrder", order);
        assertSame(source, confirm.getResultGrid());
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var tree = (ContainerCraftingTree) ((Unsafe) field.get(null)).allocateInstance(ContainerCraftingTree.class);
        var future = CompletableFuture.completedFuture(completed);
        tree.setJob(future, confirm.getResultGrid(), confirm.getPendingFillsOrder());
        PendingGridFills.set(fixture.player, fills);
        var receiving = container();
        attachGrid(receiving, source);
        set(receiving, "pendingFillsOrder", PendingGridFills.getOrder(fixture.player));
        receiving.setJob(tree.getJob(), tree.getCalculationGrid(), tree.getPendingFillsOrder());
        assertSame(future, get(receiving, "job"));
        assertSame(source, get(receiving, "calculationGrid"));
        assertSame(order, receiving.getPendingFillsOrder());
        assertFalse(future.isCancelled());
    }

    @Test
    void treeFutureCannotBeReboundToDifferentReceivingGrid() throws Exception {
        var receiving = container();
        attachGrid(receiving, grid());
        var oldFuture = new CompletableFuture<ICraftingPlan>();
        receiving.setJob(oldFuture, grid());
        assertTrue(oldFuture.isCancelled());
        assertNull(get(receiving, "job"));
        assertNull(get(receiving, "calculationGrid"));
        assertFalse(receiving.isValidContainer());
    }

    private static final class ProbePlayer extends EntityPlayerMP {
        private UUID id;

        private ProbePlayer() {
            super(null, null, null, null);
        }

        @Override
        public UUID getUniqueID() {
            return this.id;
        }
    }

    private static final class HeadlessConfirm extends ContainerCraftConfirm {
        private InventoryPlayer inventory;
        private EntityPlayer calculationPlayer;
        private Runnable onPlayerRead;

        private HeadlessConfirm() {
            super(null, null);
        }

        @Override
        public boolean isClientSide() {
            return false;
        }

        @Override
        public InventoryPlayer getPlayerInventory() {
            return this.inventory;
        }

        @Override
        public EntityPlayer getPlayer() {
            if (this.onPlayerRead != null) this.onPlayerRead.run();
            return this.calculationPlayer;
        }
    }

    private static final class SubmissionFixture {
        private final HeadlessConfirm container;
        private final ProbePlayer player;
        private final IGrid[] current = new IGrid[1];
        private final IGrid original;
        private final ContainerCraftConfirm.SyncableSubmitResult newError =
            new ContainerCraftConfirm.SyncableSubmitResult(CraftingSubmitResult.CPU_OFFLINE);
        private final KeyCounter missing = new KeyCounter();
        private HeadlessTerminal terminal;
        private GenericStackInv inventory;
        private CompositeStorage network;
        private Runnable onSubmit, onSuccess, onError, onDetail, onOutput;
        private CraftingSubmitErrorCode error;
        private int submissions, returns, errorReads, detailReads;
        private boolean simulation, forcedSubmission;
        private ICraftingPlan replacement;

        SubmissionFixture() throws Exception {
            container = allocate(HeadlessConfirm.class);
            player = allocate(ProbePlayer.class);
            player.id = UUID.randomUUID();
            container.inventory = new InventoryPlayer(player);
            player.inventory = container.inventory;
            var service = (ICraftingService) Proxy.newProxyInstance(
                ICraftingService.class.getClassLoader(),
                new Class<?>[]{ICraftingService.class}, (_, method, arguments) -> {
                    if (method.getName().equals("getCraftingCpuStateChangeTick")) return 1L;
                    if (method.getName().equals("canMergeJob")) return false;
                    if (!method.getName().equals("submitJob")) throw new AssertionError(method.getName());
                    submissions++;
                    forcedSubmission = (boolean) arguments[5];
                    if (onSubmit != null) onSubmit.run();
                    return new ICraftingSubmitResult() {
                        public boolean successful() {
                            if (onSuccess != null) onSuccess.run();
                            return error == null;
                        }

                        public CraftingSubmitErrorCode errorCode() {
                            errorReads++;
                            if (onError != null) onError.run();
                            return error;
                        }

                        public Object errorDetail() {
                            detailReads++;
                            if (onDetail != null) onDetail.run();
                            return null;
                        }

                        public ICraftingLink link() {
                            return null;
                        }
                    };
                });
            var storage = (IStorageService) Proxy.newProxyInstance(IStorageService.class.getClassLoader(),
                new Class<?>[]{IStorageService.class}, (_, method, _) -> {
                    if (method.getName().equals("getCachedInventory")) return new KeyCounter();
                    if (method.getName().equals("getInventory")) return network;
                    throw new AssertionError(method.getName());
                });
            original = (IGrid) Proxy.newProxyInstance(
                IGrid.class.getClassLoader(), new Class<?>[]{IGrid.class}, (_, method, _) -> switch (method.getName()) {
                    case "getCraftingService" -> service;
                    case "getStorageService" -> storage;
                    default -> null;
                });
            current[0] = original;
            var node = (IGridNode) Proxy.newProxyInstance(
                IGridNode.class.getClassLoader(), new Class<?>[]{IGridNode.class},
                (_, method, _) -> method.getName().equals("grid") ? current[0] : null);
            var part = Proxy.newProxyInstance(IPart.class.getClassLoader(),
                new Class<?>[]{IPart.class, IActionHost.class},
                (_, method, _) -> method.getName().equals("getActionableNode") ? node : null);
            var host = AEBaseContainer.class.getDeclaredField("partHost");
            host.setAccessible(true);
            host.set(container, part);
            set(container, "host", Proxy.newProxyInstance(
                ISubGuiHost.class.getClassLoader(), new Class<?>[]{ISubGuiHost.class},
                (_, method, _) -> {
                    if (method.getName().equals("returnToMainContainer")) returns++;
                    return null;
                }));
            set(container, "calculationGeneration", new Object());
            set(container, "calculationGrid", original);
            set(container, "result", newPlan());
            container.setValidContainer(true);
            container.setAutoStart(true);
        }

        private List<ICraftingGridContainer.GridFill> useFills() throws Exception {
            player.world = allocate(WorldServer.class);
            fillPlayers.add(player);
            PendingGridFills.playerJoined(player);
            terminal = allocate(HeadlessTerminal.class);
            terminal.player = player;
            terminal.target = container.getTarget();
            terminal.node = (IGridNode) Proxy.newProxyInstance(
                IGridNode.class.getClassLoader(), new Class<?>[]{IGridNode.class},
                (_, method, _) -> method.getName().equals("grid") ? current[0] : null);
            player.openContainer = terminal;
            var fills = new ArrayList<ICraftingGridContainer.GridFill>();
            fills.add(new ICraftingGridContainer.GridFill(0,
                AEItemKey.of(Items.APPLE), 1));
            PendingGridFills.set(player, fills, terminal, current[0]);
            set(container, "pendingFillsOrder", PendingGridFills.getOrder(player));
            return fills;
        }

        private void prepareDelivery() throws Exception {
            var field = ContainerCraftingTerm.class.getDeclaredField("craftingGrid");
            field.setAccessible(true);
            field.set(terminal, new AppEngInternalInventory(9));
            terminal.setLinkStatus(ILinkStatus.ofConnected());
            inventory = new GenericStackInv(null, 1);
            var key = AEItemKey.of(Items.APPLE);
            inventory.setCapacity(key.getType(), 64);
            inventory.setStack(0, new GenericStack(key, 1));
            network = new CompositeStorage(Map.of(key.getType(), inventory));
        }

        private void updateFills() throws Exception {
            var update = ContainerCraftingTerm.class.getDeclaredMethod("updatePendingGridFills");
            update.setAccessible(true);
            update.invoke(terminal);
        }

        private void close() {
            container.onContainerClosed(player);
            player.openContainer = ContainerConstants.EMPTY_CONTAINER;
        }

        private ICraftingPlan newPlan() {
            var output = new GenericStack(AEItemKey.of(Items.APPLE), 1);
            return (ICraftingPlan) Proxy.newProxyInstance(ICraftingPlan.class.getClassLoader(),
                new Class<?>[]{ICraftingPlan.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "simulation" -> simulation;
                    case "missingItems" -> missing;
                    case "finalOutput" -> {
                        if (onOutput != null) onOutput.run();
                        yield output;
                    }
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new AssertionError(method.getName());
                });
        }

        private void replace() {
            try {
                cancel(container);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
            replacement = newPlan();
            set(container, "result", replacement);
            set(container, "calculationGrid", original);
            container.setAutoStart(true);
            container.setValidContainer(true);
            container.submitError = newError;
        }

        private void assertReplacement() {
            assertSame(replacement, container.getResult());
            assertTrue(container.isAutoStart());
            assertTrue(container.isValidContainer());
            assertSame(newError, container.submitError);
        }
    }

    private static final class HeadlessTerminal extends ContainerCraftingTerm {
        private ProbePlayer player;
        private Object target;
        private IGridNode node;
        private Runnable onTargetRead;

        private HeadlessTerminal() {
            super(null, null);
        }

        @Override
        public EntityPlayer getPlayer() {
            return this.player;
        }

        @Override
        public InventoryPlayer getPlayerInventory() {
            return this.player.inventory;
        }

        @Override
        public IEnergySource getEnergySource() {
            return (amount, mode, multiplier) -> amount;
        }

        @Override
        public IActionSource getActionSource() {
            return IActionSource.empty();
        }

        @Override
        protected int transferStackToContainer(ItemStack stack) {
            return stack.getCount();
        }

        @Override
        public void onCraftMatrixChanged(IInventory inventory) {
        }

        @Override
        public Object getTarget() {
            var callback = this.onTargetRead;
            this.onTargetRead = null;
            if (callback != null) callback.run();
            return this.target;
        }

        @Override
        public IGridNode getGridNode() {
            return this.node;
        }
    }

    private static final class StackHost extends ItemGuiHost<Item> {
        private ItemStack stack;

        private StackHost() {
            super(null, null, null);
        }

        @Override
        public ItemStack getItemStack() {
            return this.stack;
        }
    }
}
