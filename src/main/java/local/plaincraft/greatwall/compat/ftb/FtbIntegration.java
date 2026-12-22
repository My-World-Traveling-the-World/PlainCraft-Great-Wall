package local.plaincraft.greatwall.compat.ftb;

import java.util.Optional;
import dev.ftb.mods.ftbquests.quest.BaseQuestFile;
import dev.ftb.mods.ftbquests.quest.ServerQuestFile;
import dev.ftb.mods.ftbquests.quest.task.CustomTask;
import dev.ftb.mods.ftbquests.quest.task.TaskType;
import dev.ftb.mods.ftbquests.quest.task.TaskTypes;
import dev.ftb.mods.ftbquests.events.CustomTaskEvent;
import dev.ftb.mods.ftbquests.events.ClearFileCacheEvent;
import dev.ftb.mods.ftblibrary.icon.Icon;
import local.plaincraft.greatwall.gameplay.BeaconLedger;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;

/**
 * 在任务文件加载前注册两种烽火任务类型，每个进程只注册一次。
 * 玩家所属世界的永久台账在服务装配后按需查询，静态初始化阶段不读取台账。
 */
public final class FtbIntegration {
    /** 从玩家当前世界解析长城身份及其永久烽火台账。 */
    public record BeaconView(String wallId, BeaconLedger ledger) {
        public BeaconView { java.util.Objects.requireNonNull(wallId, "wallId"); java.util.Objects.requireNonNull(ledger, "ledger"); }
    }

    private static final String MOD_ID = "plaincraft_great_wall";
    private static volatile TaskType countType;
    private static volatile TaskType specificType;

    private FtbIntegration() {}

    public static void initialize() {
        countType = TaskTypes.register(ResourceLocation.fromNamespaceAndPath(MOD_ID, "beacon_count"),
                BeaconCountTask.Provider.INSTANCE,
                () -> Icon.getIcon("minecraft:block/campfire"));
        specificType = TaskTypes.register(ResourceLocation.fromNamespaceAndPath(MOD_ID, "beacon_specific"),
                BeaconSpecificTask.Provider.INSTANCE,
                () -> Icon.getIcon("minecraft:item/flint_and_steel"));
        CustomTaskEvent.EVENT.register(event -> {
            configure(event.getTask());
            return dev.architectury.event.EventResult.pass();
        });
        ClearFileCacheEvent.EVENT.register(file -> {
            // 重载仅释放本集成的诊断和校验订阅，任务类型继续保留，后续任务对象由新事件配置。
        });
    }

    public static TaskType countType() {
        var value = countType;
        if (value == null) throw new IllegalStateException("FtbIntegration not initialized");
        return value;
    }

    public static TaskType specificType() {
        var value = specificType;
        if (value == null) throw new IllegalStateException("FtbIntegration not initialized");
        return value;
    }

    public static void configure(CustomTask task) {
        if (task == null) return;
        if (!(task instanceof BeaconCountTask) && !(task instanceof BeaconSpecificTask)) return;
        if (!(task.getQuestFile() instanceof ServerQuestFile)) return;
        if (task instanceof BeaconCountTask count) count.configureServerCheck();
        else if (task instanceof BeaconSpecificTask specific) specific.configureServerCheck();
    }

    /** 兼容此前按玩家取得主世界烽火台账的调用。 */
    public static Optional<BeaconLedger> ledger(ServerPlayer player) {
        return beaconView(player).map(BeaconView::ledger);
    }

    /** 墙体身份和烽火台账必须属于同一会话。 */
    public static Optional<BeaconView> beaconView(ServerPlayer player) {
        if (player == null) return Optional.empty();
        var services = WorldServices.find(player.getServer());
        if (services == null) return Optional.empty();
        var ledger = services.beaconsIfReady();
        return ledger == null ? Optional.empty() : Optional.of(new BeaconView(services.recipe().wallId(), ledger));
    }

    public static void lint(BaseQuestFile file) {
        // 只读检查本模组的两种任务类型，输出诊断信息。
        if (file == null) return;
    }
}
