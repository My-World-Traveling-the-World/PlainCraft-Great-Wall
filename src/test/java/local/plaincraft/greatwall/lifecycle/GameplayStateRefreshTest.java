package local.plaincraft.greatwall.lifecycle;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.persistence.DurableLog;
import local.plaincraft.greatwall.persistence.HistoryJournal;
import local.plaincraft.greatwall.persistence.HistoryTypes;
import local.plaincraft.greatwall.persistence.WallWorldState;
import local.plaincraft.greatwall.persistence.WorldManifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 异步提交成功后，由服务端刻刷新派生状态；重复刻不重复标记存档。 */
class GameplayStateRefreshTest {
    @Test void committedHistoryBecomesDirtyOnlyWhenTheServerRefreshesIt(@TempDir Path root) throws Exception {
        String hash = "a".repeat(64);
        var identity = new WorldManifest(root.resolve("manifest")).authorize(false, 17, hash, hash);
        var io = Executors.newSingleThreadExecutor();
        var journal = new HistoryJournal(root, identity.instance(), io);
        try {
            journal.open().toCompletableFuture().get(30, TimeUnit.SECONDS);
            var state = new WallWorldState(journal.state());
            var gameplay = new GameplayServices(journal, null, null, null, null, null,
                    null, null, null, null, null, state);
            gameplay.refreshState();
            assertFalse(state.isDirty());
            journal.append(new DurableLog.Entry("beacon/" + hash + "/1", HistoryTypes.Kind.BEACON_CREDIT.name(),
                    1, Map.of("wallId", hash, "ordinal", "1", "pitY", "64")))
                    .toCompletableFuture().get(30, TimeUnit.SECONDS);
            assertEquals(0, state.snapshot().beaconCount());
            assertFalse(state.isDirty(), "日志线程不能直接改服务端 SavedData");
            gameplay.refreshState();
            assertEquals(journal.state(), state.snapshot());
            assertEquals(1, state.snapshot().beaconCount());
            assertTrue(state.isDirty());
            state.setDirty(false);
            gameplay.refreshState();
            assertFalse(state.isDirty());
            journal.checkpoint().toCompletableFuture().get(30, TimeUnit.SECONDS);
            gameplay.refreshState();
            assertEquals(journal.state(), state.snapshot());
            assertTrue(state.isDirty(), "检查点头更新也须进入派生状态");
        } finally {
            journal.close();
            assertTrue(io.awaitTermination(30, TimeUnit.SECONDS));
        }
    }
}
