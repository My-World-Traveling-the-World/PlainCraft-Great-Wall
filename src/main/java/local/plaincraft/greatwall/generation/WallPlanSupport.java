package local.plaincraft.greatwall.generation;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;
import local.plaincraft.greatwall.model.WallTypes.BlockEntityIntent;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import net.fabricmc.fabric.api.attachment.v1.AttachmentTarget;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * 世界生成与已加载区块回填共用的计划辅助逻辑，负责占地、方块实体和持久标记。
 *
 * <p>首次施工按已发布计划写实体。已完成的相同计划由入口提前返回，保留玩家后续编辑。
 */
public final class WallPlanSupport {
    private WallPlanSupport() {
    }

    /** 单个施工游标持有的纯计划数据，后台一次计算，世界线程仅安装已经冻结的结果。 */
    public static final class Prepared {
        private final ChunkWritePlan plan;
        private final Footprint columns;
        private final TerrainMarkers.Ownership ownership;
        private final WallClearance.Outline outline;
        private final Map<Point3i, local.plaincraft.greatwall.model.WallTypes.BlockSpec> entityStates;

        private Prepared(ChunkWritePlan plan, Footprint columns, WallClearance.Outline outline, TerrainMarkers.Ownership ownership,
                Map<Point3i, local.plaincraft.greatwall.model.WallTypes.BlockSpec> entityStates) {
            this.plan = plan;
            this.columns = columns;
            this.outline = outline;
            this.ownership = ownership;
            this.entityStates = Map.copyOf(entityStates);
        }

        private void require(ChunkWritePlan current) {
            if (plan != current) throw new IllegalArgumentException("施工准备数据不属于当前计划");
        }

        TerrainMarkers.Ownership ownership() { return ownership; }
        WallFooting footing(ChunkAccess chunk, StructurePlacementGuard structures, SanctuaryAvoidance sanctuaries) {
            var entities = chunk.getBlockEntitiesPos();
            return new WallFooting(outline.footings, plan.owner(), structures, sanctuaries,
                    p -> (!entities.isEmpty() && entities.contains(new BlockPos(p.x(), p.y(), p.z())))
                            || chunk instanceof LevelChunk loaded && OwnershipMutations.wasChanged(loaded, p));
        }
        boolean ground(ChunkAccess chunk, StructurePlacementGuard structures, WallFooting footing,
                PublishedPlanPainter.World<BlockState> world, BooleanSupplier shouldYield) {
            try (var authorization = chunk instanceof LevelChunk
                    ? OwnershipMutations.beginOwnedWrite(plan.owner(), plan.metadata().gateRevision()) : null) {
                return footing.advance(world, shouldYield);
            } finally {
                // 先将本刻确实落地的方块并入归属，再交回控制权。后续清理和跨刻改动都能看到。
                footing.publish(points -> {
                    var current = chunk.getAttached(TerrainMarkers.OWNERSHIP);
                    var extended = includeFootings(plan, current, points, structures);
                    chunk.setAttached(TerrainMarkers.OWNERSHIP, extended);
                    chunk.setUnsaved(true);
                });
            }
        }
        WallClearance clearance(ChunkAccess chunk, StructurePlacementGuard structures, SanctuaryAvoidance sanctuaries) {
            if (structures != null) outline.neighbors(structures.bordersAround(plan.owner().x(), plan.owner().z()));
            return new WallClearance(outline, plan.owner(), chunk.getMaxBuildHeight(), sanctuaries);
        }
        Set<Point3i> entityPositions() { return entityStates.keySet(); }
    }

