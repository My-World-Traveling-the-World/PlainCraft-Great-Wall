package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;

/** 接缝确定后把独立截面交给现有采样通道，全部归还后再沿弧长顺序选路。 */
final class RouteStage {
    private final SegmentKey key;
    private final Priority priority;
    private final RidgePlanner planner;
    private final Executor pump;
    private final Consumer<PlannerJob<?>> enqueue;
    private final LongSupplier sequence;

    RouteStage(SegmentKey key, Priority priority, RidgePlanner planner, Executor pump,
            Consumer<PlannerJob<?>> enqueue, LongSupplier sequence) {
        this.key = key;
        this.priority = priority;
        this.planner = planner;
        this.pump = pump;
        this.enqueue = enqueue;
        this.sequence = sequence;
    }

    void start(int stripes, CompletableFuture<RouteShape> result) {
        if (stripes <= 1) {
            enqueue.accept(new RouteJob(result, null));
            return;
        }
        var request = new PlanningRequest<RouteShape>();
        result.whenComplete((route, failure) -> { if (failure != null) request.cancel(false); });
        request.whenComplete((route, failure) -> {
            if (failure != null) result.completeExceptionally(failure);
            else result.complete(route);
        });
        var boundaries = new BoundaryJob();
        request.track(boundaries.result)
                .thenComposeAsync(start -> survey(request, start, stripes), pump)
                .thenComposeAsync(start -> {
                    request.active();
                    var guides = new GuideJob(start);
                    request.track(guides.result);
                    enqueue.accept(guides);
                    return guides.result;
                }, pump)
                .thenComposeAsync(grid -> passes(request, grid, stripes), pump)
                .thenComposeAsync(start -> survey(request, start, stripes), pump)
                .thenAcceptAsync(start -> {
                    request.active();
                    enqueue.accept(new RouteJob(request, start));
                }, pump)
                .whenComplete((v, error) -> { if (error != null) request.completeExceptionally(error); });
        enqueue.accept(boundaries);
    }

    /** 已确认的山口粗网按原索引交错领取，等所有通道归还才逐排评分。平地直接进入墙幅调查。 */
    private CompletableFuture<RidgePlanner.SurveyStart> passes(PlanningRequest<RouteShape> request,
            RidgePlanner.PassGrid grid, int stripes) {
        request.active();
        int count = Math.min(stripes, grid.points().size());
        var jobs = new CompletableFuture<?>[count];
        for (int i = 0; i < count; i++) {
            var job = new PassJob(grid, i, count);
            jobs[i] = request.track(job.result);
            job.result.whenComplete((v, error) -> { if (error != null) request.completeExceptionally(error); });
            enqueue.accept(job);
        }
        return CompletableFuture.allOf(jobs).thenApplyAsync(v -> {
            request.active();
            return grid.finish();
        }, pump);
    }

    /** 首轮找岸线，次轮把山口、岸线及中线的候选墙幅一并分片。两轮均在原通道内完成采样。 */
    private CompletableFuture<RidgePlanner.SurveyStart> survey(PlanningRequest<RouteShape> request,
            RidgePlanner.SurveyStart start, int stripes) {
        request.active();
        var columns = new ArrayList<CompletableFuture<Map<RidgePlanner.ColumnKey, ColumnSample>>>(stripes);
        for (int i = 0; i < stripes; i++) {
            var stripe = new SurveyJob(start, i, stripes);
            columns.add(request.track(stripe.result));
            // 首错立即撤销其余分片，不能等到下一批或整段超时才归还游标。
            stripe.result.whenComplete((v, error) -> { if (error != null) request.completeExceptionally(error); });
            enqueue.accept(stripe);
        }
        return CompletableFuture.allOf(columns.toArray(CompletableFuture[]::new))
                .thenApply(v -> start.withSurvey(columns.stream().map(CompletableFuture::join).toList()));
    }

    abstract class Step<T> extends PlannerJob<T> {
        RidgePlanner.Cursor cursor;

        Step(String phase, CompletableFuture<T> result) {
            super(RouteStage.this.sequence.getAsLong(), RouteStage.this.priority, phase, result);
        }

        long segment() { return key.index(); }

        @Override void abandon(NaturalTerrainOracle oracle) { planner.abandon(cursor); }
    }

    private final class BoundaryJob extends Step<RidgePlanner.SurveyStart> {
        BoundaryJob() { super("ROUTE_SEAM", new CompletableFuture<>()); }

        @Override boolean advance(NaturalTerrainOracle oracle, int limit) {
            if (cursor == null) cursor = planner.begin(key, oracle);
            operations += limit;
            return planner.advanceBoundary(cursor, limit);
        }

        @Override RidgePlanner.SurveyStart value() { return planner.boundary(cursor); }
    }

    private final class SurveyJob extends Step<Map<RidgePlanner.ColumnKey, ColumnSample>> {
        private final RidgePlanner.SurveyStart start;
        private final int first, stride;

        SurveyJob(RidgePlanner.SurveyStart start, int first, int stride) {
            super(start.guides() == null ? "ROUTE_SURVEY" : "ROUTE_CANDIDATES", new CompletableFuture<>());
            this.start = start;
            this.first = first;
            this.stride = stride;
        }

        @Override boolean advance(NaturalTerrainOracle oracle, int limit) {
            if (cursor == null) cursor = planner.resume(start, oracle, first, stride);
            operations += limit;
            return planner.advanceSurvey(cursor, limit);
        }

        @Override Map<RidgePlanner.ColumnKey, ColumnSample> value() { return cursor.surveyColumns(); }
    }

    private final class GuideJob extends Step<RidgePlanner.PassGrid> {
        private final RidgePlanner.SurveyStart start;

        GuideJob(RidgePlanner.SurveyStart start) {
            super("ROUTE_GUIDES", new CompletableFuture<>());
            this.start = start;
        }

        @Override boolean advance(NaturalTerrainOracle oracle, int limit) {
            if (cursor == null) cursor = planner.resume(start, oracle, 0, 1);
            operations += limit;
            return planner.advanceGuides(cursor, limit);
        }

        @Override RidgePlanner.PassGrid value() { return planner.passGrid(start, cursor); }
    }

    private final class PassJob extends Step<Void> {
        private final RidgePlanner.PassGrid grid;
        private final int stride;
        private int index;

        PassJob(RidgePlanner.PassGrid grid, int first, int stride) {
            super("ROUTE_PASS", new CompletableFuture<>());
            this.grid = grid;
            this.index = first;
            this.stride = stride;
        }

        @Override boolean advance(NaturalTerrainOracle oracle, int limit) {
            if (cursor == null) cursor = planner.resume(grid.start(), oracle, 0, 1);
            for (int i = 0; i < limit && index < grid.points().size(); i++) {
                operations++;
                var sample = planner.passSample(cursor, grid.points().get(index));
                if (sample == null) continue;
                grid.samples()[index] = sample;
                index += stride;
            }
            return index >= grid.points().size();
        }

        @Override Void value() { return null; }
    }

    private final class RouteJob extends Step<RouteShape> {
        private final RidgePlanner.SurveyStart start;

        RouteJob(CompletableFuture<RouteShape> result, RidgePlanner.SurveyStart start) {
            super("ROUTE", result);
            this.start = start;
        }

        @Override boolean advance(NaturalTerrainOracle oracle, int limit) {
            if (cursor == null) {
                cursor = start == null ? planner.begin(key, oracle) : planner.resume(start, oracle, 0, 1);
            }
            operations += limit;
            return planner.advance(cursor, limit) == WorkState.DONE;
        }

        @Override RouteShape value() { return planner.finish(cursor); }
    }
}
