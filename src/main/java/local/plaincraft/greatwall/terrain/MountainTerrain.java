package local.plaincraft.greatwall.terrain;

/** 原始群系只给选线提供偏好，未知群系仍按实测地形比较。 */
public final class MountainTerrain {
    private MountainTerrain() {}

    public static boolean exposed(String key) {
        if (key == null) return false;
        int start = key.indexOf(':') + 1;
        for (int i = start; i <= key.length(); i++) {
            if (i < key.length() && "/_.-".indexOf(key.charAt(i)) < 0) continue;
            switch (key.substring(start, i)) {
                case "peak", "peaks", "mountain", "mountains", "cliffs", "summit", "crags",
                        "ridge", "ridges", "slopes", "highlands" -> { return true; }
            }
            start = i + 1;
        }
        return false;
    }
}