    /** 只读不可变计划，无世界读写。取消检查使过期大计划不继续构造归属集合。 */
    static Prepared prepare(ChunkWritePlan plan, Runnable active) {
        var columns = new Footprint(plan);
        var outline = new WallClearance.Outline();
        var owned = new OwnershipMask.Builder();
        var firepits = new HashSet<Point3i>();
        var entityPositions = new HashSet<Point3i>();
        var entityStates = new HashMap<Point3i, local.plaincraft.greatwall.model.WallTypes.BlockSpec>();
        for (var entity : plan.blockEntities()) {
            entityPositions.add(entity.pos());
            if ("minecraft:campfire".equals(entity.type()) && owns(plan, entity.pos())
                    && (!entity.fields().containsKey(PlannedBlockEntityNbt.DECORATION)
                            || entity.fields().containsKey("beaconWall"))) firepits.add(entity.pos());
        }
        int visited = 0;
        for (var voxel : plan.voxels()) {
            if ((visited++ & 511) == 0) active.run();
            columns.include(voxel.pos());
            if (owns(plan, voxel.pos())) {
                outline.include(voxel);
                if (voxel.kind() != local.plaincraft.greatwall.model.WallTypes.IntentKind.KEEP) owned.add(voxel.pos());
            }
            if (entityPositions.contains(voxel.pos())) entityStates.putIfAbsent(voxel.pos(), voxel.state());
        }
        active.run();
        var prepared = new Prepared(plan, columns, outline,
                new TerrainMarkers.Ownership(plan.metadata().gateRevision(), owned.build(), firepits), entityStates);
        active.run();
        return prepared;
    }

    /** 保护全部计划墙列，包括已经匹配目标状态的列。 */
    public static void markPlannedColumns(ChunkWritePlan plan) {
        publishPlannedColumns(plan);
    }

    /** 返回本计划的独立列数，不能把体素层数当保护列数写进诊断。 */
    public static int publishPlannedColumns(ChunkWritePlan plan) {
        return publishPlannedColumns(plan, null);
    }

    /** 同一次体素扫描供道路和建筑保护复用，避免新守卫再遍历整墙。 */
    public static int publishPlannedColumns(ChunkWritePlan plan, StructurePlacementGuard structures) {
        if (plan == null) return 0;
        var columns = new Footprint(plan);
        var outline = structures == null ? null : new WallClearance.Outline();
        for (var voxel : plan.voxels()) {
            columns.include(voxel.pos());
            if (outline != null && owns(plan, voxel.pos())) outline.include(voxel);
        }
        if (structures != null) structures.publishBorder(plan.owner().x(), plan.owner().z(), outline);
        return columns.publish(structures);
    }

    /** 补建结案复用准备阶段的占地，避免发布时再次扫描所有高度层。 */
    public static int publishPlannedColumns(ChunkWritePlan plan, StructurePlacementGuard structures, Prepared prepared) {
        prepared.require(plan);
        if (structures != null) structures.publishBorder(plan.owner().x(), plan.owner().z(), prepared.outline);
        return prepared.columns.publish(structures);
    }

    private static final class Footprint {
        private final int ownerX, ownerZ;
        private final PlannedColumns ownerMask = new PlannedColumns();
        private HashMap<Long, PlannedColumns> spill;

        Footprint(ChunkWritePlan plan) {
            ownerX = plan.owner().x();
            ownerZ = plan.owner().z();
        }

        void include(Point3i p) {
            int cx = p.x() >> 4, cz = p.z() >> 4;
            PlannedColumns mask = ownerMask;
            // 正式编译按区块交付。同一区块的每层体素可以直接写四个字，跨块输入仍按旧规则分桶。
            if (cx != ownerX || cz != ownerZ) {
                if (spill == null) spill = new HashMap<>();
                long key = ((long) cx << 32) ^ (cz & 0xffffffffL);
                mask = spill.computeIfAbsent(key, ignored -> new PlannedColumns());
            }
            int bit = ((p.z() & 15) << 4) | (p.x() & 15);
            // 空气意图也是已拥有的净空，不能漏掉门洞/马道保护。
            mask.include(bit, p.y());
        }

