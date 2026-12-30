package local.plaincraft.greatwall.generation;

import java.util.Arrays;
import java.util.function.BooleanSupplier;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.IntentKind;
import local.plaincraft.greatwall.model.WallTypes.Part;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.VoxelIntent;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;

/** 在真实屋檐和墙垛之上开天。按列检查接触净空的覆土，远处悬空山体留在原位。 */
final class WallClearance {
    private static final int EMPTY = Integer.MIN_VALUE;
    private static final int HEADROOM = 4;
    private static final int YARD = 4;
    private static final int ENTRANCE = 6;

    /** 与归属扫描共用一次体素遍历。模板内的空气、屋檐和墙脚都占地。 */
    static final class Outline {
        final WallFooting.Profile footings = new WallFooting.Profile();
        private final int[] tops = new int[256];
        private final int[] reserved = new int[256];
        private final boolean[] occupied = new boolean[256];
        private final int[] bases = new int[256];
        private final int[] yards = new int[256];
        private SiteId[] buildings;
        private final java.util.Map<SiteId, Integer> buildingBases = new java.util.HashMap<>();
        // 最高楼体 58 格。掩码仅用于楼体内部，超高相交列的重复位也会保留实物。
        private final long[] solids = new long[256];
        private int radius = 2;
        private int[][] borders;

        Outline() {
            Arrays.fill(tops, EMPTY);
            Arrays.fill(reserved, EMPTY);
            Arrays.fill(bases, Integer.MAX_VALUE);
        }

        void include(VoxelIntent voxel) {
            int index = (voxel.pos().z() & 15) * 16 + (voxel.pos().x() & 15);
            footings.include(index, voxel);
            occupied[index] = true;
            if (voxel.kind() == IntentKind.KEEP || voxel.kind() == IntentKind.FLUID)
                reserved[index] = Math.max(reserved[index], voxel.pos().y());
            if (voxel.kind() != IntentKind.OWNED_VOID) solids[index] |= 1L << voxel.pos().y();
            if (voxel.kind() == IntentKind.SOLID && voxel.part() != Part.FOUNDATION) {
                tops[index] = Math.max(tops[index], voxel.pos().y());
                boolean approach = voxel.part() == Part.STAIR || voxel.part() == Part.PARAPET;
                int reach = switch (voxel.component().kind()) {
                    case GATE, PASS -> ENTRANCE;
                    case FORT, BEACON, ENEMY_TOWER, SIGNAL, POST_HOUSE, OUTPOST, CAMP, COAST, SLUICE, BASTION, LODGE ->
                            approach ? ENTRANCE : YARD;
                    default -> 0;
                };
                if (reach != 0) {
                    // 外梯和护墙逐列定高。最低一级不能把整座楼的清障面一同拉到坡底。
                    if (!approach && voxel.pos().y() < bases[index]) {
                        if (buildings == null) buildings = new SiteId[256];
                        buildings[index] = voxel.component();
                        buildingBases.merge(voxel.component(), voxel.pos().y(), Math::min);
                    }
                    bases[index] = Math.min(bases[index], voxel.pos().y());
                    yards[index] = Math.max(yards[index], reach);
                    radius = Math.max(radius, reach);
                }
            }
        }

        private int base(int index) {
            return buildings != null && buildings[index] != null ? buildingBases.get(buildings[index]) : bases[index];
        }

        /** 邻块只需顶面、楼脚和场地半径。普通墙仍只传两格内的顶面。 */
        int[] edgeHeights() {
            int[] edge = null;
            for (int i = 0; i < tops.length; i++) {
                int x = i & 15, z = i >> 4;
                int d = Math.max(2, yards[i]);
                if (x >= d && x < 16 - d && z >= d && z < 16 - d || tops[i] <= reserved[i]) continue;
                if (edge == null) {
                    edge = new int[radius == 2 ? 256 : 768];
                    Arrays.fill(edge, 0, 256, EMPTY);
                }
                edge[i] = tops[i];
                if (yards[i] > 0) {
                    edge[256 + i] = base(i);
                    edge[512 + i] = yards[i];
                }
            }
            return edge;
        }

        void neighbors(int[][] borders) {
            this.borders = borders;
            if (borders != null) for (var edge : borders)
                if (edge != null && edge.length > 256) radius = ENTRANCE;
        }

        private int neighborFloor(int x, int z, int distance) {
            int index = (z & 15) * 16 + (x & 15);
            int base, top, reach;
            if (x >= 0 && x < 16 && z >= 0 && z < 16) {
                if (tops[index] <= reserved[index]) return EMPTY;
                base = base(index); top = tops[index]; reach = yards[index];
            } else {
                if (borders == null) return EMPTY;
                int[] edge = borders[4 + (z >> 4) * 3 + (x >> 4)];
                if (edge == null || edge[index] == EMPTY) return EMPTY;
                top = edge[index];
                base = edge.length > 256 ? edge[256 + index] : EMPTY;
                reach = edge.length > 256 ? edge[512 + index] : 0;
            }
            // 楼脚外两格留平地，再逐格接回山坡。只清障，不向低谷填高。
            if (distance <= reach) return base - 1 + Math.max(0, distance - 2);
            return distance <= 2 ? top + distance : EMPTY;
        }

