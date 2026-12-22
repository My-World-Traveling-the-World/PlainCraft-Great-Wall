package local.plaincraft.greatwall.component;

import local.plaincraft.greatwall.model.WallTypes.*;

/** 编译完整的不可变构件，归属区块裁切由后续流程处理。 */
public interface ComponentTemplate {
    Bounds localBounds(ComponentInput input);
    ComponentVoxels compile(ComponentInput input);
}