        int publish(StructurePlacementGuard structures) {
            int columns = publishMask(ownerX, ownerZ, ownerMask);
            if (structures != null) structures.mark(ownerX, ownerZ, ownerMask.bits, ownerMask.minY, ownerMask.maxY);
            if (spill != null) {
                for (var entry : spill.entrySet()) {
                    long key = entry.getKey();
                    columns += publishMask((int) (key >> 32), (int) key, entry.getValue());
                    if (structures != null) {
                        var mask = entry.getValue();
                        structures.mark((int) (key >> 32), (int) key, mask.bits, mask.minY, mask.maxY);
                    }
                }
            }
            return columns;
        }
    }

    private static int publishMask(int chunkX, int chunkZ, PlannedColumns mask) {
        WallRoadGuard.markChunk(chunkX, chunkZ, mask.bits, mask.minY, mask.maxY);
        return Long.bitCount(mask.bits[0]) + Long.bitCount(mask.bits[1])
                + Long.bitCount(mask.bits[2]) + Long.bitCount(mask.bits[3]);
    }

    /** 每批一次合并，避免为每个脚柱方块复制整块的归属集合。 */
    static TerrainMarkers.Ownership includeFootings(ChunkWritePlan plan, TerrainMarkers.Ownership ownership,
            Set<Point3i> additions, StructurePlacementGuard structures) {
        if (ownership == null || ownership.revision() != plan.metadata().gateRevision())
            throw new IllegalStateException("接地时长城归属已变更");
        var mask = new OwnershipMask.Builder(ownership.mask());
        var columns = new Footprint(plan);
        for (var point : additions) {
            if (!owns(plan, point)) throw new IllegalArgumentException("地基超出施工区块: " + point);
            mask.add(point);
            columns.include(point);
        }
        columns.publish(structures);
        return new TerrainMarkers.Ownership(ownership.revision(), mask.build(), ownership.firepits());
    }

    /** 持久完成章或暂停后重试均从本块归属恢复实际下界，旧计划直接复用既有占地。 */
    static void restoreFootings(ChunkAccess chunk, ChunkWritePlan plan, StructurePlacementGuard structures) {
        var owned = extendedOwnership(chunk, plan);
        if (owned != null) publishOwnedColumns(plan, owned, structures);
    }

    static void publishOwnedColumns(ChunkWritePlan plan, TerrainMarkers.Ownership owned,
            StructurePlacementGuard structures) {
        var columns = new Footprint(plan);
        for (var p : owned.mask()) if (owns(plan, p)) columns.include(p);
        columns.publish(structures);
    }

    private static TerrainMarkers.Ownership extendedOwnership(ChunkAccess chunk, ChunkWritePlan plan) {
        var owned = chunk.getAttached(TerrainMarkers.OWNERSHIP);
        if (owned == null || owned.revision() != plan.metadata().gateRevision()
                || owned.mask().size() <= plan.voxels().size()) return null;
        var marker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        return marker != null && plan.hash().equals(marker.planHash()) && plan.recipeHash().equals(marker.recipe())
                ? owned : null;
    }

    /** 在既有体素扫描中归并高程，跨块输入也按真实区块发布。 */
    private static final class PlannedColumns {
        final long[] bits = new long[4];
        final int[] minY = new int[256];
        final int[] maxY = new int[256];

        void include(int bit, int y) {
            long flag = 1L << (bit & 63);
            if ((bits[bit >> 6] & flag) == 0) {
                minY[bit] = y;
                maxY[bit] = y;
                bits[bit >> 6] |= flag;
            } else {
                minY[bit] = Math.min(minY[bit], y);
                maxY[bit] = Math.max(maxY[bit], y);
            }
        }
    }

