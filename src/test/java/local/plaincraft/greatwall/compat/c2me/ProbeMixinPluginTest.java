package local.plaincraft.greatwall.compat.c2me;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class ProbeMixinPluginTest {
    @Test void productionSkipsInternalC2meHooksBeforeLoaderLookup() {
        assertEquals(List.of(), new ProbeMixinPlugin().getMixins());
    }

    @Test void laboratoryHooksStillRequireTheVerifiedVersion() {
        assertEquals(List.of("C2meGateMixin", "C2meFeatureSkipMixin"),
                ProbeMixinPlugin.probeMixins("0.4.0-alpha.0.27+1.21.1"));
        assertThrows(IllegalStateException.class, () -> ProbeMixinPlugin.probeMixins("0.4.0-alpha.0.28+1.21.1"));
    }
}
