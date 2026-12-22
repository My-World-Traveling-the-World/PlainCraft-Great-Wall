package local.plaincraft.greatwall.compat.c2me;

import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import local.plaincraft.greatwall.diagnostics.StageTrace;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.mixin.ChunkMapAccess;
import local.plaincraft.greatwall.model.PlanLease;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import net.minecraft.world.level.ChunkPos;

/** 反射仅调用已锁定 C2ME 适配器接口，Minecraft 映射名称通过正常类型访问。 */
public final class C2meProbeAdapter {
    private record Request(WorldServices service, String dimension, int x, int z,
            PlanLease<Void> lease, ConcurrentHashMap<String, Boolean> state) {
        void finishedSubscription() {
            if (lease != null && !state.containsKey("native-submitted")) lease.close();
        }
    }
    private static final ThreadLocal<Request> SUBSCRIBING = new ThreadLocal<>();

    private C2meProbeAdapter() {}

    public static Completable gate(Object context, Object delegate, Completable original) {
        String status = delegate.toString();
        if (!status.equals("minecraft:features") && !status.equals("minecraft:initialize_light")) return original;
        var access = (ChunkMapAccess) invoke(context, "tacs");
        var level = access.greatwall$level();
        var service = WorldServices.find(level.getServer());
        if (service == null) return original;
        var holder = invoke(context, "holder");
        ChunkPos pos = (ChunkPos) invoke(holder, "getKey");
        Object manager = invoke(context, "schedulingManager");
        Executor executor;
        try {
            executor = (Executor) manager.getClass().getMethod("positionedExecutor", long.class)
                    .invoke(manager, pos.toLong());
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Pinned C2ME positionedExecutor is unavailable", failure);
        }
        String dimension = level.dimension().location().toString();
        var barrier = service.barrier(level);
        // 正式会话通过 WallFeature 落块，此处直接放行；下方仅保留启动探针会话的屏障。
        if (service.productionFixture()) return original;
        if (status.equals("minecraft:initialize_light")) {
            if (barrier == null || !barrier.layout().owns(pos)) return original;
            var state = ((java.util.concurrent.atomic.AtomicReference<?>) invoke(holder, "getItem")).get();
            var chunk = (net.minecraft.world.level.chunk.ChunkAccess) invoke(state, "chunk");
            var pending = barrier.beforeLight(pos, chunk, new C2meTerrainEngine(manager));
            return Completable.fromCompletionStage(pending)
                    .observeOn(Schedulers.from(executor)).andThen(original).doOnError(service::failRequiredPlan);
        }
        var lease = service.require(dimension, pos.x, pos.z, "c2me:features").thenCompose(plan -> barrier == null
                ? CompletableFuture.completedFuture(null) : barrier.delayFeatures(pos));
        return Completable.fromCompletionStage(lease).observeOn(Schedulers.from(executor))
                .andThen(Completable.create(emitter -> {
                    service.assertActiveSession();
                    // 订阅前先安装上下文，defer 的供应器先于 doOnSubscribe 执行。
                    SUBSCRIBING.set(new Request(service, dimension, pos.x, pos.z, null, new ConcurrentHashMap<>()));
                    try {
                        emitter.setDisposable(original.subscribe(emitter::onComplete,
                                failure -> emitter.tryOnError(failure)));
                    } finally {
                        SUBSCRIBING.remove();
                    }
                })).doOnError(service::failRequiredPlan)
                .doOnDispose(() -> lease.cancel(false));
    }

    /** 取消 Rx 结果视图时仍保留已进入或排队的原生 FEATURES 生产方，直到其真正退出。 */
    public static <T> CompletableFuture<T> schedule(Supplier<CompletableFuture<T>> submit) {
        var request = SUBSCRIBING.get();
        if (request == null || request.lease() == null) return submit.get();
        request.state().put("native-submitted", true);
        try { return submit.get().whenComplete((value, error) -> request.lease().close()); }
        catch (Throwable error) { request.lease().close(); throw error; }
    }

    public static <T> Supplier<CompletableFuture<T>> instrument(Supplier<CompletableFuture<T>> action,
                                                               String token) {
        Request request = SUBSCRIBING.get();
        if (request == null) return action;
        // 原 C2ME 调度任务取得锁后才调用该供应器。
        SUBSCRIBING.remove();
        return () -> {
            var service = request.service();
            service.assertActiveSession();
            service.trace("WRITE_LOCK_ACQUIRED", request.dimension(), request.x(), request.z(), "c2me:features", token);
            StageTrace.enterLockAction();
            try {
                service.trace("STAGE_ENTER", request.dimension(), request.x(), request.z(), "c2me:features", token);
                return action.get().whenComplete((value, failure) -> service.trace("STAGE_EXIT",
                        request.dimension(), request.x(), request.z(), "c2me:features", token));
            } finally {
                StageTrace.leaveLockAction();
            }
        };
    }

    public static Object invoke(Object receiver, String method) {
        try { return receiver.getClass().getMethod(method).invoke(receiver); }
        catch (InvocationTargetException failure) { throw new IllegalStateException(method, failure.getCause()); }
        catch (ReflectiveOperationException failure) { throw new IllegalStateException("Pinned C2ME API missing: " + method, failure); }
    }
}
