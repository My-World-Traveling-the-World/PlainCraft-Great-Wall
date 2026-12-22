package local.plaincraft.greatwall.diagnostics;

import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import local.plaincraft.greatwall.model.WallTypes.ComponentVoxels;

/** 管理单次调用的分配作用域，共享统计由 AllocationBudget 的不可变并发快照提供。 */
public final class CompiledAllocation {
    private static final ThreadLocal<Frame> CURRENT=new ThreadLocal<>();
    private static final class Frame {
        final AllocationBudget budget;
        long charged;
        Frame(AllocationBudget budget){this.budget=budget;}
    }
    private CompiledAllocation() {}
    public static void charge(long bytes) {
        var f=CURRENT.get();
        if(f==null)return; // 独立逻辑夹具没有生产工作集，直接执行其调用。
        f.budget.consume(bytes);f.charged=Math.addExact(f.charged,bytes);
    }
    public static void discard(long bytes) {
        var f=CURRENT.get();if(f==null)return;
        if(bytes<0||bytes>f.charged)throw new IllegalStateException("discard outside allocation frame");
        f.budget.release(bytes);f.charged-=bytes;
    }
    public static long bytes(ComponentVoxels value) {
        return 512L+256L*value.voxels().size()+256L*value.blockEntities().size();
    }
    public static <T> T run(AllocationBudget budget,Supplier<T> producer,ToLongFunction<T> retained) {
        Objects.requireNonNull(budget);var parent=CURRENT.get();
        if(parent!=null&&parent.budget!=budget)throw new IllegalStateException("nested allocation budgets differ");
        var frame=new Frame(budget);CURRENT.set(frame);
        long keep=0;
        try {
            T value=producer.get();keep=retained.applyAsLong(value);
            if(keep<0||keep>frame.charged)throw new IllegalStateException("producer omitted a pre-allocation charge");
            return value;
        } catch(Throwable failure) {keep=0;throw failure;}
        finally {
            budget.release(frame.charged-keep);
            if(parent==null)CURRENT.remove();
            else {parent.charged=Math.addExact(parent.charged,keep);CURRENT.set(parent);}
        }
    }
    /** 把已预留的全部输出移交调用方作用域，由调用方在消费后关闭释放。 */
    public static <T> T retainAll(AllocationBudget budget,Supplier<T> producer) {
        return run(budget,producer,ignored->CURRENT.get().charged);
    }
    public static ComponentVoxels component(Supplier<ComponentVoxels> producer) {
        var frame=CURRENT.get();if(frame==null)return producer.get();
        return run(frame.budget,()->{charge(512);return producer.get();},CompiledAllocation::bytes);
    }
}
