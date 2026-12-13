package ae2.container.implementations;

import ae2.api.cellterminal.CellTerminalContentSnapshot;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.container.implementations.ContainerCellTerminal.PartitionWriteMode;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static ae2.container.implementations.ContainerCellTerminal.resolvePartitionAction;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CellTerminalPartitionEditTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void toggleRemovesEveryDuplicateOrUsesTheFirstFreeSlotWithoutChangingBaseline() {
        var apple = new GenericStack(AEItemKey.of(Items.APPLE), 7);
        var bread = new GenericStack(AEItemKey.of(Items.BREAD), 3);
        var baseline = Arrays.asList(null, apple, bread, apple);
        var content = CellTerminalContentSnapshot.empty();
        var removed = resolvePartitionAction(PartitionWriteMode.TOGGLE, baseline, 4, apple, -1, content, true);
        assertEquals(Arrays.asList(null, null, bread, null), removed);
        assertEquals(Arrays.asList(null, apple, bread, apple), baseline);
        var added = resolvePartitionAction(PartitionWriteMode.TOGGLE, removed, 4, apple, -1, content, true);
        assertEquals(Arrays.asList(apple, null, bread, null), added);
        var moved = resolvePartitionAction(PartitionWriteMode.ADD_AT, baseline, 4, apple, 0, content, true);
        assertEquals(added, moved);
        assertThrows(IllegalStateException.class, () -> resolvePartitionAction(
            PartitionWriteMode.ADD, List.of(bread), 1, apple, -1, content, true));
    }

    @Test
    void contentPartitionCountsDistinctKeysAndPreservesFirstAmounts() {
        var apple = new GenericStack(AEItemKey.of(Items.APPLE), 7);
        var bread = new GenericStack(AEItemKey.of(Items.BREAD), 3);
        var content = new CellTerminalContentSnapshot(List.of(apple, new GenericStack(apple.what(), 2), bread), "v1");
        var mode = PartitionWriteMode.SET_FROM_CONTENT;
        assertEquals(Arrays.asList(apple, bread, null),
            resolvePartitionAction(mode, List.of(), 3, null, -1, content, true));
        assertEquals(List.of(new GenericStack(apple.what(), 0), new GenericStack(bread.what(), 0)),
            resolvePartitionAction(mode, List.of(), 2, null, -1, content, false));
        assertThrows(IllegalStateException.class,
            () -> resolvePartitionAction(mode, List.of(), 1, null, -1, content, true));
    }
}
