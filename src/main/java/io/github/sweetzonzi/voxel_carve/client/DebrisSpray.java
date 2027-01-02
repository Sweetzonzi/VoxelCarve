package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelBlockClipper;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload.Op;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.function.BiConsumer;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;

/**
 * 客户端主线程在单格 16³ 掩码上寻找本次削除可通向的自由表面。掩码只读，最晚在当前游戏刻末使用。
 * @param pos 当前方块的不可变坐标
 * @param solid 完整模型的实心位图
 * @param delta 本次削除的体素
 * @param holes 合并本次削除后的全部空洞
 * @param clear 在存储空间中检查粒子出生包围盒是否避开方块碰撞
 */
record DebrisSpray(BlockPos pos, long[] solid, long[] delta, long[] holes, Predicate<AABB> clear) {
    private static final Direction[] FACES = Direction.values();
    // Physics Mod 的粒子半径最大约 0.085 格，出生位置另有每轴 ±0.05 格的扰动。
    private static final double OFFSET = 0.16;
    private static final double DIAMETER = 0.29;

    /** 客户端主线程在同一刻的所有爆炸目标间抽样，让各个方向的破口都有机会喷射。 */
    static final class BlastBatch {
        private final IntUnaryOperator[] sources;
        private int seen;

        /**
         * 客户端主线程预留候选位，允许部分孔口在结算时被相邻材料遮挡。
         * @param limit 单刻粒子上限，正整数
         */
        BlastBatch(int limit) {
            sources = new IntUnaryOperator[limit * 2];
        }

        /**
         * 客户端主线程用蓄水池抽样跨区段收集候选格，打散遍历顺序。仅入选的格子做射线求交。
         * @param random 客户端随机源
         * @param source 接收该格的粒数配额，返回实际发射数
         */
        void add(RandomSource random, IntUnaryOperator source) {
            int slot = random.nextInt(++seen);
            if (slot >= sources.length) return;
            if (seen <= sources.length) sources[seen - 1] = sources[slot];
            sources[slot] = source;
        }

        /**
         * 客户端主线程在游戏刻结束时分配剩余配额，优先覆盖更多破口。
         * @param budget 本刻扣除弹孔等即时反馈后的粒数，最小为零
         */
        void flush(int budget) {
            int count = Math.min(seen, sources.length);
            for (int i = 0; i < count && budget > 0; i++) {
                int share = (budget + count - i - 1) / (count - i);
                budget -= sources[i].applyAsInt(share);
            }
            clear();
        }

        /** 客户端主线程在结算或世界卸载时释放本刻的世界与掩码引用。 */
        void clear() {
            Arrays.fill(sources, 0, Math.min(seen, sources.length), null);
            seen = 0;
        }
    }

    /**
     * 客户端主线程沿弹道正反求交。贯穿时优先为两端各留一粒，其余偏向出口。
     * @param cone 含弹道起终点的圆台或等径通道
     * @param desired 本格期望粒数，范围 1 至 4
     * @param budget 当前游戏刻剩余粒数
     * @param random 客户端散射随机源
     * @param spawn 接收存储空间的出生坐标和初速度（格每秒）
     * @return 实际发射数，孔口被遮挡时可为零
     */
    int projectile(Op.ConeCarve cone, int desired, int budget, RandomSource random, BiConsumer<Vec3, Vec3> spawn) {
        Vec3 start = new Vec3(cone.startX(), cone.startY(), cone.startZ());
        Vec3 axis = new Vec3(cone.endX(), cone.endY(), cone.endZ()).subtract(start).normalize();
        if (axis.lengthSqr() == 0) return blast(start, Math.min(desired, budget), random, spawn);
        Vec3 center = pos.getCenter();
        Vec3 pivot = start.add(axis.scale(center.subtract(start).dot(axis)));
        // 扩到本格两侧，兼容末端停在出口前的线段。掠射和扩孔时以最近的受损体素作平行探针。
        if (VoxelBlockClipper.clipSingleMask(pivot.subtract(axis), pivot.add(axis), pos, delta, VoxelBitMath.EMPTY_MASK) == null) {
            pivot = closestCut(pivot, axis);
        }
        BlockHitResult entry = opening(pivot, axis.reverse());
        BlockHitResult exit = opening(pivot, axis);
        if (entry == null && exit == null) return 0;
        boolean through = entry != null && exit != null;
        int count = Math.min(budget, through ? Math.max(2, desired) : desired);
        int back = exit == null ? count : through ? Math.round(count / 3f) : 0;
        if (back > 0) {
            Vec3 normal = Vec3.atLowerCornerOf(entry.getDirection().getNormal());
            Vec3 tangent = axis.subtract(normal.scale(axis.dot(normal)));
            spray(entry, normal.add(tangent.scale(1.35)), back, 2, 4, 0.55, random, spawn);
        }
        if (count > back) spray(exit, axis, count - back, 3, 6, 0.28, random, spawn);
        return count;
    }

