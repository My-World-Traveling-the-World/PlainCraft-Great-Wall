package local.plaincraft.greatwall.gameplay;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import local.plaincraft.greatwall.generation.OwnershipMutations;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.persistence.HistoryTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.BlockHitResult;

/** 观察玩家点火前后的真实状态，按台号登记。重开时也可从仍归属长城的已点燃营火补记。 */
public final class IgnitionService {
    private static final UUID UNKNOWN_PLAYER = new UUID(0L, 0L);
    private final SiteRuntimeIndex sites;
    private final BeaconLedger beacons;

    public IgnitionService(UUID session, SiteRuntimeIndex sites, BeaconLedger beacons) {
        Objects.requireNonNull(session, "session");
        this.sites = Objects.requireNonNull(sites, "sites");
        this.beacons = Objects.requireNonNull(beacons, "beacons");
    }

    /** 原版交互前只记录点火前状态，接受交互且实际点燃后才提交。 */
    public Optional<GameplayTypes.BeforeUse> beforeUse(ServerPlayer player, Level level, ItemStack stack,
            InteractionHand hand, BlockHitResult hit) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(stack, "stack");
        Objects.requireNonNull(hand, "hand");
        Objects.requireNonNull(hit, "hit");
        if (level.isClientSide() || !level.getServer().isSameThread()) return Optional.empty();
        if (!level.dimension().equals(Level.OVERWORLD)) return Optional.empty();
        if (player.isSpectator()) return Optional.empty();
        BlockPos pos = hit.getBlockPos();
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return Optional.empty();
        Point3i point = new Point3i(pos.getX(), pos.getY(), pos.getZ());
        if (OwnershipMutations.wasChanged(chunk, point)) return Optional.empty();
        GameplayTypes.Firepit pit = sites.firepit(point).orElse(null);
        if (pit == null) return Optional.empty();
        var state = level.getBlockState(pos);
        if (!state.is(Blocks.CAMPFIRE)) return Optional.empty();
        if (state.getValue(CampfireBlock.LIT) || state.getValue(CampfireBlock.WATERLOGGED)) return Optional.empty();
        String tool = toolOf(stack);
        if (tool == null) return Optional.empty();
        return Optional.of(new GameplayTypes.BeforeUse(pit.beacon(), player.getUUID(), level.getGameTime(),
                pit.feet(), tool, level.getServer().getTickCount()));
    }

    /** 确认仍是同一台的同一处火坑。 */
    public void afterUse(GameplayTypes.BeforeUse token, ServerPlayer player, InteractionResult result) {
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(result, "result");
        if (!token.player().equals(player.getUUID())) return;
        if (!result.consumesAction()) return;
        Point3i pit = token.pitFeet();
        BlockPos pos = new BlockPos(pit.x(), pit.y(), pit.z());
        ServerLevel level = player.serverLevel();
        if (!level.dimension().equals(Level.OVERWORLD)) return;
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null || OwnershipMutations.wasChanged(chunk, pit)) return;
        var state = level.getBlockState(pos);
        if (!litAndDry(state)) return;
        GameplayTypes.Firepit current = sites.firepit(pit).orElse(null);
        if (current == null || !current.beacon().equals(token.beacon())) return;
        beacons.credit(new GameplayTypes.VerifiedIgnition(token.beacon(), player.getUUID(), token.gameTime(),
                pit, true, false, true, token.tool()));
    }

    /** 营火可能已保存而点火日志仍在排队。补记只认由灭到燃的原址火坑，多个火坑共享台号。 */
    void recoverLit(LevelChunk chunk, TerrainMarkers.Marker marker) {
        if (marker.gameplay().isEmpty()) return;
        var ownership = chunk.getAttached(TerrainMarkers.OWNERSHIP);
        if (ownership == null || ownership.revision() != marker.gateRevision()) return;
        for (var point : ownership.firepits()) {
            var pit = sites.firepit(point).orElse(null);
            if (pit == null || pit.lit() || OwnershipMutations.wasChanged(chunk, point)) continue;
            var pos = new BlockPos(point.x(), point.y(), point.z());
            if (!litAndDry(chunk.getBlockState(pos))) continue;
            // 存档只证明营火状态，零值表示原玩家及点火时刻未知。
            beacons.credit(new GameplayTypes.VerifiedIgnition(pit.beacon(), UNKNOWN_PLAYER, 0L,
                    point, true, false, true, HistoryTypes.Tool.RECOVERED.name()));
        }
    }

    private static boolean litAndDry(BlockState state) {
        return state.is(Blocks.CAMPFIRE) && state.getValue(CampfireBlock.LIT)
                && !state.getValue(CampfireBlock.WATERLOGGED);
    }

    /** 冒险模式放置权限已由原版核对。火把只点燃合法火坑，保留手中物品。 */
    public Optional<InteractionResult> useTorchAfterPermission(UseOnContext context) {
        Objects.requireNonNull(context, "context");
        if (!(context.getPlayer() instanceof ServerPlayer player)) return Optional.empty();
        if (!(context.getLevel() instanceof ServerLevel level)) return Optional.empty();
        if (!level.dimension().equals(Level.OVERWORLD)
                || !sites.inDimension(level.dimension().location().toString())) return Optional.empty();
        if (!context.getItemInHand().is(Items.TORCH)) return Optional.empty();
        BlockPos pos = context.getClickedPos();
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return Optional.empty();
        var point = new Point3i(pos.getX(), pos.getY(), pos.getZ());
        // 火把自定义点燃与普通点火采用同一归属口径，替换过的营火不再参与烽火玩法。
        if (OwnershipMutations.wasChanged(chunk, point) || sites.firepit(point).isEmpty()) return Optional.empty();
        if (player.isSpectator()) return Optional.empty();
        if (!level.mayInteract(player, pos)) return Optional.empty();
        var state = level.getBlockState(pos);
        if (!state.is(Blocks.CAMPFIRE)) return Optional.empty();
        if (state.getValue(CampfireBlock.LIT) || state.getValue(CampfireBlock.WATERLOGGED)) return Optional.empty();
        var lit = state.setValue(CampfireBlock.LIT, true);
        if (!level.setBlock(pos, lit, 3)) return Optional.empty();
        level.playSound(null, pos, SoundEvents.CAMPFIRE_CRACKLE, SoundSource.BLOCKS, 1.0F, 1.0F);
        level.gameEvent(GameEvent.BLOCK_CHANGE, pos, GameEvent.Context.of(lit));
        return Optional.of(InteractionResult.SUCCESS);
    }

    private static String toolOf(ItemStack stack) {
        if (stack.is(Items.FLINT_AND_STEEL)) return HistoryTypes.Tool.FLINT_AND_STEEL.name();
        if (stack.is(Items.FIRE_CHARGE)) return HistoryTypes.Tool.FIRE_CHARGE.name();
        if (stack.is(Items.TORCH)) return HistoryTypes.Tool.TORCH.name();
        return null;
    }
}
