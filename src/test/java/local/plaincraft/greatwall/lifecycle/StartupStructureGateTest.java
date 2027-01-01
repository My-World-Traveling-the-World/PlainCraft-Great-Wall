package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class StartupStructureGateTest {
    @Test
    void successfulEmptyScanInstallsBeforeOpening() {
        var gate = new StartupStructureGate();
        var installed = new AtomicReference<List<String>>();
        assertTrue(gate.complete(List.<String>of(), null, boxes -> {
            assertFalse(gate.ready());
            installed.set(boxes);
        }, failure -> fail(failure)));
        assertEquals(List.of(), installed.get());
        assertTrue(gate.ready());
    }

    @Test
    void failedOrCancelledScanCannotInstallOrReopenWithALateResult() {
        for (var error : List.of(new IllegalStateException("scan"), new CancellationException("close"))) {
            var gate = new StartupStructureGate();
            var reported = new AtomicReference<Throwable>();
            // 传入部分结果，证明有故障时即便扫描已经找到结构也不得发布。
            assertFalse(gate.complete(List.of("partial"), error, boxes -> fail("安装了失败结果"), reported::set));
            assertSame(error, reported.get());
            assertFalse(gate.complete(List.of("late"), null, boxes -> fail("失败后仍安装"), failure -> fail(failure)));
            assertFalse(gate.ready());
        }
    }

    @Test
    void indexInstallationFailureKeepsGateClosed() {
        var gate = new StartupStructureGate();
        var error = new IllegalArgumentException("index");
        var reported = new AtomicReference<Throwable>();
        assertFalse(gate.complete(List.of("house"), null, boxes -> { throw error; }, reported::set));
        assertSame(error, reported.get());
        assertFalse(gate.ready());
    }

    @Test
    void abortedStartupReleasesThePlannerBeforeTheFirstTick() throws Exception {
        var source = Files.readString(Path.of("src/main/java/local/plaincraft/greatwall/lifecycle/ProductionSession.java"));
        int start = source.indexOf("void abortStartup() {");
        String abort = source.substring(start, source.indexOf("void fail(Throwable error)", start));
        int release = abort.indexOf("startupSamples.close();");
        assertTrue(release >= 0 && abort.indexOf("bootstrap.close();") > release,
                "中止时先阻止精采交接，再关闭持有定时器及通道的启动器");
    }

    @Test
    void productionBulkCallsShareTheGate() throws Exception {
        var source = Files.readString(Path.of("src/main/java/local/plaincraft/greatwall/lifecycle/ProductionSession.java"));
        // 组件行为测试不启动 Minecraft；另守住两条生命周期通知不得绕回直接调用。
        assertEquals(1, source.lines().filter(line -> line.contains(".afterRoadBulk();")).count());
        assertTrue(source.contains("if (!structureGate.ready() || !state.containsKey(\"startup-cache-ready\") || rejected())"));
        int cache = source.indexOf("planner.setFineSampleCache(cache);");
        int bulk = source.indexOf("startBulkPrewarm(planner, \"sample-cache-installed\");", cache);
        int sample = source.indexOf("planner.requireFineSamples(Priority.PLAYER_PREFETCH)", bulk);
        assertTrue(cache >= 0 && bulk > cache && sample > bulk, "先安装缓存，再开放批量规划和精采");
        assertTrue(source.contains("boolean installed = structureGate.complete(structures, error,"));
    }
}
