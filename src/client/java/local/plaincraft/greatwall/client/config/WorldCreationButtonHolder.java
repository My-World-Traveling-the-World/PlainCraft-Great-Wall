package local.plaincraft.greatwall.client.config;

import net.minecraft.client.gui.components.Button;

/**
 * 在创建按钮的页签注入点与定位按钮的界面注入点之间传递按钮引用。
 * 承载类位于模组普通包中，供两个注入类共同访问。
 */
public final class WorldCreationButtonHolder {
    private static volatile Button button;

    private WorldCreationButtonHolder() {
    }

    public static void set(Button value) { button = value; }

    /** 最近一次创建世界界面的按钮，尚未创建时为 {@code null}。 */
    public static Button get() { return button; }
}
