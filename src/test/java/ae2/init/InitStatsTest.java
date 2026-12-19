package ae2.init;

import net.minecraft.init.Bootstrap;
import net.minecraft.stats.StatList;
import net.minecraft.stats.StatisticsManagerServer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class InitStatsTest {
    @Test
    void loadsRecursiveNetworkingBeforeAnyStorageBusIsUsed() {
        Bootstrap.register();
        InitStats.init();
        var stat = StatList.getOneShotStat("stat.ae2.recursive_networking");
        assertNotNull(stat);
        var saved = new StatisticsManagerServer(null, null).parseJson("{\"stat.ae2.recursive_networking\":7}");
        assertEquals(7, saved.get(stat).getIntegerValue());
    }
}
