package io.github.sweetzonzi.voxel_carve.api;

import io.github.sweetzonzi.voxel_carve.core.VoxelSpaceRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniond;
import org.joml.Vector3d;

import java.util.List;
import java.util.function.Predicate;

/** 服务端主线程单次查询的逻辑位姿快照。局部坐标使用结构的方块存储坐标，长度单位为格。 */
public final class VoxelSpace {
    private final VoxelSpaceProvider provider;
    private final Object key;
    private final AABB bounds;
    private final VoxelSpaceProvider.RenderPose pose;
    private final Quaterniond rotation;

    /**
     * 复制服务端逻辑位姿（主线程）。
     * @param provider 所属空间提供者
     * @param key 该提供者内的空间标识
     * @param bounds 世界包围盒，单位格
     * @param pose 当前逻辑位姿，非法缩放或旋转会抛出 IllegalArgumentException
     */
    public VoxelSpace(VoxelSpaceProvider provider, Object key, AABB bounds, VoxelSpaceProvider.RenderPose pose) {
        this.provider = provider;
        this.key = key;
        this.bounds = bounds;
        this.pose = new VoxelSpaceProvider.RenderPose().copyFrom(pose);
        if (!VoxelSpaceRegistry.validateAndNormalizePose(this.pose)) {
            throw new IllegalArgumentException("Invalid moving space pose");
        }
        rotation = new Quaterniond(this.pose.rotX, this.pose.rotY, this.pose.rotZ, this.pose.rotW);
    }

    /**
     * 按存储坐标查询逻辑位姿（主线程）。
     * @param level 所在维度
     * @param pos 方块存储坐标
     * @return 活动空间快照，普通地形或空间不可用时为空
     */
    public static @Nullable VoxelSpace at(ServerLevel level, BlockPos pos) {
        return VoxelSpaceRegistry.snapshot(level, pos.getX() >> 4, pos.getZ() >> 4);
    }

    /**
     * 查询世界范围内的活动空间（主线程）。
     * @param level 所在维度
     * @param bounds 世界包围盒，单位格
     * @return 当前相交的空间快照，未命中时为空列表
     */
    public static List<VoxelSpace> intersecting(ServerLevel level, AABB bounds) {
        return VoxelSpaceRegistry.intersecting(level, bounds);
    }

    /**
     * 读取空间范围（服务端主线程）。
     * @return 本次查询的世界包围盒，单位格
     */
    public AABB bounds() {
        return bounds;
    }

    /**
     * 判断存储区块是否已加载并属于本空间（主线程）。
     * @param level 查询所在维度
     * @param pos 存储方块坐标
     * @return 仅在对应区块可直接读取时为真
     */
    public boolean owns(ServerLevel level, BlockPos pos) {
        int x = pos.getX() >> 4;
        int z = pos.getZ() >> 4;
        if (level.isOutsideBuildHeight(pos) || level.getChunkSource().getChunkNow(x, z) == null) return false;
        var owner = VoxelSpaceRegistry.resolveChunkWithProvider(level, x, z);
        return owner != null && owner.provider() == provider
            && key.equals(VoxelSpaceRegistry.getSpaceKeySafe(owner.transform()));
    }

    /**
     * 转换位置（主线程）。
     * @param point 世界位置，单位格
     * @return 局部位置，单位格
     */
    public Vec3 toLocal(Vec3 point) {
        return toLocalVector(point.subtract(pose.worldPosX, pose.worldPosY, pose.worldPosZ))
            .add(pose.localPivotX, pose.localPivotY, pose.localPivotZ);
    }

    /**
     * 转换位置（主线程）。
     * @param point 局部位置，单位格
     * @return 世界位置，单位格
     */
    public Vec3 toWorld(Vec3 point) {
        return pose.transformPoint(point);
    }

    /**
     * 对位移做逆旋转和逆缩放（主线程）。
     * @param vector 世界位移，单位格
     * @return 局部位移，单位格
     */
    public Vec3 toLocalVector(Vec3 vector) {
        Vector3d v = rotation.transformInverse(new Vector3d(vector.x, vector.y, vector.z));
        return new Vec3(v.x / pose.scaleX, v.y / pose.scaleY, v.z / pose.scaleZ);
    }

    /**
     * 对位移做缩放和旋转（主线程）。
     * @param vector 局部位移，单位格
     * @return 世界位移，单位格
     */
    public Vec3 toWorldVector(Vec3 vector) {
        Vector3d v = rotation.transform(new Vector3d(vector.x * pose.scaleX, vector.y * pose.scaleY, vector.z * pose.scaleZ));
        return new Vec3(v.x, v.y, v.z);
    }

    /**
     * 在移动空间中寻找比已有命中更近的实体碰撞面，沿用方块的体素孔洞裁剪（主线程）。
     * @param level 所在维度
     * @param from 世界起点，单位格
     * @param limit 已有命中或射线终点的 MISS，位置使用世界坐标
     * @param ignore 返回真时跳过对应方块
     * @return 世界命中点、局部面和存储方块坐标，未找到更近碰撞时返回 limit
     */
    public static BlockHitResult clipBefore(ServerLevel level, Vec3 from, BlockHitResult limit, Predicate<BlockState> ignore) {
        if (!VoxelSpaceRegistry.hasProviders()) return limit;
        BlockHitResult nearest = limit;
        for (VoxelSpace space : intersecting(level, new AABB(from, limit.getLocation()).inflate(1.0e-6))) {
            Vec3 to = nearest.getLocation();
            AABB box = space.bounds.inflate(1.0);
            Vec3 start = box.contains(from) ? from : box.clip(from, to).orElse(null);
            Vec3 end = box.contains(to) ? to : box.clip(to, from).orElse(null);
            if (start == null || end == null) continue;
            Vec3 a = space.toLocal(start);
            Vec3 b = space.toLocal(end);
            // getBlockShape 为当前方块记录 COLLIDER 模式，供细孔裁剪识别。
            ClipContext clip = new ClipContext(a, b, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE,
                CollisionContext.empty());
            BlockHitResult hit = BlockGetter.traverseBlocks(a, b, clip, (ctx, pos) -> {
                if (!space.owns(level, pos)) return null;
                BlockState state = level.getBlockState(pos);
                if (state.isAir() || ignore.test(state)) return null;
                return level.clipWithInteractionOverride(a, b, pos.immutable(), ctx.getBlockShape(state, level, pos), state);
            }, ctx -> null);
            if (hit == null) continue;
            Vec3 point = space.toWorld(hit.getLocation());
            if (point.distanceToSqr(from) < to.distanceToSqr(from)) {
                nearest = new BlockHitResult(point, hit.getDirection(), hit.getBlockPos(), hit.isInside());
            }
        }
        return nearest;
    }
}
