package io.github.sweetzonzi.voxel_carve.core;

import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelSurfaceStyle;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/** 平顶上的凸多边形浅切。服务端与回放使用同一份 1/256 格定点外轮廓。 */
public final class SurfacePatch implements VoxelCarveMath.Surface {
    /** 每个凸轮廓的顶点上限。 */
    public static final int MAX_VERTICES = 64;

    /**
     * 外轮廓定点坐标。
     * @param x 世界 X，单位 1/256 格
     * @param z 世界 Z，单位 1/256 格
     */
    public record Point(long x, long z) {}
    private record Edge(long x, long z, int dx, int dz, double length) {}

    private final List<Point> points;
    private final Edge[] edges;
    private final int top16, depth;
    private final long minX, maxX, minZ, maxZ;
    private final float radius;

    private SurfacePatch(List<Point> points, int top16, int depth, long minX, long maxX, long minZ, long maxZ,
                         Edge[] edges, float radius) {
        this.points = List.copyOf(points);
        this.top16 = top16;
        this.depth = depth;
        this.minX = minX;
        this.maxX = maxX;
        this.minZ = minZ;
        this.maxZ = maxZ;
        this.edges = edges;
        this.radius = radius;
    }

    /**
     * 量化世界顶点，要求同高且按周向排列。一次提交只表示单个凸区域。
     * @param vertices 未重复首点的轮廓，3 至 64 点
     * @param depth 从未损顶面向下的绝对深度，单位格
     * @return 已核验的几何，非法或退化时为 null
     */
    public static @Nullable SurfacePatch of(List<Vec3> vertices, float depth) {
        if (vertices == null || vertices.size() < 3 || vertices.size() > MAX_VERTICES
            || !(depth > 0 && depth <= .5f) || vertices.get(0) == null) return null;
        int top = (int) (vertices.get(0).y * 16);
        var points = new ArrayList<Point>(vertices.size());
        for (Vec3 p : vertices) {
            if (p == null || p.y * 16 != top || !(Math.abs(p.x) <= 30_000_010 && Math.abs(p.z) <= 30_000_010)) return null;
            points.add(new Point(Math.round(p.x * 256), Math.round(p.z * 256)));
        }
        return fromFixed(points, top, Math.round(depth * 256));
    }