    /**
     * 客户端主线程寻找爆坑的暴露面。优先沿爆心径向抛出，受墙面阻挡时保留切向速度。
     * @param origin 爆心或球形雕刻中心，单位为格
     * @param count 当前格可用粒数
     * @param random 客户端散射随机源
     * @param spawn 接收存储空间的出生坐标和初速度（格每秒）
     * @return 实际发射数，封闭空腔返回零
     */
    int blast(Vec3 origin, int count, RandomSource random, BiConsumer<Vec3, Vec3> spawn) {
        Vec3 pivot = closestCut(pos.getCenter(), Vec3.ZERO);
        Vec3 radial = pivot.subtract(origin).normalize().add(0, 0.55, 0);
        BlockHitResult best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Direction face : FACES) {
            Vec3 n = Vec3.atLowerCornerOf(face.getNormal());
            double score = n.dot(radial);
            if (score <= bestScore) continue;
            var hit = opening(pivot, n);
            if (hit != null) {
                best = hit;
                bestScore = score;
            }
        }
        if (best == null) return 0;
        Vec3 normal = Vec3.atLowerCornerOf(best.getDirection().getNormal());
        Vec3 direction = radial.add(normal.scale(0.4 - Math.min(0, bestScore)));
        spray(best, direction, count, 3, 8, 0.48, random, spawn);
        return count;
    }

    /**
     * 客户端主线程从格外沿射线找到新切口。切口前方尚有材料时封闭该端，旧孔则沿用外表面。
     * @param pivot 射线上靠近目标格的参考点
     * @param outward 本端朝外的单位方向
     * @return 可发射的外表面交点，无通路或粒子放不下时为空
     */
    private @Nullable BlockHitResult opening(Vec3 pivot, Vec3 outward) {
        Vec3 from = pivot.add(outward.scale(2));
        Vec3 to = pivot.subtract(outward.scale(2));
        var cut = VoxelBlockClipper.clipSingleMask(from, to, pos, delta, VoxelBitMath.EMPTY_MASK);
        if (cut == null) return null;
        if (VoxelBlockClipper.clipSingleMask(from, cut.getLocation(), pos, solid, holes) != null) return null;
        var hit = VoxelBlockClipper.clipSingleMask(from, to, pos, solid, VoxelBitMath.EMPTY_MASK);
        if (hit == null) return null;
        Vec3 point = hit.getLocation().relative(hit.getDirection(), OFFSET);
        return clear.test(AABB.ofSize(point, DIAMETER, DIAMETER, DIAMETER)) ? hit : null;
    }

    /**
     * 客户端主线程在非空增量中寻找离探针最近的体素中心，单次遍历只访问置位的体素。
     * @param reference 探针通过的世界坐标点
     * @param axis 探针单位方向，零向量表示取离参考点最近的体素
     * @return 本次削除的某个体素中心，单位为格
     */
    private Vec3 closestCut(Vec3 reference, Vec3 axis) {
        double best = Double.POSITIVE_INFINITY;
        int selected = 0;
        for (int w = 0; w < delta.length; w++) {
            for (long bits = delta[w]; bits != 0; bits &= bits - 1) {
                int i = w * 64 + Long.numberOfTrailingZeros(bits);
                double x = pos.getX() + ((i & 15) + 0.5) / 16 - reference.x;
                double y = pos.getY() + (((i >> 4) & 15) + 0.5) / 16 - reference.y;
                double z = pos.getZ() + ((i >> 8) + 0.5) / 16 - reference.z;
                double along = x * axis.x + y * axis.y + z * axis.z;
                double d2 = x * x + y * y + z * z - along * along;
                if (d2 < best) {
                    best = d2;
                    selected = i;
                }
            }
        }
        return Vec3.atLowerCornerOf(pos).add(((selected & 15) + 0.5) / 16,
            (((selected >> 4) & 15) + 0.5) / 16, ((selected >> 8) + 0.5) / 16);
    }

    /**
     * 客户端主线程在外向半球内散射，限制贴着表面飞行的颗粒撞回材料。
     * @param hit 孔口的实际外表面
     * @param direction 喷射主方向
     * @param count 发射数量
     * @param minSpeed 最低初速度，格每秒
     * @param maxSpeed 最高初速度，格每秒
     * @param spread 单位方向各轴的随机扰动幅度
     * @param random 客户端散射随机源
     * @param spawn 接收位置和初速度
     */
    private static void spray(BlockHitResult hit, Vec3 direction, int count, double minSpeed, double maxSpeed,
                              double spread, RandomSource random, BiConsumer<Vec3, Vec3> spawn) {
        Vec3 normal = Vec3.atLowerCornerOf(hit.getDirection().getNormal());
        Vec3 point = hit.getLocation().relative(hit.getDirection(), OFFSET);
        Vec3 axis = direction.normalize();
        for (int i = 0; i < count; i++) {
            Vec3 v = axis.add(random.triangle(0, spread), random.triangle(0.19, spread), random.triangle(0, spread));
            double dot = v.dot(normal);
            if (dot < 0.2) v = v.add(normal.scale(0.2 - dot));
            double speed = minSpeed + random.nextDouble() * (maxSpeed - minSpeed);
            spawn.accept(point, v.normalize().scale(speed));
        }
    }
}