    /** 只在有实体且跨刻 施工时复核已落块的实体列，防止使用暂停前的满足记录。 */
    static void requireCurrentEntityBlocks(ChunkAccess chunk, ChunkWritePlan plan, Set<Point3i> touched) {
        if (plan.blockEntities().isEmpty()) return;
        Set<Point3i> entityPositions = new HashSet<>();
        for (var entity : plan.blockEntities()) {
            if (touched.contains(entity.pos())) entityPositions.add(entity.pos());
        }
        if (entityPositions.isEmpty()) return;
        for (var voxel : plan.voxels()) {
            var p = voxel.pos();
            if (!entityPositions.remove(p)) continue;
            if (chunk.getBlockState(new BlockPos(p.x(), p.y(), p.z()))
                    != local.plaincraft.greatwall.terrain.BlockCatalog.resolveState(voxel.state())) {
                throw new IllegalStateException("长城实体方块在补建暂停时变化: " + p);
            }
            if (entityPositions.isEmpty()) return;
        }
    }

    /** 只复核计划中的实体坐标，不重新遍历整块墙体寻找其目标状态。 */
    static void requireCurrentEntityBlocks(ChunkAccess chunk, ChunkWritePlan plan, Set<Point3i> touched, Prepared prepared) {
        prepared.require(plan);
        for (var entry : prepared.entityStates.entrySet()) {
            Point3i p = entry.getKey();
            if (touched.contains(p) && chunk.getBlockState(new BlockPos(p.x(), p.y(), p.z()))
                    != local.plaincraft.greatwall.terrain.BlockCatalog.resolveState(entry.getValue()))
                throw new IllegalStateException("长城实体方块在补建暂停时变化: " + p);
        }
    }

    /** 给本轮成功落块或已匹配目标的位置安装计划方块实体数据。 */
    public static int writeBlockEntities(ChunkAccess chunk, ChunkWritePlan plan, Set<Point3i> touched) {
        if (chunk == null || plan == null) return 0;
        int written = 0;
        for (BlockEntityIntent entity : plan.blockEntities()) {
            if (writeBlockEntity(chunk, plan, touched, entity)) written++;
        }
        return written;
    }

    /** 每项安装前重读实体底块，暂停后不能把模板装到玩家新放的方块上。 */
    static int writeBlockEntities(ChunkAccess chunk, ChunkWritePlan plan, Set<Point3i> touched,
            Prepared prepared, int next, int limit, java.util.function.BooleanSupplier shouldYield) {
        prepared.require(plan);
        int end = Math.min(plan.blockEntities().size(), next + limit);
        while (next < end) {
            if (shouldYield.getAsBoolean()) return next;
            var entity = plan.blockEntities().get(next);
            Point3i p = entity.pos();
            var expected = prepared.entityStates.get(p);
            if (touched.contains(p) && expected != null
                    && chunk.getBlockState(new BlockPos(p.x(), p.y(), p.z()))
                            != local.plaincraft.greatwall.terrain.BlockCatalog.resolveState(expected))
                throw new IllegalStateException("长城实体方块在补建暂停时变化: " + p);
            writeBlockEntity(chunk, plan, touched, entity);
            next++;
        }
        return next;
    }