        int floor(int index) {
            // 水门下层有水，水门屋顶上方仍需要净空。
            if (occupied[index]) return reserved[index] >= tops[index] ? EMPTY : tops[index];
            int x = index & 15, z = index >> 4;
            int floor = Integer.MAX_VALUE;
            // 邻块只提供已发布的轮廓，每次施工只写当前区块的地表。
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    int distance = Math.abs(dx) + Math.abs(dz);
                    if (distance > radius) continue;
                    int neighbor = neighborFloor(x + dx, z + dz, distance);
                    if (neighbor != EMPTY) floor = Math.min(floor, neighbor);
                }
            }
            return floor == Integer.MAX_VALUE ? EMPTY : floor;
        }
    }

    static StructurePlacementGuard published(ServerLevel level) {
        var services = WorldServices.find(level.getServer());
        return services != null && services.productionFixture() && !services.recipeRejected()
                ? services.structures() : null;
    }

    /** 墙边恰落在区块线时，邻侧可能没有任何实体计划。只在首次地形装饰时收坡。 */
    static void clearEmptyNeighbor(ServerLevel level, WorldGenLevel world, ChunkKey key) {
        var published = published(level);
        if (published == null || published.hasFootprint(key.x(), key.z())) return;
        var borders = published.bordersAround(key.x(), key.z());
        if (borders == null) return;
        var chunk = world.getChunk(key.x(), key.z());
        if (chunk instanceof LevelChunk || chunk.getAttached(TerrainMarkers.PRODUCTION) != null) return;
        var outline = new Outline();
        outline.neighbors(borders);
        new WallClearance(outline, key, chunk.getMaxBuildHeight(), WholeStructureRemoval.sanctuaries(level))
                .advance(chunk, () -> false);
    }

    enum Material { AIR, NATURAL, PROTECTED }
    interface Column {
        Material material(int x, int y, int z);
        void clear(int x, int y, int z);
    }

    private final Outline outline;
    private final SanctuaryAvoidance sanctuaries;
    private final boolean checkSanctuaries;
    private final int originX, originZ, ceiling;
    private int index, floor = EMPTY, nextY, top, interior;
    private boolean clearing;

    WallClearance(Outline outline, ChunkKey key, int ceiling) {
        this(outline, key, ceiling, SanctuaryAvoidance.none());
    }

    WallClearance(Outline outline, ChunkKey key, int ceiling, SanctuaryAvoidance sanctuaries) {
        this.outline = outline;
        this.originX = key.x() * 16;
        this.originZ = key.z() * 16;
        this.ceiling = ceiling;
        this.sanctuaries = sanctuaries;
        // 邻块只提供楼顶轮廓，清障始终写本块。跨刻恢复沿用同一次整块排除结果。
        this.checkSanctuaries = sanctuaries.intersects(originX, originZ, originX + 16, originZ + 16);
    }

    boolean advance(ChunkAccess chunk, BooleanSupplier shouldYield) {
        return advance(new Column() {
            private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            public Material material(int x, int y, int z) {
                var state = chunk.getBlockState(pos.set(x, y, z));
                if (state.isAir()) return Material.AIR;
                if (!BlockCatalog.removableOverburden(state)) return Material.PROTECTED;
                if (chunk instanceof LevelChunk loaded && OwnershipMutations.wasChanged(loaded, new Point3i(x, y, z)))
                    return Material.PROTECTED;
                return Material.NATURAL;
            }

            public void clear(int x, int y, int z) {
                var air = Blocks.AIR.defaultBlockState();
                var above = chunk.getBlockState(pos.set(x, y + 1, z));
                if (above.getBlock() instanceof net.minecraft.world.level.block.DoublePlantBlock
                        && material(x, y + 1, z) == Material.NATURAL) {
                    if (chunk instanceof LevelChunk loaded)
                        loaded.getLevel().setBlock(new BlockPos(x, y + 1, z), air, WallBodyBackfill.updateFlags(true, 0));
                    else chunk.setBlockState(pos.set(x, y + 1, z), air, false);
                }
                if (chunk instanceof LevelChunk loaded)
                    loaded.getLevel().setBlock(new BlockPos(x, y, z), air, WallBodyBackfill.updateFlags(true, 0));
                else chunk.setBlockState(pos.set(x, y, z), air, false);
            }
        }, shouldYield);
    }

    /** 先找连续覆土的上沿，再从上往下清。补建可在任意格停下，续跑时重新检查方块。 */
    boolean advance(Column column, BooleanSupplier shouldYield) {
        while (index < 256) {
            if (shouldYield.getAsBoolean()) return false;
            int x = originX + (index & 15), z = originZ + (index >> 4);
            if (floor == EMPTY) {
                floor = checkSanctuaries && sanctuaries.contains(x, z) ? EMPTY : outline.floor(index);
                if (floor == EMPTY) {
                    index++;
                    continue;
                }
                nextY = floor + 1;
                top = floor;
                interior = floor;
            }
            // 屋檐下的泥土可以与地面完全断开。逐层跳过模板实物，不能把屋顶当作整列的下界。
            if (interior > outline.base(index)) {
                int y = --interior;
                if ((outline.solids[index] & (1L << y)) == 0 && column.material(x, y, z) == Material.NATURAL)
                    column.clear(x, y, z);
                continue;
            }
            if (!clearing) {
                var material = nextY < ceiling ? column.material(x, nextY, z) : Material.PROTECTED;
                if (material == Material.NATURAL) {
                    top = nextY++;
                    continue;
                }
                if (material == Material.AIR && nextY < floor + HEADROOM) {
                    nextY++;
                    continue;
                }
                clearing = true;
            }
            if (top > floor) {
                var material = column.material(x, top, z);
                if (material == Material.NATURAL) column.clear(x, top, z);
                if (material != Material.PROTECTED) {
                    top--;
                    continue;
                }
            }
            index++;
            floor = EMPTY;
            clearing = false;
        }
        return true;
    }
}
