package local.plaincraft.greatwall.component;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallTypes.Frame;
import local.plaincraft.greatwall.model.WallTypes.Point2q;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.ProbeKind;
import local.plaincraft.greatwall.model.WallTypes.ProbeResult;
import org.junit.jupiter.api.Test;

/** 验证入口检查的拒绝结果包含可定位原因，并区分解析夹具与正式地形证据。 */
class GroundEntranceContractDiagnosticsTest {
    private static ProbeResult supported(int groundTopY) {
        return new ProbeResult(ProbeKind.SUPPORTED, groundTopY,
                java.util.OptionalInt.empty(), java.util.OptionalInt.empty(), 0, "0".repeat(64));
    }

    private static Frame frame(int walkY) {
        return new Frame(new Point2q(0, 0), 1 << 30, 0, walkY, false);
    }

    private static GroundEntranceContract.Evidence evidence(Map<Point3i, ProbeResult> supports) {
        return GroundEntranceContract.Evidence.analytic(supports);
    }

    private static Map<Point3i, ProbeResult> flatSupports(Frame frame, GroundEntranceContract.Corridor corridor) {
        var supports = new HashMap<Point3i, ProbeResult>();
        for (var point : GroundEntranceContract.columns(frame, corridor)) {
            supports.put(point, supported(frame.walkY() - 20));
        }
        return supports;
    }

    @Test
    void aMissingSupportIsReportedWithItsCoordinates() {
        GroundEntranceContract.clearRejection();
        var supports = new HashMap<Point3i, ProbeResult>();
        // 支撑表为空时，首个走廊列应报告证据缺失。
        var result = GroundEntranceContract.inspect(frame(120), GroundEntranceContract.Corridor.fort(),
                supports, evidence(supports));

        assertTrue(result.isEmpty(), "an empty support table cannot admit an entrance");
        String reason = GroundEntranceContract.lastRejectionReason();
        assertNotNull(reason, "a refusal must record why; otherwise the log cannot distinguish causes");
        assertTrue(reason.contains("column-invalid"), "the reason must name the failing test: " + reason);
    }

    @Test
    void anOutOfRangeLowerBoundIsReportedWithTheNumbers() {
        GroundEntranceContract.clearRejection();
        var supports = new HashMap<Point3i, ProbeResult>();
        // 所有列均有支撑，但地面高于入口，无法满足入口底面高度范围。
        //
        // 支撑键使用 Point3i(x, frame.walkY(), z)，与入口检查的查询坐标一致。
        int walkY = 120;
        for (int x = -32; x <= 32; x++) {
            for (int z = -32; z <= 32; z++) {
                supports.put(new Point3i(x, walkY, z), supported(200));
            }
        }
        var result = GroundEntranceContract.inspect(frame(walkY), GroundEntranceContract.Corridor.fort(),
                supports, evidence(supports));

        assertTrue(result.isEmpty(), "ground above the walkway cannot be admitted");
        String reason = GroundEntranceContract.lastRejectionReason();
        assertNotNull(reason, "a refusal must record why");
        // 允许不同检查分支先拒绝此夹具，结果必须说明具体失败条件。
        assertTrue(reason.contains("column-invalid") || reason.contains("lower-out-of-range")
                        || reason.contains("floor-blocked"),
                "the reason must name the failing test: " + reason);
        assertTrue(reason.contains("walkY=" + walkY), "the reason must include the walk height: " + reason);
        // 拒因应包含原始地形高度，便于核对偏差。
        assertTrue(reason.contains("groundTopY=200"),
                "the reason must include the probe that failed: " + reason);
    }

    @Test
    void aCompleteFlatEntranceIsAdmittedWithoutARejectionReason() {
        GroundEntranceContract.clearRejection();
        var frame = frame(120);
        var corridor = GroundEntranceContract.Corridor.fort();
        var supports = flatSupports(frame, corridor);
        var result = GroundEntranceContract.inspect(frame, corridor, supports, evidence(supports));

        assertTrue(result.isPresent(), GroundEntranceContract::lastRejectionReason);
        var certificate = result.orElseThrow();
        assertEquals(100, certificate.lowerFeetY());
        assertEquals(4, certificate.approaches().size(), "堡垒端面四列均应取得独立入口证据");
        assertNull(GroundEntranceContract.lastRejectionReason());
    }

    @Test
    void aSuccessfulInspectionClearsAnyEarlierReason() {
        GroundEntranceContract.clearRejection();
        var frame = frame(120);
        var corridor = GroundEntranceContract.Corridor.fort();
        var empty = new HashMap<Point3i, ProbeResult>();
        assertTrue(GroundEntranceContract.inspect(frame, corridor, empty, evidence(empty)).isEmpty());
        assertNotNull(GroundEntranceContract.lastRejectionReason(), "先确认入口失败已记录拒因");

        var supports = flatSupports(frame, corridor);
        var result = GroundEntranceContract.inspect(frame, corridor, supports, evidence(supports));
        assertTrue(result.isPresent(), GroundEntranceContract::lastRejectionReason);
        assertNull(GroundEntranceContract.lastRejectionReason(), "成功认证应自动清除同线程先前的拒因");
    }

    @Test
    void aCorridorRequiresAnExteriorFaceAndPositiveWidth() {
        // 走廊必须包含正宽度和外部门面。
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new GroundEntranceContract.Corridor(0, 0, 0, 10, 3,
                        java.util.List.of(GroundEntranceContract.Face.MIN_Z)));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new GroundEntranceContract.Corridor(0, 0, 10, 10, 3, java.util.List.of()));
    }

    @Test
    void theAnalyticEvidenceSourceIsLabelledAsSuch() {
        var supports = new HashMap<Point3i, ProbeResult>();
        supports.put(new Point3i(0, 120, 0), supported(120));
        var evidence = evidence(supports);
        // 解析证据应保留自身来源标记。
        assertTrue(evidence.source() == GroundEntranceContract.Source.ANALYTIC_FIXTURE,
                "analytic evidence must identify itself so it cannot be mistaken for a durable proof");
        assertNotNull(evidence.bounds());
    }

    /** 验证探测列可作为入口检查的证据视图。 */
    @Test
    void probeColumnViewIsUsableAsEvidence() {
        var probe = supported(120);
        SurfaceProbe.ColumnView view = new GroundEntranceContract.ClearSkyColumn(probe);
        assertNotNull(view.state(probe.groundTopY()));
    }
}