    /**
     * 核验每条边的内半平面，拒绝自交、凹角和量化后共线的顶点。跨度限制先于叉积计算。
     * @param points 定点轮廓
     * @param top16 顶面世界高度，单位 1/16 格
     * @param depth 下切深度，单位 1/256 格
     * @return 可直接采样的几何，无效时为 null
     */
    public static @Nullable SurfacePatch fromFixed(List<Point> points, int top16, int depth) {
        int n = points.size();
        if (n < 3 || n > MAX_VERTICES || depth < 1 || depth > 128 || Math.abs((long) top16) > 32768L * 16) return null;
        long x0 = Long.MAX_VALUE, x1 = Long.MIN_VALUE, z0 = x0, z1 = x1;
        long limit = 30_000_010L * 256;
        for (Point p : points) {
            if (p.x < -limit || p.x > limit || p.z < -limit || p.z > limit) return null;
            x0 = Math.min(x0, p.x);
            x1 = Math.max(x1, p.x);
            z0 = Math.min(z0, p.z);
            z1 = Math.max(z1, p.z);
        }
        if (x1 - x0 > 2048 || z1 - z0 > 2048) return null;
        Edge[] edges = new Edge[n];
        int sign = 0;
        double width = 512;
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            Point a = points.get(i), b = points.get(j);
            int dx = (int) (b.x - a.x), dz = (int) (b.z - a.z);
            long far = 0;
            for (int k = 0; k < n; k++) {
                if (k == i || k == j) continue;
                Point p = points.get(k);
                long cross = dx * (p.z - a.z) - dz * (p.x - a.x);
                if (sign == 0) sign = Long.signum(cross);
                if (sign * cross <= 0) return null;
                far = Math.max(far, sign * cross);
            }
            double length = Math.sqrt(dx * dx + dz * dz);
            edges[i] = new Edge(a.x, a.z, sign * dx, sign * dz, length);
            width = Math.min(width, far / length);
        }
        return new SurfacePatch(points, top16, depth, x0, x1, z0, z1, edges, (float) (width / 512));
    }

    /**
     * 读取可直接用于区段编码的轮廓。
     * @return 不可变的定点顶点列表，按输入方向排列
     */
    public List<Point> points() { return points; }
    @Override public int top16() { return top16; }
    /**
     * 读取相对未损顶面的绝对切深。
     * @return 下切深度，单位 1/256 格
     */
    public int depth() { return depth; }
    /**
     * 取边缘扰动与冷却使用的局部尺度。
     * @return 最小投影半宽，至多一格
     */
    public float radius() { return radius; }
    /**
     * 取命中效果的参考位置。
     * @return 外接矩形中心的世界顶面坐标
     */
    public Vec3 center() { return new Vec3((minX + maxX) / 512., top16 / 16., (minZ + maxZ) / 512.); }
    /**
     * 取以参考位置为圆心且覆盖整个刮面的半径。
     * @return 外接矩形半对角线，单位格
     */
    public float extent() { return (float) (Math.hypot(maxX - minX, maxZ - minZ) / 512); }

    @Override
    public boolean overlaps(int x, int y, int z) {
        return Math.floorDiv(top16 - 1, 16) == y && x * 256L < maxX && (x + 1L) * 256 > minX
            && z * 256L < maxZ && (z + 1L) * 256 > minZ;
    }

    @Override
    public long @Nullable [] delta(BlockPos pos, long[] solid, long @Nullable [] prior, VoxelCarveProfile profile) {
        if (!overlaps(pos.getX(), pos.getY(), pos.getZ()) || depth < 8) return null;
        int top = top16 - pos.getY() * 16;
        int bottom = Math.max(0, top - (depth + 8) / 16);
        int wy = top16 * 2 - 1;
        // 与浅槽共用世界噪声。毛边只向内收，窄于两个微体素的刮面保留全宽。
        int rim = profile.surface() == VoxelSurfaceStyle.STANDARD ? 16 : 32;
        int shrink = Math.min(rim, Math.max(0, Math.round(radius * 256) - 16));
        long[] delta = null;
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            int wx = pos.getX() * 32 + x * 2 + 1, wz = pos.getZ() * 32 + z * 2 + 1;
            int step = VoxelSurfaceMath.step(wx, wy, wz, radius, profile);
            wx = VoxelSurfaceMath.center(wx, step);
            wz = VoxelSurfaceMath.center(wz, step);
            if (!inside(wx, wy, wz, (step - 2) * 4, shrink, profile)) continue;
            for (int y = top - 1; y >= bottom; y--) {
                int i = VoxelBitMath.index(x, y, z);
                if (!VoxelBitMath.isBitSet(solid, i) || VoxelBitMath.isBitSet(prior, i)) continue;
                if (delta == null) delta = new long[VoxelBitMath.WORD_COUNT];
                VoxelBitMath.setBit(delta, i);
            }
        }
        return delta;
    }

    // 用组内最远列中心检验每条边，保证 BLOCKY 整组都在轮廓内。只在靠近外沿时求一次噪声。
    private boolean inside(int wx, int wy, int wz, int half, int shrink, VoxelCarveProfile profile) {
        int inset = -1;
        for (Edge e : edges) {
            long cross = e.dx * (wz * 8L - e.z) - e.dz * (wx * 8L - e.x)
                - (long) half * (Math.abs(e.dx) + Math.abs(e.dz));
            if (cross < 0) return false;
            if (profile.roughness() == 0 || cross >= shrink * e.length) continue;
            if (inset < 0) {
                double offset = VoxelSurfaceMath.offset(wx, wy, wz, null, radius, profile);
                inset = (int) Math.max(0, Math.min(shrink, -Math.round(offset * 256)));
            }
            if (cross < inset * e.length) return false;
        }
        return true;
    }
}
