package io.github.sweetzonzi.voxel_carve.compat.sable;

import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.SableCompanion;
import dev.ryanhcode.sable.companion.math.BoundingBox3d;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.sublevel.SubLevel;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpace;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniondc;
import org.joml.Vector3dc;

import java.lang.ref.WeakReference;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Sable（1.21.1）区块式子世界内置可选 {@link VoxelSpaceProvider} 实现（纯共通侧，零客户端类直接引用）。
 * <p>
 * 仅在检测到已安装 {@code sable} 模组时由 {@link SableCompat} 懒加载并注册。
 * <ul>
 *     <li>对活跃子世界返回仅持有轻量 {@link UUID} 与 {@link WeakReference} 的变换句柄（不强引用可卸载的 {@link SubLevel} 或 {@link Level}）；</li>
 *     <li>对位于 Sable 地块保留区但当前无活跃宿主的孤儿存储区块返回 {@link ChunkTransform#IDENTITY}；</li>
 *     <li>客户端实时渲染插值位姿经由 {@link SableClientCompat} 注入的回调读取 {@code ClientSubLevel#renderPose()}，确保与深度缓冲严格同源对齐。</li>
 * </ul>
 */
final class SableSpaceProvider implements VoxelSpaceProvider {

    /**
     * 仅客户端注入的当帧渲染位姿读取器（避免共通类引用 {@code ClientSubLevel} / {@code net.minecraft.client.*}）。
     */
    @FunctionalInterface
    interface ClientRenderPoseReader {
        boolean read(@NotNull Level level, @NotNull UUID subLevelId, @NotNull RenderPose out);
    }

    private static volatile @Nullable ClientRenderPoseReader clientPoseReader = null;

    static void setClientPoseReader(@Nullable ClientRenderPoseReader reader) {
        clientPoseReader = reader;
    }

    @Override
    public @Nullable VoxelSpace snapshot(ServerLevel level, Object key) {
        SubLevel subLevel = key instanceof UUID id ? lookupSubLevel(level, id) : null;
        return subLevel == null ? null : snapshotOf(subLevel);
    }

    @Override
    public void collectIntersecting(ServerLevel level, AABB bounds, Consumer<VoxelSpace> result) {
        var query = new BoundingBox3d(bounds.minX, bounds.minY, bounds.minZ, bounds.maxX, bounds.maxY, bounds.maxZ);
        for (Object candidate : SableCompanion.INSTANCE.getAllIntersecting(level, query)) {
            if (candidate instanceof SubLevel subLevel && subLevel.getLevel() == level && !subLevel.isRemoved()) {
                result.accept(snapshotOf(subLevel));
            }
        }
    }

    /**
     * 捕获子空间的逻辑变换和世界范围（服务端主线程）。
     * @param subLevel 活动子空间
     * @return 当前位姿快照
     */
    private VoxelSpace snapshotOf(SubLevel subLevel) {
        RenderPose pose = new RenderPose();
        copyPose3dcToRenderPose(subLevel.logicalPose(), pose);
        var box = subLevel.boundingBox();
        AABB bounds = new AABB(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ());
        return new VoxelSpace(this, subLevel.getUniqueId(), bounds, pose);
    }

    @Override
    public @Nullable ChunkTransform resolveChunk(@NotNull Level level, int chunkX, int chunkZ) {
        Object containing = SableCompanion.INSTANCE.getContaining(level, chunkX, chunkZ);
        if (containing instanceof SubLevel subLevel && subLevel.getLevel() == level && !subLevel.isRemoved()) {
            return new SableSubLevelTransform(subLevel.getUniqueId(), level);
        }
        if (SableCompanion.INSTANCE.isInPlotGrid(level, chunkX, chunkZ)) {
            return ChunkTransform.IDENTITY;
        }
        return null;
    }

    static void copyPose3dcToRenderPose(@NotNull Pose3dc pose, @NotNull RenderPose out) {
        Vector3dc pivot = pose.rotationPoint();
        Vector3dc worldPos = pose.position();
        Quaterniondc rot = pose.orientation();
        Vector3dc scale = pose.scale();
        out.setLocalPivot(pivot.x(), pivot.y(), pivot.z())
            .setWorldPos(worldPos.x(), worldPos.y(), worldPos.z())
            .setRotation(rot.x(), rot.y(), rot.z(), rot.w())
            .setScale(scale.x(), scale.y(), scale.z());
    }

    private static @Nullable SubLevel lookupSubLevel(@NotNull Level level, @NotNull UUID subLevelId) {
        SubLevelContainer container = SubLevelContainer.getContainer(level);
        if (container == null) return null;
        SubLevel subLevel = container.getSubLevel(subLevelId);
        if (subLevel == null || subLevel.isRemoved() || subLevel.getLevel() != level) {
            return null;
        }
        return subLevel;
    }

    private static final class SableSubLevelTransform implements ChunkTransform {

        private final UUID subLevelId;
        private final WeakReference<Level> levelRef;

        SableSubLevelTransform(@NotNull UUID subLevelId, @NotNull Level level) {
            this.subLevelId = subLevelId;
            this.levelRef = new WeakReference<>(level);
        }

        @Override
        public @NotNull Vec3 toWorld(@NotNull Vec3 localPoint) {
            Level level = levelRef.get();
            if (level == null) return localPoint;
            if (level.isClientSide()) {
                ClientRenderPoseReader reader = clientPoseReader;
                if (reader != null) {
                    RenderPose pose = new RenderPose();
                    if (reader.read(level, subLevelId, pose)) {
                        return pose.transformPoint(localPoint);
                    }
                }
            }
            SubLevel subLevel = lookupSubLevel(level, subLevelId);
            if (subLevel == null) return localPoint;
            RenderPose pose = new RenderPose();
            copyPose3dcToRenderPose(subLevel.logicalPose(), pose);
            return pose.transformPoint(localPoint);
        }

        @Override
        public @NotNull Object spaceKey() {
            return subLevelId;
        }

        @Override
        public boolean fillRenderPose(@NotNull Level level, float partialTick, @NotNull RenderPose out) {
            if (!level.isClientSide()) {
                return false;
            }
            ClientRenderPoseReader reader = clientPoseReader;
            if (reader != null) {
                return reader.read(level, subLevelId, out);
            }
            SubLevel subLevel = lookupSubLevel(level, subLevelId);
            if (subLevel == null) return false;
            copyPose3dcToRenderPose(subLevel.logicalPose(), out);
            return true;
        }
    }
}