    private static boolean writeBlockEntity(ChunkAccess chunk, ChunkWritePlan plan, Set<Point3i> touched,
            BlockEntityIntent entity) {
        Point3i p = entity.pos();
        if (!owns(plan, p)) return false;
        // 部分施工只给已落块或已匹配目标的位置安装实体数据。
        if (touched != null && !touched.contains(p)) return false;
        BlockPos pos = new BlockPos(p.x(), p.y(), p.z());
        var existing = chunk.getBlockEntity(pos);
        // 已有实体未列入本轮满足集合时跳过，避免写入未经确认的位置。
        if (existing != null && (touched == null || !touched.contains(p))) return false;
        String receipt = PlannedBlockEntityNbt.lootReceipt(plan.recipeHash(), entity);
        if (receipt != null) {
            // 部分施工重试时，已初始化的容器可能还在待加载 NBT 中，也可能已被玩家开空。
            if (existing != null && receipt.equals(existing.getAttached(TerrainMarkers.TEMPLATE_LOOT_RECEIPT))) return false;
            if (existing == null && !(chunk instanceof net.minecraft.world.level.chunk.LevelChunk)) {
                var pending = chunk.getBlockEntityNbt(pos);
                if (pending != null && receipt.equals(pending.getCompound(AttachmentTarget.NBT_ATTACHMENT_KEY)
                        .getString(TerrainMarkers.TEMPLATE_LOOT_RECEIPT_ID.toString()))) return false;
            }
        }
        var tag = PlannedBlockEntityNbt.encode(entity, receipt);
        if(chunk instanceof net.minecraft.world.level.chunk.LevelChunk loaded) {
            // 已加载区块不能只存待加载NBT：现有实体会继续生效，重开前看不到计划身份。
            var replacement=net.minecraft.world.level.block.entity.BlockEntity.loadStatic(
                    pos,chunk.getBlockState(pos),tag,loaded.getLevel().registryAccess());
            if(replacement==null)throw new IllegalStateException("无法创建计划方块实体: "+entity.type()+" "+p);
            loaded.removeBlockEntity(pos);
            loaded.addAndRegisterBlockEntity(replacement);
            replacement.setChanged();
        } else {
            chunk.setBlockEntityNbt(tag);
        }
        return true;
    }

    /** 供玩法、驻军和墓碑跟踪使用的持久施工与归属数据。 */
    public static void writeMarkers(ChunkAccess chunk, ChunkWritePlan plan) {
        writeMarkers(chunk, plan, true);
    }

    /** complete=false 表示仍有跳过或失败写入，保留区块重试资格。 */
    public static void writeMarkers(ChunkAccess chunk, ChunkWritePlan plan, boolean complete) {
        if (chunk == null || plan == null) return;
        var owned = new OwnershipMask.Builder();
        Set<Point3i> firepits = new HashSet<>();
        for (var voxel : plan.voxels()) {
            if (owns(plan, voxel.pos())
                    && voxel.kind() != local.plaincraft.greatwall.model.WallTypes.IntentKind.KEEP) {
                owned.add(voxel.pos());
            }
        }
        for (var entity : plan.blockEntities()) {
            if ("minecraft:campfire".equals(entity.type()) && owns(plan, entity.pos())
                    && (!entity.fields().containsKey(PlannedBlockEntityNbt.DECORATION)
                            || entity.fields().containsKey("beaconWall"))) {
                firepits.add(entity.pos());
            }
        }
        writeMarkers(chunk, plan, complete,
                new TerrainMarkers.Ownership(plan.metadata().gateRevision(), owned.build(), firepits));
    }

    static void writeMarkers(ChunkAccess chunk, ChunkWritePlan plan, boolean complete, Prepared prepared) {
        prepared.require(plan);
        writeMarkers(chunk, plan, complete, prepared.ownership());
    }

    private static void writeMarkers(ChunkAccess chunk, ChunkWritePlan plan, boolean complete,
            TerrainMarkers.Ownership ownership) {
        // 同一计划的重试和结案必须保留已写入的脚柱。修订或保护裁切后使用新计划归属。
        var extended = extendedOwnership(chunk, plan);
        chunk.setAttached(TerrainMarkers.OWNERSHIP, extended == null ? ownership : extended);
        chunk.setAttached(TerrainMarkers.PRODUCTION, new TerrainMarkers.Marker(
                plan.recipeHash(), plan.metadata().coverageHash(), plan.hash(),
                plan.metadata().gateRevision(), complete, plan.walkwayFeet(), plan.blockEntities(),
                plan.metadata().spawnSlots(), plan.metadata().realizedStates()));
        chunk.setUnsaved(true);
    }

    private static boolean owns(ChunkWritePlan plan, Point3i p) {
        return Math.floorDiv(p.x(), 16) == plan.owner().x()
                && Math.floorDiv(p.z(), 16) == plan.owner().z();
    }
}
