package io.github.sweetzonzi.voxel_carve.network;

import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelPruneSupport;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload.Op;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Shared by the client and headless packet tests. Requires only the target's own baseline. */
public final class VoxelCarveReplay {
    private final Op.Carve op;
    private final VoxelCarveProfile profile;
    private final Vec3 start;
    private final Vec3 end;
    private final @Nullable Vec3 effectCenter;
    private final float fieldFeatureRadius;
    private final float fieldRadialExtent;

    /**
     * Cache per-operation parameters outside the block loop.
     * @param op decoded primitive
     */
    public VoxelCarveReplay(Op.Carve op) {
        this.op = op;
        profile = op.profile();
        if (op instanceof Op.ConeCarve cone) {
            start = new Vec3(cone.startX(), cone.startY(), cone.startZ());
            end = new Vec3(cone.endX(), cone.endY(), cone.endZ());
            effectCenter = start.lerp(end, 0.5);
            fieldFeatureRadius = Math.max(cone.startRadius(), cone.endRadius());
            fieldRadialExtent = (float) Math.min(31.5, 0.5 * start.distanceTo(end) + fieldFeatureRadius);
        } else if (op instanceof Op.SurfaceStroke stroke) {
            var s = stroke.stroke();
            start = new Vec3(s.ax() / 256.0, s.top16() / 16.0, s.az() / 256.0);
            end = new Vec3(s.bx() / 256.0, s.top16() / 16.0, s.bz() / 256.0);
            effectCenter = start.lerp(end, 0.5);
            fieldFeatureRadius = s.width() / 512f;
            fieldRadialExtent = (float) (0.5 * start.distanceTo(end) + fieldFeatureRadius);
        } else if (op instanceof Op.PatchCarve p) {
            start = end = effectCenter = p.patch().center();
            fieldFeatureRadius = p.patch().radius();
            fieldRadialExtent = p.patch().extent();
        } else if (op instanceof Op.PerBlockSphere sphere) {
            start = end = new Vec3(sphere.originX(), sphere.originY(), sphere.originZ());
            effectCenter = start;
            fieldFeatureRadius = 1.0f;
            fieldRadialExtent = 1.0f;
        } else {
            start = end = Vec3.ZERO;
            Op.FieldCarve fc = (Op.FieldCarve) op;
            effectCenter = fc.field().origin();
            float maxR = 1.6f;
            float maxExt = 1.6f;
            if (effectCenter != null) {
                double maxDistSq = 0.0;
                for (BlockPos p : fc.field().targets()) {
                    double d2 = p.distToCenterSqr(effectCenter.x, effectCenter.y, effectCenter.z);
                    if (d2 > maxDistSq) maxDistSq = d2;
                }
                if (maxDistSq > 0.0) {
                    double dist = Math.sqrt(maxDistSq);
                    maxR = (float) Math.max(0.6, Math.min(6.0, dist));
                    maxExt = (float) Math.max(0.6, Math.min(31.5, dist));
                }
            }
            fieldFeatureRadius = maxR;
            fieldRadialExtent = maxExt;
        }
    }

    /**
     * 读取本次雕刻原语对第 {@code index} 个目标块的特征尺度半径（米），供传热冷却尺度系数 {@code f_scale} 使用。
     *
     * @param index 目标块在原语数组中的下标
     * @return 特征半径（米）
     */
    public float featureRadius(int index) {
        if (op instanceof Op.PerBlockSphere sphere && index >= 0 && index < sphere.quantizedRadii().length) {
            return VoxelBitMath.dequantizeRadius(sphere.quantizedRadii()[index]);
        }
        return fieldFeatureRadius;
    }

    /**
     * 读取本次雕刻原语对第 {@code index} 个目标块的红热径向平台半径（米，上限 31.5m；圆台/激光包含半段长度），
     * 避免大型弹坑壁或长条激光槽两端因距爆心较远被过度径向衰减。
     *
     * @param index 目标块在原语数组中的下标
     * @return 红热径向平台半径（米）
     */
    public float heatRadialExtent(int index) {
        if (op instanceof Op.PerBlockSphere sphere && index >= 0 && index < sphere.quantizedRadii().length) {
            return Math.min(31.5f, VoxelBitMath.dequantizeRadius(sphere.quantizedRadii()[index]));
        }
        return fieldRadialExtent;
    }

    /**
     * Reference point for local debris.
     * @param pos target block
     * @return effect origin or the block center for an undirected field
     */
    public Vec3 effectCenter(BlockPos pos) {
        return effectCenter == null ? pos.getCenter() : effectCenter;
    }

    /**
     * 读取本次雕刻原语的爆心/参考原点（无向自由场未指定原点时返回 {@code null}）。
     *
     * @return 原点世界坐标，或 {@code null}
     */
    public @Nullable Vec3 origin() {
        return effectCenter;
    }

    /**
     * 客户端主线程读取当前操作写入的热量，供地形和坍塌碎片重放。
     * @return 归一化初温，零表示未受热
     */
    public float heat() {
        return VoxelCarveProfile.unpackHeat(op.styleByte());
    }

    /**
     * 计算目标方块的确定性焦黑等级（零额外网络字节；{@link Op.FieldCarve} 带原点时按连续径向距离衰减）。
     *
     * @param pos 目标方块世界坐标
     * @return 目标方块的焦黑等级（{@code 0..15}）
     */
    public int scorchLevelFor(BlockPos pos) {
        int base = VoxelCarveProfile.unpackScorchLevel(op.styleByte());
        if (op instanceof Op.FieldCarve fc && fc.field().origin() != null && base > 0) {
            return VoxelCarveMath.radialScorchLevel(fc.field().origin(), pos, base);
        }
        return base;
    }

    /**
     * Reconstruct the carve and prune without reading neighboring sections.
     * @param index position in the operation's target list
     * @param pos world block coordinate
     * @param solid original solid mask
     * @param prior pre-operation holes, if any
     * @return new holes including pruning, or null for no change
     */
    public long @Nullable [] delta(int index, BlockPos pos, long[] solid, long @Nullable [] prior) {
        long[] raw;
        if (op instanceof Op.PerBlockSphere s) {
            raw = VoxelCarveMath.computeSphereDelta(pos, solid, prior, null,
                start, VoxelBitMath.dequantizeRadius(s.quantizedRadii()[index]), profile);
        } else if (op instanceof Op.ConeCarve c) {
            raw = VoxelCarveMath.computeConeDelta(pos, solid, prior, null,
                start, end, c.startRadius(), c.endRadius(), profile);
        } else if (op instanceof Op.SurfaceStroke s) {
            raw = VoxelCarveMath.computeSurfaceDelta(pos, solid, prior, s.stroke(), profile);
        } else if (op instanceof Op.PatchCarve p) {
            raw = p.patch().delta(pos, solid, prior, profile);
        } else {
            Op.FieldCarve f = (Op.FieldCarve) op;
            raw = VoxelCarveMath.computeFieldDelta(pos, solid, prior, null, f.field(), profile);
        }
        VoxelPruneSupport support = op.supports()[index];
        if (raw != null && support != null) support.mergePrune(solid, prior, raw);
        return raw;
    }
}
