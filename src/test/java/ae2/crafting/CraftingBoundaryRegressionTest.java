package ae2.crafting;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertNull;

class CraftingBoundaryRegressionTest {
    @ParameterizedTest
    @ValueSource(ints = {83, 95, 166, 572, 838, 892, 1012, 1146})
    void localTransactionsEitherProduceExecutablePlansOrReportAPlanningFailure(int seed) {
        var fixture = CraftingCalculationFuzzTest.network(seed);
        try {
            var plan = fixture.net().plan(fixture.target(), fixture.amount());
            assertNull(CraftingTestNetwork.replay(plan), fixture.net().describe());
        } catch (CraftingCalculationFailure expected) {
            // These randomly generated networks need not be feasible. Internal transaction errors are not reports.
        }
    }
}
