package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletionException;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;
import org.junit.jupiter.api.Test;

/** 可预期的选址耗尽只终止长城会话，程序和虚拟机错误仍交给原有致命通道。 */
class ProductionFailureClassificationTest {
    @Test
    void anExhaustedPlanningBudgetKeepsItsBusinessFailureClassification() {
        var problem = new WallFailure(FailureCode.BUDGET_EXHAUSTED, "选址已用完十五万列");
        var reason = ProductionSession.survivableReason(new CompletionException(problem));
        assertNotNull(reason);
        assertTrue(reason.contains("BUDGET_EXHAUSTED"));
        assertTrue(reason.contains(problem.getMessage()));
    }

    @Test
    void unexpectedRuntimeAndResourceFailuresRemainFatal() {
        assertNull(ProductionSession.survivableReason(new IllegalStateException("规划器程序错误")));
        assertNull(ProductionSession.survivableReason(
                new WallFailure(FailureCode.INVALID_RESOURCE, "模板损坏")));
    }

    @Test
    void aBusinessWrapperCannotHideAFatalError() {
        var fatal = new OutOfMemoryError("虚拟机故障反例");
        assertNull(ProductionSession.survivableReason(fatal));
        assertNull(ProductionSession.survivableReason(
                new WallFailure(FailureCode.ROOT_NOT_FOUND, "包装后的业务错误", fatal)));
    }
}
