package local.plaincraft.greatwall.lifecycle;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 在锁外返回不可变的根选址结构判定，仅使用已取得的证据，禁止请求 FEATURES 或等待配方。 */
public interface RootStructureScreen extends AutoCloseable {
    record Candidate(Point3i origin, int radiusIndex, int angleIndex, List<Axis> axes,
                     int endpointAxis, Bounds endpointBounds) {
        public Candidate(Point3i origin,int radiusIndex,int angleIndex,List<Axis> axes) {
            this(origin,radiusIndex,angleIndex,axes,-1,null);
        }
        public Candidate {
            Objects.requireNonNull(origin);
            axes=List.copyOf(axes);
            if (endpointBounds==null ? endpointAxis!=-1 : endpointAxis<0 || endpointAxis>=axes.size())
                throw new IllegalArgumentException("端楼保护证据必须明确对应一个走向");
            if(radiusIndex<0||radiusIndex>=RootSearch.RADIUS_COUNT||angleIndex<0||angleIndex>=36||axes.size()!=5)
                throw new IllegalArgumentException("frozen root candidate indices required");
        }
    }
    record Vote(int radiusIndex, int angleIndex, List<Integer> allowedAxes, List<String> reasons) {
        public Vote {
            allowedAxes=List.copyOf(allowedAxes); reasons=List.copyOf(reasons);
            if(radiusIndex<0||radiusIndex>=RootSearch.RADIUS_COUNT||angleIndex<0||angleIndex>=36||reasons.size()!=5
                    ||allowedAxes.stream().anyMatch(i->i<0||i>=5)
                    ||allowedAxes.stream().distinct().count()!=allowedAxes.size())
                throw new IllegalArgumentException("complete five-axis structure vote required");
            for(int axis=0;axis<5;axis++)if(allowedAxes.contains(axis)!=reasons.get(axis).equals("CLEAR"))
                throw new IllegalArgumentException("allowed axes require an explicit clear proof");
        }
    }
    CompletableFuture<List<Vote>> inspect(List<Candidate> candidates);
    CompletableFuture<Void> drained();
    void close();

    /** 长城优先覆盖普通建筑，根选址无需为它们加载结构区块或拒绝已经验明的地基。 */
    static RootStructureScreen replacingOrdinaryBuildings() {
        return new RootStructureScreen() {
            private boolean closed;
            @Override public synchronized CompletableFuture<List<Vote>> inspect(List<Candidate> candidates) {
                if (closed) return CompletableFuture.failedFuture(
                        new IllegalStateException("长城选址会话已关闭"));
                return CompletableFuture.completedFuture(candidates.stream().map(candidate -> {
                    var axes = candidate.endpointBounds() == null ? List.of(0, 1, 2, 3, 4)
                            : List.of(candidate.endpointAxis());
                    var reasons = java.util.stream.IntStream.range(0, 5)
                            .mapToObj(axis -> axes.contains(axis) ? "CLEAR" : "NOT_INSPECTED").toList();
                    return new Vote(candidate.radiusIndex(), candidate.angleIndex(), axes, reasons);
                }).toList());
            }
            @Override public CompletableFuture<Void> drained() { return CompletableFuture.completedFuture(null); }
            @Override public synchronized void close() { closed = true; }
        };
    }
}
