package local.plaincraft.greatwall.planning;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 实际调用枚举及正式编译入口，避免仅测日志却漏掉启动成功的错误结案。 */
class OwnerEnumerationFailureTest {
    private static final String H = PlanningFixtures.HASH;

    @Test void aLargeCompleteFootprintIsKeptInTheOwnerList() {
        var plan = oversizedFootprint();
        var coverage = new CoveragePlanner();
        var key = new CellKey(H, "minecraft:overworld", 0);
        var expected = coverage.prepareOwners(new PlanWindow(List.of(plan))).forCell(key);
        assertTrue(expected.size() > 256, "完整读取集合应越过旧数量门");
        var owners = PlanningOwnerIndex.prepare(new PlanWindow(List.of(plan)), H, "minecraft:overworld", coverage);
        var actual = owners.stream().filter(owner -> owner.cells().stream().anyMatch(cell -> cell.cell().equals(key)))
                .map(PlanningOwnerIndex.OwnerWork::owner).collect(java.util.stream.Collectors.toSet());
        assertEquals(new java.util.HashSet<>(expected), actual);
    }

    @Test void incompleteEnumerationNeverReturnsASuccessfulCompileReport() {
        var resolved = new AtomicInteger();
        var published = new AtomicInteger();
        var checks = new AtomicInteger();
        var stopped = new WallFailure(FailureCode.CLOSED, "枚举依赖期间会话已关闭");
        var compiler = new PlanningChunkCompiler(input -> {
            resolved.incrementAndGet();
            throw new AssertionError("枚举失败前不应开始编译");
        }, new ChunkPlanCompiler(), FineHeightIndex.of(List.of()), List.of());
        var failure = assertThrows(WallFailure.class, () -> compiler.compileIntoReport(
                new PlanWindow(List.of(oversizedFootprint())), H, "minecraft:overworld",
                null, ignored -> published.incrementAndGet(), () -> {
                    if (checks.incrementAndGet() == 4) throw stopped;
                }));
        assertSame(stopped, failure, "真实取消应传播到调用方，不能返回残缺的成功报告");
        assertEquals(4, checks.get(), "取消发生在归属枚举期间");
        assertEquals(0, resolved.get());
        assertEquals(0, published.get());
    }

    private static SegmentPlan oversizedFootprint() {
        var recipe = PlanningFixtures.recipe(1);
        var geometry = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        var first = new Station(0, new Point2q(128,128),84,0);
        var last = new Station(2048L*256,new Point2q(2048L*256+128,128),84,0);
        var sites = new java.util.ArrayList<SiteRecord>();
        // 同弧长分散构件形成超过 256 的完整读取集合。
        for(int i=0;i<32;i++) {
            var frame=new Frame(new Point2q((i*100L)*256+128,128),1<<30,0,84,false);
            var id=new SiteId(recipe.wallId(),SiteKind.FORT,i);
            sites.add(new SiteRecord(id,128L*256,frame,new Bounds(i*100-50,0,-50,i*100+50,120,50),
                    SiteState.PLANNED,Optional.empty(),Optional.empty()));
        }
        return new SegmentPlan(geometry,PrefixSummaryIndex.origin(),
                new StationTable(List.of(first,last),List.of(),H),sites,H);
    }
}
