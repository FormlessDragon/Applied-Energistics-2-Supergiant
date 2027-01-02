package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.crafting.ICraftingSimulationRequester;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.KeyCounter;
import ae2.core.AELog;
import ae2.me.helpers.MachineSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static ae2.api.networking.crafting.CalculationStrategy.REPORT_MISSING_ITEMS;
import static ae2.crafting.CraftingTestNetwork.crafts;
import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingRequesterTest {
    @Test
    void displayReadsSharedProviderOnTheOwnerOnceWhenOpened() throws Exception {
        var net = new CraftingTestNetwork();
        var child = net.pattern("part", of("raw", 1), of("part", 1));
        var root = net.pattern("device", of("part", 1), of("device", 1));
        net.removePattern(child);
        net.removePattern(root);
        net.store("raw", 1);
        var owner = Thread.currentThread();
        var provider = new ICraftingProvider() {
            int reads;

            @Override
            public List<IPatternDetails> getAvailablePatterns() {
                return List.of(child, root);
            }

            @Override
            public PatternContainerGroup getTerminalGroup() {
                assertSame(owner, Thread.currentThread());
                reads++;
                return PatternContainerGroup.nothing();
            }

            @Override
            public boolean pushPattern(IPatternDetails pattern, KeyCounter[] inputs, int multiplier) {
                return false;
            }

            @Override
            public boolean isBusy() {
                return false;
            }
        };
        net.calculation(key("device"), 1).craftingService.addGlobalCraftingProvider(provider);
        var plan = (CraftingPlanDisplaySource) net.plan("device", 1);
        assertEquals(0, provider.reads);
        var tree = plan.requestDisplayTree().get(10, TimeUnit.SECONDS);
        assertEquals(List.of(PatternContainerGroup.nothing()), tree.inputs().getFirst().machines());
        assertSame(tree, plan.requestDisplayTree().join());
        assertEquals(1, provider.reads);
    }

    @Test
    void returningIngredientExpandsThroughTheSubmittingGridEvenWhenTheBridgeIsOwnerOnly() {
        var net = new CraftingTestNetwork();
        net.container("full", "empty");
        var child = net.pattern("empty container", of("full", 1), of("part", 1));
        var root = net.pattern("assemble", of("part", 2), of("controller", 1));
        net.store("full", 2);
        var owner = Thread.currentThread();
        var original = AELog.isCraftingLogEnabled();
        try {
            AELog.setCraftingLogEnabled(true);
            var ordinary = net.plan("controller", 1);
            var graph = net.cachedGraph("controller");
            assertTrue(graph.getTopology().isCondensed());
            ICraftingSimulationRequester remote = () -> new MachineSource(() -> {
                assertSame(owner, Thread.currentThread(), "Worker attempted to resolve a live bridge");
                return null;
            });
            for (int i = 0; i < 2; i++) {
                var plan = net.plan(remote, key("controller"), 1, REPORT_MISSING_ITEMS);
                assertTrue(plan.missingItems().isEmpty());
                assertEquals(ordinary.bytes(), plan.bytes());
                assertEquals(1, crafts(plan, root));
                assertEquals(2, crafts(plan, child));
                if (i == 0) {
                    assertSame(graph, net.cachedGraph("controller"));
                    net.pattern("unrelated", of("stone", 1), of("brick", 1));
                }
            }
        } finally {
            AELog.setCraftingLogEnabled(original);
        }
    }

    @Test
    void requestSpecificPatternsAreReadOnTheOwnerAndNeverSharedThroughTheGridGraph() {
        var net = new CraftingTestNetwork();
        var extra = net.pattern("extra", of("part", 1), of("target", 1));
        net.removePattern(extra);
        net.store("part", 1);
        var owner = Thread.currentThread();
        var source = new ICraftingSimulationRequester() {
            @Override
            public IActionSource getActionSource() {
                return null;
            }

            @Override
            public List<IPatternDetails> getAdditionalPatterns() {
                assertSame(owner, Thread.currentThread());
                return List.of(extra);
            }
        };
        assertEquals(1, net.plan("target", 1).missingItems().get(key("target")));
        var plan = net.plan(source, key("target"), 1, REPORT_MISSING_ITEMS);
        assertTrue(plan.missingItems().isEmpty());
        assertEquals(1, crafts(plan, extra));
        assertEquals(1, net.plan("target", 1).missingItems().get(key("target")));
    }
}
