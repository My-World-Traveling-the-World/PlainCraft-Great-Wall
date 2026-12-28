package local.plaincraft.greatwall.geometry;

import java.math.BigInteger;

/** 定点数运算在乘法溢出时使用宽整数回退，最终结果超界时抛错。 */
public final class FixedMath {
    public static final int Q8 = 256;
    public static final int Q16 = 65536;
    private static final long MAX_SQRT = 3_037_000_499L;
    private static final long MAX_LOCAL_DELTA = 1L << 30;

    private FixedMath() {}

    public static long mulDiv(long a, long b, long positiveDivisor) {
        requirePositive(positiveDivisor);
        try { return Math.floorDiv(Math.multiplyExact(a,b),positiveDivisor); }
        catch (ArithmeticException overflow) { /* 乘积超界时回退到宽整数乘除。 */ }
        BigInteger[] result = BigInteger.valueOf(a).multiply(BigInteger.valueOf(b))
            .divideAndRemainder(BigInteger.valueOf(positiveDivisor));
        if (result[1].signum() < 0) result[0] = result[0].subtract(BigInteger.ONE);
        return result[0].longValueExact();
    }

    public static long roundDiv(long numerator, long positiveDivisor) {
        requirePositive(positiveDivisor);
        long quotient = Math.floorDiv(numerator, positiveDivisor);
        long remainder = Math.floorMod(numerator, positiveDivisor);
        return remainder > positiveDivisor - remainder ? Math.addExact(quotient, 1) : quotient;
    }

    public static long isqrt(long nonNegative) {
        if (nonNegative < 0) throw new IllegalArgumentException("square root input must be nonnegative");
        // long 转 double 和开方的合计误差在此范围内小于 1。只用浮点估计起点，
        // 再按整数平方校准。用相邻平方差比较上界，避免最大根的下一平方溢出。
        long root = Math.min((long) Math.sqrt(nonNegative), MAX_SQRT);
        long remainder = nonNegative - root * root;
        if (remainder < 0) return root - 1;
        return remainder >= 2 * root + 1 ? root + 1 : root;
    }

    public static long hypotQ8(long dxQ8, long dzQ8) {
        if (dxQ8 < -MAX_LOCAL_DELTA || dxQ8 > MAX_LOCAL_DELTA
                || dzQ8 < -MAX_LOCAL_DELTA || dzQ8 > MAX_LOCAL_DELTA) {
            throw new IllegalArgumentException("local Q8 delta exceeds 2^30");
        }
        long squared = Math.addExact(Math.multiplyExact(dxQ8, dxQ8), Math.multiplyExact(dzQ8, dzQ8));
        long floor = isqrt(squared);
        long lowerDistance = squared - floor * floor;
        long upperDistance = (floor + 1) * (floor + 1) - squared;
        return lowerDistance > upperDistance ? floor + 1 : floor;
    }

    public static int smoothQ16(int tQ16) {
        requireFraction(tQ16);
        return (int) ((long) tQ16 * tQ16 * (3L * Q16 - 2L * tQ16) / ((long) Q16 * Q16));
    }

    public static long lerp(long a, long b, int tQ16) {
        requireFraction(tQ16);
        return Math.addExact(a, mulDiv(Math.subtractExact(b, a), tQ16, Q16));
    }

    public static int floorBlock(long q8) {
        return Math.toIntExact(Math.floorDiv(q8, Q8));
    }

    public static int chunk(int block) {
        return Math.floorDiv(block, 16);
    }

    public static long distanceSquared(int ax, int az, int bx, int bz) {
        long dx = (long) ax - bx;
        long dz = (long) az - bz;
        return Math.addExact(Math.multiplyExact(dx, dx), Math.multiplyExact(dz, dz));
    }

    private static void requirePositive(long divisor) {
        if (divisor <= 0) throw new IllegalArgumentException("divisor must be positive");
    }

    private static void requireFraction(int tQ16) {
        if (tQ16 < 0 || tQ16 > Q16) throw new IllegalArgumentException("fraction must be in [0,65536]");
    }
}
