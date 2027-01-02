package io.github.sweetzonzi.voxel_carve.compat.yuushya;

import io.github.sweetzonzi.voxel_carve.core.VoxelSolidMaskCache;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.BitSet;
import java.util.Map;

/** 加载线程为复杂装饰模型生成 16³ 材料网格，位序为 x + 16y + 256z。 */
final class YuushyaVoxelGrid {
    private static final int MAX_OVERHANG = 2;
    private static final double EPS = 1e-6;
    private static final double BOUNDS_EPS = 1e-10;

    enum AddResult { OK, NEEDS_CLIPPING, INVALID }

    final boolean clip;
    boolean hasBoundarySheet;
    private final BitSet material = new BitSet(4096);

    /**
     * 加载线程确定整份模型的边界策略。
     * @param clip 为 true 时只检测本格内的体素，为 false 时允许将两像素内的越界材料折回边界
     */
    YuushyaVoxelGrid(boolean clip) {
        this.clip = clip;
    }

    /**
     * 加载线程检查旋转后单轴的投影。两侧各容许两个模型像素，浮点余量只用于旋转舍入。
     * @param min 投影下界，单位为 1/16 格
     * @param max 投影上界，单位为 1/16 格
     * @return 投影位于 [-2, 18] 内时返回 true
     */
    static boolean fits(double min, double max) {
        return min >= -MAX_OVERHANG - BOUNDS_EPS && max <= 16 + MAX_OVERHANG + BOUNDS_EPS;
    }

    /**
     * 加载线程绕单轴旋转元素。垂直于转轴的截面用世界轴和矩形局部轴做分离轴检测，
     * 有面积的薄面与实体写入同一材料网格，独立薄面只占相交的体素。裁剪只限制候选体素范围。
     * @param box 元素局部坐标，每格 16 单位
     * @param axis 旋转轴，X、Y、Z 分别为 0、1、2
     * @param pivot 旋转中心，与元素同单位
     * @param angle 右手系旋转角，单位为度，轴对齐实体取 0
     * @return 超出折回范围时请求整份模型裁剪，退化几何返回 INVALID，格外元素在裁剪模式下可跳过
     */
    AddResult add(AABB box, int axis, double[] pivot, double angle) {
        int u = (axis + 1) % 3;
        int v = (axis + 2) % 3;
        double[] min = {box.minX, box.minY, box.minZ};
        double[] max = {box.maxX, box.maxY, box.maxZ};
        double hu = (max[u] - min[u]) * 0.5;
        double hv = (max[v] - min[v]) * 0.5;
        boolean flat = min[axis] == max[axis];
        int zeros = (flat ? 1 : 0) + (hu == 0 ? 1 : 0) + (hv == 0 ? 1 : 0);
        if (zeros > 1) return AddResult.INVALID;

        double radians = Math.toRadians(angle);
        double cos = Math.cos(radians);
        double sin = Math.sin(radians);
        double du = min[u] + hu - pivot[u];
        double dv = min[v] + hv - pivot[v];
        double cu = pivot[u] + cos * du - sin * dv;
        double cv = pivot[v] + sin * du + cos * dv;
        double ru = Math.abs(cos) * hu + Math.abs(sin) * hv;
        double rv = Math.abs(sin) * hu + Math.abs(cos) * hv;
        if (!Double.isFinite(cu + ru) || !Double.isFinite(cv + rv)) return AddResult.INVALID;
        if (!clip && (!fits(min[axis], max[axis]) || !fits(cu - ru, cu + ru) || !fits(cv - rv, cv + rv))) {
            return AddResult.NEEDS_CLIPPING;
        }

        int start = (int) Math.floor(min[axis] + (flat ? 0 : EPS));
        int end = (int) Math.ceil(max[axis] - EPS);
        if (flat) {
            if (clip && (min[axis] < 0 || min[axis] > 16)) return AddResult.OK;
            if (start > 0 && start < 16 && min[axis] == start) hasBoundarySheet = true;
            start = Mth.clamp(start, 0, 15);
            end = start + 1;
        } else if (clip) {
            start = Math.max(start, 0);
            end = Math.min(end, 16);
            if (start >= end) return AddResult.OK;
        } else {
            if (start >= end) return AddResult.INVALID;
            start = Mth.clamp(start, 0, 15);
            end = Mth.clamp(end, 1, 16);
        }
        int margin = clip ? 0 : MAX_OVERHANG;
        int minU = Math.max(-margin, (int) Math.floor(cu - ru + EPS));
        int maxU = Math.min(16 + margin, (int) Math.ceil(cu + ru - EPS));
        int minV = Math.max(-margin, (int) Math.floor(cv - rv + EPS));
        int maxV = Math.min(16 + margin, (int) Math.ceil(cv + rv - EPS));
        double reach = (Math.abs(cos) + Math.abs(sin)) * 0.5;
        boolean filled = false;
        for (int i = minU; i < maxU; i++) {
            double x = i + 0.5 - cu;
            for (int j = minV; j < maxV; j++) {
                double y = j + 0.5 - cv;
                if (Math.abs(cos * x + sin * y) >= hu + reach - EPS
                    || Math.abs(-sin * x + cos * y) >= hv + reach - EPS) continue;
                int base = (Mth.clamp(i, 0, 15) << (4 * u)) | (Mth.clamp(j, 0, 15) << (4 * v));
                for (int k = start; k < end; k++) material.set(base | (k << (4 * axis)));
                filled = true;
            }
        }
        return filled || clip ? AddResult.OK : AddResult.INVALID;
    }

    /**
     * 加载线程绕格心依次执行方块状态的 X、Y 旋转。不同材质共享相同的最终形状。
     * @param x 顺时针绕 X 的四分之一圈数，范围 0 到 3
     * @param y 顺时针绕 Y 的四分之一圈数，范围 0 到 3
     * @param cache 本轮加载中按朝向变换后的占用位图去重，键写入后不可修改
     * @return 保留旋转后全部材料和空隙的 16³ 碰撞形状，本格无材料时返回空形状
     */
    VoxelShape bake(int x, int y, Map<BitSet, VoxelShape> cache) {
        if (material.isEmpty()) return Shapes.empty();
        BitSet oriented = new BitSet(4096);
        for (int i = material.nextSetBit(0); i >= 0; i = material.nextSetBit(i + 1)) {
            int a = i & 15;
            int b = (i >> 4) & 15;
            int c = i >> 8;
            for (int n = 0; n < x; n++) {
                int old = b;
                b = c;
                c = 15 - old;
            }
            for (int n = 0; n < y; n++) {
                int old = c;
                c = a;
                a = 15 - old;
            }
            oriented.set(a | b << 4 | c << 8);
        }
        return cache.computeIfAbsent(oriented, VoxelSolidMaskCache::gridShape);
    }
}
