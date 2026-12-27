package local.plaincraft.greatwall.generation;

import java.util.EnumSet;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;

public class WallFeature extends Feature<NoneFeatureConfiguration> {
    public WallFeature() {
        super(NoneFeatureConfiguration.CODEC);
    }

    @Override
    public boolean place(FeaturePlaceContext<NoneFeatureConfiguration> ctx) {
        WorldGenLevel world = ctx.level();
        Level level = world.getLevel();
        if (!(level instanceof ServerLevel server) || !Level.OVERWORLD.equals(server.dimension())) return false;
        int cx = ctx.origin().getX() >> 4;
        int cz = ctx.origin().getZ() >> 4;
        var key = new ChunkKey("minecraft:overworld", cx, cz);
        var plan = WallWorldgenPlanCache.get(server, key);
        if (plan == null || plan.voxels().isEmpty()) {
            WallClearance.clearEmptyNeighbor(server, world, key);
            return WallLandscaping.decorate(server, world, key, ctx.chunkGenerator());
        }

        ChunkAccess chunk = world.getChunk(cx, cz);
        var marker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        if (marker != null && PublishedPlanPainter.preserveCompleted(false,
                marker.complete(),marker.planHash(),plan.hash())) {
            // 已写完区块仍需恢复道路保护与玩法索引。
            WallPlanSupport.markPlannedColumns(plan);
            local.plaincraft.greatwall.lifecycle.WorldServices.onWallChunkReady(server, chunk, plan);
            WallBodyBackfill.featureComplete(server, plan);
            return true;
        }

        var prepared = WallPlanSupport.prepare(plan, () -> {});
        WallPlanSupport.publishPlannedColumns(plan, null, prepared);
        WallPlanSupport.writeMarkers(chunk,plan,false,prepared);
        int[] failures={0};
        PublishedPlanPainter.Result result;
        // 原型区块尚无玩家修改；已加载区块上的重画须使用本版所有权授权。
        try (var authorization = chunk instanceof net.minecraft.world.level.chunk.LevelChunk
                ? OwnershipMutations.beginOwnedWrite(key, plan.metadata().gateRevision()) : null) {
            result=PublishedPlanPainter.paint(plan,new PublishedPlanPainter.World<BlockState>() {
                public boolean validHeight(int y) { return !world.isOutsideBuildHeight(y); }
                public BlockState resolve(local.plaincraft.greatwall.model.WallTypes.BlockSpec spec) {
                    return BlockCatalog.resolveState(spec);
                }
                public BlockState read(Point3i p) { return chunk.getBlockState(new BlockPos(p.x(),p.y(),p.z())); }
                public boolean write(Point3i p,BlockState target) {
                    var pos=new BlockPos(p.x(),p.y(),p.z());
                    // 与补建采用同一首次施工政策，替换实体后清理旧身份，避免带入漏检建筑的数据。
                    chunk.setBlockState(pos,target,false);
                    if (!target.hasBlockEntity()) chunk.removeBlockEntity(pos);
                    return chunk.getBlockState(pos)==target;
                }
                // 高度图和标记按计划处理，只有实体安装需要逐点满足记录。
                public boolean trackOnlyEntityPositions() { return true; }
                public java.util.Set<Point3i> trackedEntityPositions() { return prepared.entityPositions(); }
                public void finish(java.util.Set<Point3i> satisfied,boolean complete) {
                    if (complete && (marker == null || !marker.complete())
                            && !WholeStructureRemoval.intersectsSanctuary(server, cx * 16, cz * 16)) {
                        prepared.clearance(chunk, WallClearance.published(server)).advance(chunk, () -> false);
                    }
                    Heightmap.primeHeightmaps(chunk,EnumSet.of(Heightmap.Types.WORLD_SURFACE_WG,
                            Heightmap.Types.OCEAN_FLOOR_WG,Heightmap.Types.MOTION_BLOCKING_NO_LEAVES));
                    for(var p:plan.postprocess())chunk.markPosForPostprocessing(new BlockPos(p.x(),p.y(),p.z()));
                    WallPlanSupport.writeBlockEntities(chunk,plan,satisfied);
                    WallPlanSupport.writeMarkers(chunk,plan,complete,prepared);
                }
                public void failure(Point3i p,RuntimeException failure) {
                    // 坏材料会影响整片体素，每块仅记首个原因，避免异常日志反而拖住生成线程。
                    if(failures[0]++==0)local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                            "[GreatWall:施工] 世界生成落块未完成 owner={},{} pos={} 原因={}",cx,cz,p,failure.toString());
                }
            });
        }
        if(result.complete()) {
            local.plaincraft.greatwall.lifecycle.WorldServices.onWallChunkReady(server,chunk,plan,prepared);
            WallBodyBackfill.featureComplete(server, plan);
            WallLandscaping.decorate(server, world, key, ctx.chunkGenerator());
        } else {
            // 原版特征阶段不重跑，缺口交由加载事件与计划缓存补建。
            WallBodyBackfill.enqueueUnfinished(server, plan.owner());
        }
        return result.complete();
    }
}
