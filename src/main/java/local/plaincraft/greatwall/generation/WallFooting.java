package local.plaincraft.greatwall.generation;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.component.ImportedWallPorts;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.IntentKind;
import local.plaincraft.greatwall.model.WallTypes.Part;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import local.plaincraft.greatwall.model.WallTypes.VoxelIntent;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** 冻结标高下的实际地表可能更低。仅从已落地的底板或地基向下找承重面。 */
final class WallFooting {
    /** 算法 22 首次允许施工按实地向下延长地基，旧档仍按其原计划续建。 */
    static boolean enabled(ServerLevel level) {
        var services = WorldServices.find(level.getServer());
        return services != null && services.productionFixture() && !services.recipeRejected()
                && WallRecipeRules.shoreRouting(services.recipe().config());
    }

    static final class Profile {
        private final VoxelIntent[] lowest = new VoxelIntent[256];
        private final Map<SiteId, Integer> decks = new HashMap<>();

        void include(int index, VoxelIntent voxel) {
            // 最低意图也可能是保留、水或门洞。不能跳过这些意图再从上面的拱顶向下填。
            if (lowest[index] == null || voxel.pos().y() < lowest[index].pos().y()) lowest[index] = voxel;
            if (voxel.kind() == IntentKind.SOLID && voxel.part() == Part.FLOOR
                    && voxel.walkable() && voxel.component().kind().building()) {
                // 关城的低层跨券铺板也标作 FLOOR，只有高处的贯通马道对应模板接口。
                decks.merge(voxel.component(), voxel.pos().y(), Math::max);
            }
        }

        void publishDecks(Map<SiteId, Integer> published) {
            decks.forEach((site, y) -> published.merge(site, y, Math::max));
        }

        private boolean supports(VoxelIntent voxel, StructurePlacementGuard structures) {
            if (voxel.kind() != IntentKind.SOLID) return false;
            if (voxel.part() == Part.FOUNDATION) return true;
            var site = voxel.component();
            if (site.kind() == SiteKind.WALL)
                return voxel.required() && (voxel.part() == Part.CORE || voxel.part() == Part.FLOOR);
            if (!site.kind().building() || voxel.part() != Part.CORE) return false;
            // 整列没有预填层时只认模板全局底层。孤立檐角和水关孔顶也可能是本块最低的实物。
            Integer deck = structures == null ? null : structures.buildingDeck(site);
            if (deck == null) deck = decks.get(site);
            if (deck == null) return false;
            int feet = ImportedWallPorts.of(ImportedSiteGeometry.asset(site)).getFirst().feet().y();
            return voxel.pos().y() == deck + 1 - feet;
        }
    }

    private final Profile profile;
    private final ChunkKey owner;
    private final StructurePlacementGuard structures;
    private final SanctuaryAvoidance sanctuaries;
    private final Predicate<Point3i> changed;
    private final Set<Point3i> additions = new HashSet<>();
    private int index, y;
    private BlockState anchor, material;
    private boolean filling;

    WallFooting(Profile profile, ChunkKey owner, StructurePlacementGuard structures,
            SanctuaryAvoidance sanctuaries, Predicate<Point3i> changed) {
        this.profile = profile;
        this.owner = owner;
        this.structures = structures;
        this.sanctuaries = sanctuaries;
        this.changed = changed;
    }

    /** 先探到底，再由下向上逐格回填。中途失败时，重试可直接从已接地的部分往上续。 */
    boolean advance(PublishedPlanPainter.World<BlockState> world, BooleanSupplier shouldYield) {
        while (index < profile.lowest.length) {
            if (shouldYield.getAsBoolean()) return false;
            var voxel = profile.lowest[index];
            if (anchor == null) {
                if (voxel == null || !profile.supports(voxel, structures) || !allowed(world, voxel.pos())) {
                    index++;
                    continue;
                }
                y = voxel.pos().y() - 1;
            }
            if (!world.validHeight(y) || !step(world, voxel)) {
                index++;
                anchor = null;
                material = null;
                filling = false;
            }
        }
        return true;
    }

    /** 每刻归并一次实际成功落块的位置，暂停及失败退出也要保留本批已接地的部分。 */
    void publish(java.util.function.Consumer<Set<Point3i>> save) {
        if (additions.isEmpty()) return;
        save.accept(additions);
        additions.clear();
    }

    private boolean allowed(PublishedPlanPainter.World<BlockState> world, Point3i base) {
        return base.x() >> 4 == owner.x() && base.z() >> 4 == owner.z()
                && world.validHeight(base.y()) && !sanctuaries.contains(base.x(), base.z());
    }

    /** 每步只推进一格；遇到实地、保护或界外后结束本列。 */
    private boolean step(PublishedPlanPainter.World<BlockState> world, VoxelIntent voxel) {
        var base = voxel.pos();
        var p = new Point3i(base.x(), y, base.z());
        var state = world.read(p);
        if (changed.test(p) || BlockCatalog.protectedForFooting(state)) return false;
        if (filling) {
            // 跨刻时只写仍为空隙且下方已有支撑的格子，实体、玩家修改和已变动的墙脚都保留。
            if (!gap(state) || changed.test(base) || world.read(base) != anchor
                    || !bearing(world.read(new Point3i(base.x(), y - 1, base.z())))) return false;
            if (!world.write(p, material) || world.read(p) != material)
                throw new IllegalStateException("长城地基回读不一致: " + p);
            additions.add(p);
            y++;
            return y < base.y();
        }
        if (!gap(state)) {
            if (anchor == null || !bearing(state)) return false;
            filling = true;
            y++;
            return true;
        }
        if (anchor == null) {
            anchor = world.resolve(voxel.state());
            if (changed.test(base) || world.read(base) != anchor || !usable(anchor)) return false;
            material = anchor.is(Blocks.STONE_BRICK_SLAB) ? Blocks.STONE_BRICKS.defaultBlockState() : anchor;
        }
        y--;
        return true;
    }

    private static boolean gap(BlockState state) {
        return state.isAir() || state.is(Blocks.WATER) || state.is(Blocks.BUBBLE_COLUMN)
                || state.is(Blocks.SEAGRASS) || state.is(Blocks.TALL_SEAGRASS)
                || state.is(Blocks.KELP) || state.is(Blocks.KELP_PLANT)
                || state.is(Blocks.TALL_GRASS) || state.is(Blocks.LARGE_FERN)
                || WallLandscaping.sprouts(state);
    }

    private static boolean usable(BlockState state) {
        return !BlockCatalog.protectedForFooting(state) && state.getFluidState().isEmpty()
                && (state.is(Blocks.STONE_BRICK_SLAB) || bearing(state));
    }

    private static boolean bearing(BlockState state) {
        return !state.hasBlockEntity() && state.getFluidState().isEmpty() && !state.is(BlockTags.LEAVES)
                && (state.is(Blocks.MUD) || state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.UP));
    }
}
