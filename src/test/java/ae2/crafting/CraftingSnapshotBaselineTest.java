package ae2.crafting;

import ae2.api.networking.crafting.CalculationStrategy;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CraftingSnapshotBaselineTest extends CraftingPlanningTestSupport {
    @Test
    void acceptsEqualOrLowerCostsAndRejectsEachRegression() throws Exception {
        var fixture = new CraftingSnapshotDatasetTest();
        var dataset = new JsonParser().parse("""
            {
              "stock": [{"id":"test:raw","meta":0,"count":1}],
              "root": {"id":"test:out","meta":0,"count":1},
              "patterns": [{
                "priority":0,
                "inputs":[{"id":"test:raw","meta":0,"count":2}],
                "outputs":[{"id":"test:out","meta":0,"count":1}]
              }]
            }
            """).getAsJsonObject();
        var net = fixture.loadFixture(dataset);
        var plan = net.plan(fixture.keyFor(dataset.getAsJsonObject("root")), 1,
            CalculationStrategy.REPORT_MISSING_ITEMS);
        var baseline = new JsonParser().parse("""
            {
              "finalOutput":{"id":"test:out","meta":0,"count":1},
              "usedItems":[{"id":"test:raw","meta":0,"count":1}],
              "missingItems":[{"id":"test:raw","meta":0,"count":1}],
              "emittedItems":[], "taskCount":1, "totalCrafts":"1"
            }
            """).getAsJsonObject();
        assertDoesNotThrow(() -> CraftingSnapshotBaseline.assertNotWorse(plan, fixture, baseline));
        var worseReference = copy(baseline);
        worseReference.addProperty("taskCount", 2);
        worseReference.addProperty("totalCrafts", "2");
        worseReference.getAsJsonArray("missingItems").get(0).getAsJsonObject().addProperty("count", 2);
        assertDoesNotThrow(() -> CraftingSnapshotBaseline.assertNotWorse(plan, fixture, worseReference));
        for (var metric : new String[]{"usedItems", "missingItems", "taskCount", "totalCrafts", "finalOutput"}) {
            var betterReference = copy(baseline);
            if (metric.equals("taskCount") || metric.equals("totalCrafts")) betterReference.addProperty(metric, 0);
            else if (metric.equals("finalOutput")) betterReference.getAsJsonObject(metric).addProperty("count", 2);
            else betterReference.getAsJsonArray(metric).get(0).getAsJsonObject().addProperty("count", 0);
            assertThrows(AssertionError.class,
                () -> CraftingSnapshotBaseline.assertNotWorse(plan, fixture, betterReference), metric);
        }
        var differentMaterial = copy(baseline);
        differentMaterial.getAsJsonArray("usedItems").get(0).getAsJsonObject().addProperty("id", "test:other");
        assertThrows(AssertionError.class,
            () -> CraftingSnapshotBaseline.assertNotWorse(plan, fixture, differentMaterial));
    }

    @Test
    void revisedStockAllowancesAreKeySpecificAndCannotRelaxShortages() throws Exception {
        var fixture = new CraftingSnapshotDatasetTest();
        var dataset = new JsonParser().parse("""
            {
              "stock":[{"id":"test:raw","meta":0,"count":2}],
              "root":{"id":"test:out","meta":0,"count":1},
              "patterns":[{"priority":0,"inputs":[{"id":"test:raw","meta":0,"count":2}],
                "outputs":[{"id":"test:out","meta":0,"count":1}]}]
            }
            """).getAsJsonObject();
        var net = fixture.loadFixture(dataset);
        var plan = net.plan(fixture.keyFor(dataset.getAsJsonObject("root")), 1,
            CalculationStrategy.REPORT_MISSING_ITEMS);
        var limits = new JsonParser().parse("""
            {
              "finalOutput":{"id":"test:out","meta":0,"count":1},
              "original":{"usedItems":[], "missingItems":[{"id":"test:other","meta":0,"count":1}], "emittedItems":[]},
              "usedItems":[{"id":"test:raw","meta":0,"before":0,"count":2}],
              "missingItems":[{"id":"test:other","meta":0,"before":1,"count":0}],
              "taskCount":1, "totalCrafts":"1"
            }
            """).getAsJsonObject();
        assertDoesNotThrow(() -> CraftingSnapshotBaseline.assertNotWorse(plan, fixture, limits));
        for (String field : new String[]{"before", "count", "id", "shortage"}) {
            var invalid = copy(limits);
            var row = invalid.getAsJsonArray("usedItems").get(0).getAsJsonObject();
            switch (field) {
                case "before" -> row.addProperty("before", 1);
                case "count" -> row.addProperty("count", 1);
                case "id" -> row.addProperty("id", "test:other");
                case "shortage" -> invalid.getAsJsonArray("missingItems").get(0).getAsJsonObject().addProperty("count", 2);
            }
            assertThrows(AssertionError.class,
                () -> CraftingSnapshotBaseline.assertNotWorse(plan, fixture, invalid), field);
        }
    }

    private static JsonObject copy(JsonObject value) {
        return new JsonParser().parse(value.toString()).getAsJsonObject();
    }
}
