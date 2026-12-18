package local.plaincraft.greatwall.terrain;

/** 只看群系路径中的完整词。模组名含 ocean 或 seasonal 中的 sea 都不能触发海岸收口。 */
public enum WaterBiome {
    LAND, INLAND, OCEAN;

    public static WaterBiome from(String key) {
        if (key == null) return LAND;
        var kind = LAND;
        int from = key.indexOf(':') + 1;
        for (int i = from; i <= key.length(); i++) {
            if (i < key.length() && "/_.-".indexOf(key.charAt(i)) < 0) continue;
            switch (key.substring(from, i)) {
                case "beach", "shore" -> { return LAND; }
                case "river", "rivers", "lake", "lakes" -> { return INLAND; }
                case "ocean", "oceans", "sea", "seas" -> kind = OCEAN;
            }
            from = i + 1;
        }
        return kind;
    }
}
